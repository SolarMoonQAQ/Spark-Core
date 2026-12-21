package cn.solarmoon.spark_core.animation.model.origin

import net.minecraft.core.Direction
import org.joml.Vector3f

/**
 * 多边形的面，能够修正传入顶点的正确映射位置，并给出法线方向
 */
data class OPolygon(
    val vertexes: Array<OVertex>,
    var u1: Float,
    var v1: Float,
    var u2: Float,
    var v2: Float,
    val textureWidth: Float,
    val textureHeight: Float,
    val mirror: Boolean,
    val direction: Direction,
    val isBoxUv: Boolean
) {

    // 镜像会交换实际面的位置。保留对外返回副本，渲染时直接读取缓存。
    internal val geometricNormal: Vector3f
    internal val corners = OVertexSet.indicesForQuad(direction, isBoxUv, mirror)
    val normal get() = Vector3f(geometricNormal)

    /** 四个原始 UV 值全零时视为缺面；从纹理原点开始但有非零范围的面仍然存在。 */
    internal val hasUv get() = u1 != 0f || u2 != 0f || v1 != 0f || v2 != 0f

    /**
     * 多边形的尺寸(长度量纲)，根据顶点包围盒粗略估算
     */
    val size: Float

    /**
     * 多边形的中心位置，在初始化时缓存
     */
    val center: Vector3f

    init {
        // 暂且先分为两个不同的算法吧，能跑就行
        if (!isBoxUv) {
            if (mirror) {
                val tempWidth = u2
                u2 = u1
                u1 = tempWidth
            }

            vertexes[1] = vertexes[1].remap(u1 / textureWidth, v1 / textureHeight)
            vertexes[0] = vertexes[0].remap((u1 + u2) / textureWidth, v1 / textureHeight)
            vertexes[3] = vertexes[3].remap((u1 + u2) / textureWidth, (v1 + v2) / textureHeight)
            vertexes[2] = vertexes[2].remap(u1 / textureWidth, (v1 + v2) / textureHeight)
        } else {
            if (!mirror) {
                val tempWidth = u2
                u2 = u1
                u1 = tempWidth
            }

            vertexes[0] = vertexes[0].remap(u1 / textureWidth, v1 / textureHeight)
            vertexes[1] = vertexes[1].remap(u2 / textureWidth, v1 / textureHeight)
            vertexes[2] = vertexes[2].remap(u2 / textureWidth, v2 / textureHeight)
            vertexes[3] = vertexes[3].remap(u1 / textureWidth, v2 / textureHeight)
        }

        // Cube 的矩形面由对角线确定尺寸。零厚度方块的侧边可能退化为一条线。
        val (a, b, c) = vertexes
        val diagonal = Vector3f(c.x - a.x, c.y - a.y, c.z - a.z)
        size = diagonal.length()
        val cross = Vector3f(b.x - a.x, b.y - a.y, b.z - a.z).cross(diagonal)
        geometricNormal = if (cross.lengthSquared() > 0f) cross.normalize() else direction.step()

        // 计算多边形中心位置
        center = Vector3f()
        for (vertex in vertexes) {
            center.add(vertex.x, vertex.y, vertex.z)
        }
        center.div(vertexes.size.toFloat())
    }

    companion object {
        fun of(vertexSet: OVertexSet, cube: OCube, direction: Direction): OPolygon {
            val uvUnion = cube.uvUnion
            if (uvUnion.isBoxUv) {
                var u1 = 0f; var v1 = 0f; var u2 = 0f; var v2 = 0f
                val uv = uvUnion.uv!!
                val size = cube.size.scale(16.0).toVector3f().floor()
                val uvSet = arrayOf(
                    uv.x,
                    uv.x + size.z,
                    uv.x + size.z + size.x,
                    uv.x + size.z + size.x + size.x,
                    uv.x + size.z + size.x + size.z,
                    uv.x + size.z + size.x + size.z + size.x,
                    uv.y,
                    uv.y + size.z,
                    uv.y + size.z + size.y
                )
                when (direction) {
                    Direction.WEST -> {
                        u1 = uvSet[2]; v1 = uvSet[7]
                        u2 = uvSet[4]; v2 = uvSet[8]
                    }

                    Direction.EAST -> {
                        u1 = uvSet[0]; v1 = uvSet[7]
                        u2 = uvSet[1]; v2 = uvSet[8]
                    }

                    Direction.NORTH -> {
                        u1 = uvSet[1]; v1 = uvSet[7]
                        u2 = uvSet[2]; v2 = uvSet[8]
                    }

                    Direction.SOUTH -> {
                        u1 = uvSet[4]; v1 = uvSet[7]
                        u2 = uvSet[5]; v2 = uvSet[8]
                    }

                    Direction.UP -> {
                        u1 = uvSet[1]; v1 = uvSet[6]
                        u2 = uvSet[2]; v2 = uvSet[7]
                    }

                    Direction.DOWN -> {
                        u1 = uvSet[2]; v1 = uvSet[7]
                        u2 = uvSet[3]; v2 = uvSet[7] - size.z.toFloat()
                    }
                }
                return OPolygon(
                    vertexSet.verticesForQuad(direction, true, cube.mirror),
                    u1, v1,
                    u2, v2,
                    cube.textureWidth.toFloat(),
                    cube.textureHeight.toFloat(),
                    cube.mirror,
                    direction,
                    true
                )
            } else if (uvUnion.faceUV != null && uvUnion.faceUV[direction] != null) {
                val uv = uvUnion.faceUV[direction]!!.uv
                val size = uvUnion.faceUV[direction]!!.uvSize
                return OPolygon(
                    vertexSet.verticesForQuad(direction, false, cube.mirror),
                    uv.x, uv.y,
                    size.x, size.y,
                    cube.textureWidth.toFloat(),
                    cube.textureHeight.toFloat(),
                    cube.mirror,
                    direction,
                    false
                )
            } else {
                return OPolygon(
                    vertexSet.verticesForQuad(direction, false, cube.mirror),
                    0f, 0f,
                    0f, 0f,
                    cube.textureWidth.coerceAtLeast(1).toFloat(),
                    cube.textureHeight.coerceAtLeast(1).toFloat(),
                    cube.mirror,
                    direction,
                    false
                )
            }
        }
    }

}
