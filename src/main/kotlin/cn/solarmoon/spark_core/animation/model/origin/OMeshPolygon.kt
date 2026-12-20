package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.animation.model.surface.unitOr
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3

/**
 * 网格多边形面，由多个顶点组成
 * 支持三角形、四边形等任意凸多边形
 * 
 * @property vertices 多边形顶点列表
 * @property vertexCount 顶点数量（缓存）
 */
data class OMeshPolygon(
    val vertices: List<OMeshVertex>
) {
    /**
     * 顶点数量（缓存）
     */
    val vertexCount: Int = vertices.size

    /** 按 `(0, i, i + 1)` 的扇形拓扑遍历三角形，并传出从零开始的面内三角形索引。 */
    inline fun forEachFanTriangle(consume: (Int, OMeshVertex, OMeshVertex, OMeshVertex) -> Unit) {
        for (i in 1 until vertices.lastIndex) {
            consume(i - 1, vertices[0], vertices[i], vertices[i + 1])
        }
    }

    /** QUADS 通道中的每个独立四元组只表示一个扇形三角形，不跨多边形拼接。 */
    internal inline fun forEachRenderQuadVertex(consume: (OMeshVertex) -> Unit) {
        forEachFanTriangle { _, a, b, c ->
            consume(a)
            consume(b)
            consume(c)
            consume(c)
        }
    }

    /** 检查顶点顺序是否支持凸多边形的扇形三角化；共线面交给表面提取跳过退化三角形。 */
    internal fun supportsConvexFan(): Boolean {
        if (vertices.size <= 3) return true
        val origin = vertices.first().position
        var area = Vec3.ZERO
        var scaleSq = 0.0
        forEachFanTriangle { _, _, b, c ->
            val ab = b.position.subtract(origin)
            val ac = c.position.subtract(origin)
            val cross = ab.cross(ac)
            if (cross.lengthSqr() > area.lengthSqr()) area = cross
            scaleSq = maxOf(scaleSq, ab.lengthSqr(), ac.lengthSqr())
        }
        if (area.lengthSqr() == 0.0) return true
        val tolerance = area.length() * scaleSq * 1e-9
        for (i in vertices.indices) {
            val start = vertices[i].position
            val end = vertices[(i + 1) % vertices.size].position
            val edge = end.subtract(start)
            if (vertices.any { edge.cross(it.position.subtract(start)).dot(area) < -tolerance }) return false
        }
        return true
    }
    
    /**
     * 计算多边形中心（用于面剔除）
     */
    val center: Vec3 by lazy {
        vertices.fold(Vec3.ZERO) { acc, v -> acc.add(v.position) }
            .scale(1.0 / vertices.size)
    }
    
    /** Meshy 每个面只贡献一次未归一化的叉积，前三点共线时使用同一扇形内的有效三角形。 */
    internal fun areaVector(): Vec3 {
        forEachFanTriangle { _, a, b, c ->
            val cross = b.position.subtract(a.position).cross(c.position.subtract(a.position))
            if (cross.lengthSqr() > 0.0) return cross
        }
        return Vec3.ZERO
    }

    /** 仅在文件法线无效时兜底，退化面在加载时跳过。 */
    val faceNormal: Vec3 by lazy { areaVector().unitOr(Vec3(0.0, 1.0, 0.0)) }

    /**
     * 检查多边形是否为三角形
     */
    val isTriangle: Boolean get() = vertexCount == 3
    
    /**
     * 检查多边形是否为四边形
     */
    val isQuad: Boolean get() = vertexCount == 4
    
    companion object {
        /**
         * 从原始索引数据创建多边形
         * 
         * @param polyIndices 多边形索引数组 [[位置索引, 法线索引, UV索引], ...]
         * @param positions 位置数据数组
         * @param normals 法线数据数组
         * @param uvs UV数据数组
         * @param textureWidth 纹理宽度
         * @param textureHeight 纹理高度
         * @param normalizedUvs UV是否已归一化
         * @return 构建好的多边形
         */
        fun fromRawIndices(
            polyIndices: List<List<Int>>,
            positions: List<List<Float>>,
            normals: List<List<Float>>,
            uvs: List<List<Float>>,
            textureWidth: Int,
            textureHeight: Int,
            normalizedUvs: Boolean
        ): OMeshPolygon {
            require(polyIndices.size in 2..Byte.MAX_VALUE.toInt()) { "invalid corner count ${polyIndices.size}" }
            // Meshy 用 A 补齐 ABC 和 AB，其他导出器也可能用 C 补齐 ABC。只折叠完全一致的角点。
            var count = polyIndices.size
            while (count > 2 && (polyIndices[count - 1] == polyIndices.first() ||
                        polyIndices[count - 1] == polyIndices[count - 2])) count--

            val vertices = List(count) { corner ->
                val indices = polyIndices[corner]
                require(indices.size == 3) { "corner $corner requires [position, normal, uv]" }
                val (posIdx, normalIdx, uvIdx) = indices
                val pos = positions.vector(posIdx, 3, "positions", corner)
                val uv = uvs.vector(uvIdx, 2, "uvs", corner)
                val normal = if (normals.isEmpty() && normalIdx == 0) Vec3.ZERO
                    else normals.vector(normalIdx, 3, "normals", corner).toVec3()
                OMeshVertex.fromRawData(
                    pos.toVec3(), normal, Vec2(uv[0], uv[1]), textureWidth, textureHeight, normalizedUvs
                )
            }
            return OMeshPolygon(vertices)
        }

        private fun List<List<Float>>.vector(index: Int, size: Int, field: String, corner: Int): List<Float> {
            val values = getOrNull(index)
            require(values != null && values.size == size && values.all { it.isFinite() }) {
                "corner $corner has invalid $field[$index], expected $size finite values"
            }
            return values
        }

        private fun List<Float>.toVec3() = Vec3(this[0].toDouble(), this[1].toDouble(), this[2].toDouble())
    }
}
