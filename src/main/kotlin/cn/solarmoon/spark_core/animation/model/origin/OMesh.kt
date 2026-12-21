package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.util.SerializeHelper
import com.mojang.datafixers.util.Either
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.serialization.Codec
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.neoforged.api.distmarker.Dist
import net.neoforged.api.distmarker.OnlyIn
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3f

/**
 * 对应于基岩版模型中的poly_mesh字段
 * 包含所有网格数据，无独立pivot/rotation（依赖所属骨骼）
 * 
 * @property normalizedUvs UV是否已归一化（0-1范围）
 * @property textureWidth 纹理宽度（像素）
 * @property textureHeight 纹理高度（像素）
 * @property polygons 所有多边形面
 */
data class OMesh(
    val normalizedUvs: Boolean,
    val textureWidth: Int,
    val textureHeight: Int,
    val polygons: List<OMeshPolygon>
) {
    /**
     * 所属骨骼，在加载时注入
     */
    var rootBone: OBone? = null
    
    /**
     * 顶点总数（统计用）
     */
    val vertexCount: Int get() = polygons.sumOf { it.vertices.size }
    
    /**
     * 多边形总数
     */
    val polygonCount: Int get() = polygons.size
    
    /**
     * 检查网格是否为空
     */
    val isEmpty: Boolean get() = polygons.isEmpty()


    /** 用于渲染顶点的临时变量，避免大量新建对象 */
    private val tmpPos = Vector3f()
    private val tmpNormal = Vector3f()

    /**
     * 渲染网格到顶点缓冲区
     * 
     * @param matrix4f 世界变换矩阵
     * @param normal3f 法线变换矩阵
     * @param buffer 顶点缓冲区
     * @param packedLight 光照数据
     * @param packedOverlay 覆盖层数据
     * @param color 颜色
     * @param partialTick 插值进度
     * @param force 是否强制渲染（跳过剔除）
     * @param skipAcceleration 是否跳过加速管线（当前mesh层无加速路径，保留参数用于前向兼容）
     */
    @OnlyIn(Dist.CLIENT)
    @JvmOverloads
    fun renderVertexes(
        matrix4f: Matrix4f,
        normal3f: Matrix3f,
        buffer: VertexConsumer,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        partialTick: Float,
        force: Boolean = false,
        skipAcceleration: Boolean = false
    ) {
        emit(matrix4f, normal3f, buffer, packedLight, packedOverlay, color, if (force) null else FaceCulling.current(buffer))
    }

    @OnlyIn(Dist.CLIENT)
    internal fun emit(
        matrix4f: Matrix4f, normal3f: Matrix3f, buffer: VertexConsumer,
        packedLight: Int, packedOverlay: Int, color: Int, culling: FaceCulling?
    ) {
        if (matrix4f.m00() == 0f && matrix4f.m01() == 0f && matrix4f.m02() == 0f &&
            matrix4f.m10() == 0f && matrix4f.m11() == 0f && matrix4f.m12() == 0f &&
            matrix4f.m20() == 0f && matrix4f.m21() == 0f && matrix4f.m22() == 0f) return

        culling?.transform(matrix4f)
        for (polygon in polygons) {
            fun emit(vertex: OMeshVertex) {
                // 每个面角都有自己的法线。非均匀缩放后重归一化，奇异变换下避免提交 NaN。
                val n = vertex.normal
                normal3f.transform(n.x.toFloat(), n.y.toFloat(), n.z.toFloat(), tmpNormal)
                val lengthSq = tmpNormal.lengthSquared()
                if (lengthSq > 0f && lengthSq.isFinite()) {
                    tmpNormal.normalize()
                } else {
                    val fallback = polygon.faceNormal
                    tmpNormal.set(fallback.x.toFloat(), fallback.y.toFloat(), fallback.z.toFloat())
                }

                // 变换顶点位置
                val worldPos = matrix4f.transformPosition(
                    vertex.position.x.toFloat(),
                    vertex.position.y.toFloat(),
                    vertex.position.z.toFloat(),
                    tmpPos
                )

                // 添加顶点到缓冲区
                buffer.addVertex(
                    worldPos.x(), worldPos.y(), worldPos.z(), color,
                    vertex.uv.x, vertex.uv.y,
                    packedOverlay, packedLight,
                    tmpNormal.x(), tmpNormal.y(), tmpNormal.z()
                )
            }
            polygon.forEachFanTriangle { _, a, b, c ->
                if (culling?.rejectTriangle(a.position, b.position, c.position) == true) return@forEachFanTriangle
                emit(a)
                emit(b)
                emit(c)
                emit(c)
            }
        }
    }

    companion object {
        /**
         * 从基岩版模型原始数据构建OMesh
         * 
         * @param normalizedUvs UV是否已归一化
         * @param positions 顶点位置数组 [[x, y, z], ...]
         * @param normals 顶点法线数组 [[nx, ny, nz], ...]
         * @param uvs 顶点UV数组 [[u, v], ...]
         * @param polys 多边形索引数组 [[[位置索引, 法线索引, UV索引], ...], ...]
         * @param textureWidth 纹理宽度
         * @param textureHeight 纹理高度
         * @return 构建完成的OMesh实例
         */
        fun fromRawData(
            normalizedUvs: Boolean,
            positions: List<List<Float>>,
            normals: List<List<Float>>,
            uvs: List<List<Float>>,
            polys: List<List<List<Int>>>,
            textureWidth: Int,
            textureHeight: Int
        ): OMesh = MeshData(
            normalizedUvs, textureWidth, textureHeight, positions, normals, uvs, Either.left(polys)
        ).bake()

        /** JSON 使用带索引的原始坐标，网络同步使用已烘焙的面角。 */
        @JvmStatic
        val CODEC: Codec<OMesh> = MeshData.CODEC

        /**
         * StreamCodec用于网络同步
         */
        @JvmStatic
        val STREAM_CODEC = object : StreamCodec<FriendlyByteBuf, OMesh> {
            override fun decode(buffer: FriendlyByteBuf): OMesh {
                val normalizedUvs = buffer.readBoolean()
                val textureWidth = buffer.readInt()
                val textureHeight = buffer.readInt()
                val polyCount = buffer.readInt()
                
                val polygons = mutableListOf<OMeshPolygon>()
                repeat(polyCount) {
                    val vertexCount = buffer.readByte().toInt()
                    val vertices = mutableListOf<OMeshVertex>()
                    repeat(vertexCount) {
                        val pos = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                        val normal = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                        val uv = SerializeHelper.VEC2_STREAM_CODEC.decode(buffer)
                        vertices.add(OMeshVertex(pos, normal, uv))
                    }
                    polygons.add(OMeshPolygon(vertices))
                }
                
                return OMesh(normalizedUvs, textureWidth, textureHeight, polygons)
            }
            
            override fun encode(buffer: FriendlyByteBuf, mesh: OMesh) {
                buffer.writeBoolean(mesh.normalizedUvs)
                buffer.writeInt(mesh.textureWidth)
                buffer.writeInt(mesh.textureHeight)
                buffer.writeInt(mesh.polygons.size)
                
                for (polygon in mesh.polygons) {
                    buffer.writeByte(polygon.vertices.size)
                    for (vertex in polygon.vertices) {
                        SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, vertex.position)
                        SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, vertex.normal)
                        SerializeHelper.VEC2_STREAM_CODEC.encode(buffer, vertex.uv)
                    }
                }
            }
        }

        /**
         * 用于列表序列化的StreamCodec
         */
        @JvmStatic
        val LIST_STREAM_CODEC: StreamCodec<FriendlyByteBuf, List<OMesh>> = STREAM_CODEC.apply(ByteBufCodecs.collection { mutableListOf() })
            .map({ it.toList() }, { it.toMutableList() })
    }
}
