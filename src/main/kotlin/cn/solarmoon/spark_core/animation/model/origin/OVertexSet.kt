package cn.solarmoon.spark_core.animation.model.origin

import net.minecraft.core.Direction
import net.minecraft.world.phys.Vec3

data class OVertexSet(
    val bottomLeftBack: OVertex,
    val bottomRightBack: OVertex,
    val topLeftBack: OVertex,
    val topRightBack: OVertex,
    val topLeftFront: OVertex,
    val topRightFront: OVertex,
    val bottomLeftFront: OVertex,
    val bottomRightFront: OVertex
) {
    constructor(origin: Vec3, size: Vec3, inflate: Double) : this(
        OVertex((origin.x - inflate).toFloat(), (origin.y - inflate).toFloat(), (origin.z - inflate).toFloat()),
        OVertex((origin.x - inflate).toFloat(), (origin.y - inflate).toFloat(), (origin.z + size.z + inflate).toFloat()),
        OVertex((origin.x - inflate).toFloat(), (origin.y + size.y + inflate).toFloat(), (origin.z - inflate).toFloat()),
        OVertex((origin.x - inflate).toFloat(), (origin.y + size.y + inflate).toFloat(), (origin.z + size.z + inflate).toFloat()),
        OVertex((origin.x + size.x + inflate).toFloat(), (origin.y + size.y + inflate).toFloat(), (origin.z - inflate).toFloat()),
        OVertex((origin.x + size.x + inflate).toFloat(), (origin.y + size.y + inflate).toFloat(), (origin.z + size.z + inflate).toFloat()),
        OVertex((origin.x + size.x + inflate).toFloat(), (origin.y - inflate).toFloat(), (origin.z - inflate).toFloat()),
        OVertex((origin.x + size.x + inflate).toFloat(), (origin.y - inflate).toFloat(), (origin.z + size.z + inflate).toFloat())
    )

    internal val corners = arrayOf(
        bottomLeftBack, bottomRightBack, topLeftBack, topRightBack,
        topLeftFront, topRightFront, bottomLeftFront, bottomRightFront
    )

    private fun vertices(indices: IntArray) = Array(4) { corners[indices[it]] }

    val quadWest get() = vertices(west)
    val quadEast get() = vertices(east)
    val quadNorth get() = vertices(north)
    val quadSouth get() = vertices(south)
    val quadUp get() = vertices(up)
    val quadDown get() = vertices(down)

    fun verticesForQuad(direction: Direction, boxUV: Boolean, mirror: Boolean) =
        vertices(indicesForQuad(direction, boxUV, mirror))

    companion object {
        // 渲染与剔除使用同一组角点索引。UV 重映射会复制顶点，不能依赖对象身份。
        private val west = intArrayOf(3, 2, 0, 1)
        private val east = intArrayOf(4, 5, 7, 6)
        private val north = intArrayOf(2, 4, 6, 0)
        private val south = intArrayOf(5, 3, 1, 7)
        private val up = intArrayOf(3, 5, 4, 2)
        private val down = intArrayOf(0, 6, 7, 1)

        internal fun indicesForQuad(direction: Direction, boxUV: Boolean, mirror: Boolean) = when (direction) {
            Direction.WEST -> if (mirror) east else west
            Direction.EAST -> if (mirror) west else east
            Direction.NORTH -> north
            Direction.SOUTH -> south
            Direction.UP -> if (mirror && !boxUV) down else up
            Direction.DOWN -> if (mirror && !boxUV) up else down
        }
    }
}
