package cn.solarmoon.spark_core.animation.model.origin

import com.mojang.blaze3d.vertex.VertexConsumer
import net.neoforged.api.distmarker.Dist
import net.neoforged.api.distmarker.OnlyIn
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector2f
import org.joml.Vector3f

/**
 * 骨骼输入空间的静态几何。位置、法线分别去重，UV 按面角保存，保留原始面序和接缝。
 * Cube 在前，Mesh 扇形三角形在后，均按 QUADS 提交。无 UV 的 Cube 面仍由强制绘制路径处理。
 */
internal class BakedBoneGeometry private constructor(
    private val positions: Array<Vector3f>,
    private val normals: Array<Vector3f>,
    private val positionIds: IntArray,
    private val normalIds: IntArray,
    private val uvs: FloatArray,
    private val fallbackNormals: Array<Vector3f>,
    private val cubeVertexCount: Int
) {
    val vertexCount get() = positionIds.size
    val positionCount get() = positions.size
    val normalCount get() = normals.size

    /** 每个线程只保留可容纳最大一根骨骼的临时向量，不持有模型、缓冲或姿态。 */
    private class Scratch {
        var points = emptyArray<Vector3f>()
        var screen = emptyArray<Vector2f>()
        var directions = emptyArray<Vector3f>()

        fun ensure(size: Int, normalCount: Int) {
            if (points.size < size) {
                val capacity = maxOf(size, points.size * 2, 16)
                points = Array(capacity) { Vector3f() }
                screen = Array(capacity) { Vector2f() }
            }
            if (directions.size < normalCount) {
                directions = Array(maxOf(normalCount, directions.size * 2, 8)) { Vector3f() }
            }
        }
    }

    @OnlyIn(Dist.CLIENT)
    fun emit(
        position: Matrix4f, normal: Matrix3f, buffer: VertexConsumer,
        light: Int, overlay: Int, color: Int, culling: FaceCulling?
    ) {
        if (vertexCount == 0) return
        if (position.m00() == 0f && position.m01() == 0f && position.m02() == 0f &&
            position.m10() == 0f && position.m11() == 0f && position.m12() == 0f &&
            position.m20() == 0f && position.m21() == 0f && position.m22() == 0f) return

        val tmp = scratch.get()
        tmp.ensure(positionCount, normalCount)
        val points = tmp.points
        val screen = tmp.screen
        val directions = tmp.directions
        var activeCulling = culling
        for (i in positions.indices) {
            val point = position.transformPosition(positions[i], points[i])
            // 整根骨骼跨越相机平面时交给 GPU 裁剪，不读取未投影的临时值。
            if (activeCulling != null && !activeCulling.projectWorld(point, screen[i])) activeCulling = null
        }
        for (i in normals.indices) {
            val n = normal.transform(normals[i], directions[i])
            val lengthSq = n.lengthSquared()
            if (lengthSq > 0f && lengthSq.isFinite()) n.normalize() else n.set(Float.NaN)
        }

        for (i in positionIds.indices step 4) {
            if (activeCulling != null) {
                val a = screen[positionIds[i]]
                val b = screen[positionIds[i + 1]]
                val c = screen[positionIds[i + 2]]
                if (i < cubeVertexCount) {
                    if (activeCulling.rejectQuad(a, b, c, screen[positionIds[i + 3]])) continue
                } else if (activeCulling.rejectTriangle(a, b, c)) continue
            }
            for (j in i until i + 4) {
                val v = points[positionIds[j]]
                val transformed = directions[normalIds[j]]
                val n = if (transformed.x.isNaN()) fallbackNormals[i / 4] else transformed
                buffer.addVertex(v.x, v.y, v.z, color, uvs[2 * j], uvs[2 * j + 1],
                    overlay, light, n.x, n.y, n.z)
            }
        }
    }

    companion object {
        private val scratch = ThreadLocal.withInitial { Scratch() }

        fun bake(bone: OBone): BakedBoneGeometry {
            val cubeFaces = bone.cubes.sumOf { cube -> cube.polygonSet.count { it.hasUv } }
            val triangles = bone.mesh?.polygons?.sumOf { (it.vertexCount - 2).coerceAtLeast(0) } ?: 0
            val count = (cubeFaces + triangles) * 4
            val positionIds = IntArray(count)
            val normalIds = IntArray(count)
            val uvs = FloatArray(count * 2)
            val fallback = ArrayList<Vector3f>(count / 4)
            val positions = LinkedHashMap<Vector3f, Int>()
            val normals = LinkedHashMap<Vector3f, Int>()
            var cursor = 0

            fun append(point: Int, normal: Int, u: Float, v: Float) {
                positionIds[cursor] = point
                normalIds[cursor] = normal
                uvs[2 * cursor] = u
                uvs[2 * cursor + 1] = v
                cursor++
            }

            val corners = IntArray(8)
            for (cube in bone.cubes) {
                corners.fill(-1)
                for (face in cube.polygonSet) {
                    if (!face.hasUv) continue
                    val normal = cube.transformLocalNormal(face, Vector3f())
                    val normalId = normals.getOrPut(normal) { normals.size }
                    fallback.add(face.geometricNormal)
                    for (i in face.vertexes.indices) {
                        val v = face.vertexes[i]
                        val corner = face.corners[i]
                        if (corners[corner] < 0) {
                            val point = cube.transformLocalPosition(v, Vector3f())
                            corners[corner] = positions.getOrPut(point) { positions.size }
                        }
                        append(corners[corner], normalId, v.u, v.v)
                    }
                }
            }

            fun appendMesh(v: OMeshVertex) {
                val pointId = positions.getOrPut(v.position.toVector3f()) { positions.size }
                val normalId = normals.getOrPut(v.normal.toVector3f()) { normals.size }
                append(pointId, normalId, v.uv.x, v.uv.y)
            }
            for (polygon in bone.mesh?.polygons.orEmpty()) {
                val faceNormal = polygon.faceNormal.toVector3f()
                polygon.forEachFanTriangle { _, a, b, c ->
                    fallback.add(faceNormal)
                    appendMesh(a)
                    appendMesh(b)
                    appendMesh(c)
                    appendMesh(c)
                }
            }
            return BakedBoneGeometry(positions.keys.toTypedArray(), normals.keys.toTypedArray(),
                positionIds, normalIds, uvs, fallback.toTypedArray(), cubeFaces * 4)
        }
    }
}
