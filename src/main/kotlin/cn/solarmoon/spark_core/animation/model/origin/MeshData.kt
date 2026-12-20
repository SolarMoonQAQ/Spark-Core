package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.animation.model.surface.unitOr
import com.mojang.datafixers.util.Either
import com.mojang.serialization.Codec
import com.mojang.serialization.DataResult
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.world.phys.Vec3

/** 基岩版文件的三个独立索引表。只在读写 JSON 时存在，运行时共享烘焙后的面角。 */
internal class MeshData(
    val normalizedUvs: Boolean,
    val textureWidth: Int,
    val textureHeight: Int,
    val positions: List<List<Float>>,
    val normals: List<List<Float>>,
    val uvs: List<List<Float>>,
    val polys: Either<List<List<List<Int>>>, String>,
    val normalMode: String = "auto"
) {
    /**
     * 在位置完成坐标转换之后烘焙一次。Meshy 的法线还在网格旋转前的局部空间，
     * 需要按原位置索引累加相邻面的叉积。UV 接缝不拆开平滑组，分裂法线保留原值。
     */
    fun bake(): OMesh {
        require(textureWidth > 0 && textureHeight > 0) { "texture dimensions must be positive" }
        require(normalMode in listOf("auto", "provided", "flat", "smooth")) { "unknown spark_normal_mode '$normalMode'" }
        val faces = polys.map({ it }, ::expandList)
        val auto = normalMode == "auto" && polys.left().isPresent
        var rebuild = auto || normalMode == "smooth"
        val sums = Array(if (rebuild) positions.size else 0) { Vec3.ZERO }
        val normalIndices = IntArray(if (auto) positions.size else 0) { -1 }
        val parsed = faces.mapIndexed { index, corners ->
            val polygon = try {
                OMeshPolygon.fromRawIndices(corners, positions, normals, uvs, textureWidth, textureHeight, normalizedUvs)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("face $index, ${e.message}", e)
            }
            require(polygon.supportsConvexFan()) { "face $index requires a convex polygon with ordered vertices" }
            val area = polygon.areaVector()
            if (area.lengthSqr() == 0.0) return@mapIndexed null
            if (rebuild) {
                // Blockbench smooth 对单位面法线等权平均。Meshy 导出时直接累加叉积。
                val contribution = if (auto) area else area.unitOr(Vec3.ZERO)
                for (corner in polygon.vertices.indices) {
                    val (pos, normal) = corners[corner]
                    // Meshy 的每个位置恰好只有一个法线索引。显式分裂过的网格保留整张法线表。
                    if (auto && normalIndices[pos] != -1 && normalIndices[pos] != normal) {
                        rebuild = false
                        break
                    }
                    sums[pos] = sums[pos].add(contribution)
                    if (auto) normalIndices[pos] = normal
                }
            }
            polygon
        }
        if (rebuild) {
            for (pos in sums.indices) sums[pos] = sums[pos].unitOr(Vec3.ZERO)
        }
        val polygons = parsed.mapIndexedNotNull { index, polygon ->
            if (polygon == null) return@mapIndexedNotNull null
            val vertices = polygon.vertices.mapIndexed { corner, vertex ->
                val normal = when {
                    normalMode == "flat" -> polygon.faceNormal
                    rebuild -> sums[faces[index][corner][0]]
                    else -> vertex.normal
                }
                vertex.copy(normal = if (normal.lengthSqr() == 0.0) polygon.faceNormal else normal)
            }
            OMeshPolygon(vertices)
        }
        return OMesh(normalizedUvs, textureWidth, textureHeight, polygons)
    }

    /** 列表形式下，同一数组下标对应一个完整面角。 */
    private fun expandList(mode: String): List<List<List<Int>>> {
        val size = when (mode) {
            "tri_list" -> 3
            "quad_list" -> 4
            else -> throw IllegalArgumentException("unknown polys '$mode'")
        }
        require(positions.size % size == 0 && uvs.size == positions.size &&
                (normals.isEmpty() || normals.size == positions.size)) { "inconsistent array sizes for $mode" }
        return positions.indices.chunked(size) { face ->
            // 无索引列表中补齐的角点下标不同，只有三个属性全部相同时才能折叠。
            val last = face.last()
            val padded = size == 4 && (sameCorner(last, face.first()) || sameCorner(last, face[2]))
            face.take(if (padded) 3 else size).map { listOf(it, if (normals.isEmpty()) 0 else it, it) }
        }
    }

    private fun sameCorner(a: Int, b: Int) = positions[a] == positions[b] && uvs[a] == uvs[b] &&
            (normals.isEmpty() || normals[a] == normals[b])

    companion object {
        private val vectors = Codec.FLOAT.listOf().listOf()
        private val faces = Codec.either(Codec.INT.listOf().listOf().listOf(), Codec.STRING)
        private val rawCodec: Codec<MeshData> = RecordCodecBuilder.create { instance ->
            instance.group(
                Codec.BOOL.optionalFieldOf("normalized_uvs", true).forGetter { it.normalizedUvs },
                Codec.INT.optionalFieldOf("texture_width", 16).forGetter { it.textureWidth },
                Codec.INT.optionalFieldOf("texture_height", 16).forGetter { it.textureHeight },
                vectors.optionalFieldOf("positions", emptyList()).forGetter { it.positions },
                vectors.optionalFieldOf("normals", emptyList()).forGetter { it.normals },
                vectors.optionalFieldOf("uvs", emptyList()).forGetter { it.uvs },
                faces.fieldOf("polys").forGetter { it.polys },
                Codec.STRING.optionalFieldOf("spark_normal_mode", "auto").forGetter { it.normalMode }
            ).apply(instance, ::MeshData)
        }

        val CODEC: Codec<OMesh> = rawCodec.comapFlatMap({ data ->
            try {
                DataResult.success(data.bake())
            } catch (e: IllegalArgumentException) {
                DataResult.error { e.message ?: "invalid mesh" }
            }
        }, ::fromMesh)

        /** 反向转换到文件空间，显式保存已烘焙法线，使再次读取时保持每个角的光照。 */
        private fun fromMesh(mesh: OMesh): MeshData {
            val positions = linkedMapOf<List<Float>, Int>()
            val normals = linkedMapOf<List<Float>, Int>()
            val uvs = linkedMapOf<List<Float>, Int>()
            val width = if (mesh.normalizedUvs) 1 else mesh.textureWidth
            val height = if (mesh.normalizedUvs) 1 else mesh.textureHeight
            val polys = mesh.polygons.map { polygon ->
                polygon.vertices.map { (position, normal, uv) ->
                    val p = listOf(-position.x.toFloat() * 16, position.y.toFloat() * 16, position.z.toFloat() * 16)
                    val n = listOf(-normal.x.toFloat(), normal.y.toFloat(), normal.z.toFloat())
                    val t = listOf(uv.x * width, (1f - uv.y) * height)
                    listOf(positions.getOrPut(p) { positions.size }, normals.getOrPut(n) { normals.size },
                        uvs.getOrPut(t) { uvs.size })
                }
            }
            return MeshData(mesh.normalizedUvs, mesh.textureWidth, mesh.textureHeight, positions.keys.toList(),
                normals.keys.toList(), uvs.keys.toList(), Either.left(polys), "provided")
        }
    }
}
