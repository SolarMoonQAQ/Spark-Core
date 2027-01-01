package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.body.ReadOnlyManifoldPoint
import cn.solarmoon.spark_core.physics.toVec3
import cn.solarmoon.spark_core.physics.terrain.BlockPhysicsData
import cn.solarmoon.spark_core.util.toVec3
import com.jme3.bullet.collision.shapes.CollisionShape
import com.jme3.math.Matrix3f
import com.jme3.math.Vector3f
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape

private val EMPTY_BOUNDS = AABB(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)

/** 物理线程的移动接触面。仅依赖 Spark 和原版类型，涵盖地形节与实体装置。 */
abstract class PlatformSurface internal constructor() : PhysicsHost {
    /** 当前求解子步的不可变位姿，可跨线程保存。 */
    abstract val frame: PlatformFrame

    /** 仅供物理线程粗筛单个碰撞体。入场及换形时更新。 */
    @get:JvmSynthetic @set:JvmSynthetic
    internal var bodyBounds: AABB = EMPTY_BOUNDS

    /**
     * 物理线程查询平台局部方块在指定水平点的碰撞顶高，可跨已激活的节。
     * @param x 局部 X，单位为格，保留格内小数
     * @param y 待查询方块的局部整数 Y
     * @param z 局部 Z，单位为格，保留格内小数
     * @return 局部顶面 Y，单位为格。位置无效、未激活或该点无碰撞时返回 NaN
     */
    abstract fun collisionTop(x: Double, y: Int, z: Double): Double

    /**
     * 物理线程从外表面向方块内部退 1 毫格，避免正向面落在相邻空气格。
     * @param point 平台侧世界接触点，单位为格
     * @param outward 平台指向外部的世界单位法线
     * @return 平台局部坐标，实体装置的坐标仅能用于查询该装置
     */
    fun contactBlock(point: Vec3, outward: Vec3): BlockPos =
        BlockPos.containing(frame.toLocal(point.subtract(outward.scale(0.001))))

    /**
     * 物理线程在回调内读取平台侧流形点，自动处理 A/B 法线方向。
     * @param point 平台这一侧的接触点
     * @return 接触方块的平台局部坐标
     */
    open fun contactBlock(point: ReadOnlyManifoldPoint): BlockPos =
        contactBlock(point.getPositionWorldDp().toVec3(), point.getNormalWorld().toVec3())

    /**
     * 物理线程按局部坐标读取与碰撞体一致的方块快照。
     * @param block 接触面所属平台的局部方块坐标
     * @return 空气、未激活的节或不属于本平台时返回 null
     */
    abstract fun stateAt(block: BlockPos): BlockState?

    /**
     * 物理线程在接触回调内查询命中方块。
     * @param point 与本平台刚体同一侧的流形点
     * @return 采样状态，无法定位时返回 null
     */
    fun stateAt(point: ReadOnlyManifoldPoint): BlockState? = stateAt(contactBlock(point))

    /**
     * 物理线程按接触处的世界环境计算湿滑系数。流体来自地形快照，水体遮挡和露天降雨按上一轮接触采样。
     * @param worldBlock 接触面内侧的世界方块坐标，单位为格
     * @param material 命中方块的物理材质
     * @return 湿滑系数，范围 0..1，环境未知时采用材质的基础值
     */
    fun slipAt(worldBlock: BlockPos, material: BlockPhysicsData): Float {
        val above = worldBlock.above()
        val submerged = physicsLevel.isSubmerged(above.x + 0.5, above.y + 0.001, above.z + 0.5)
        val humidity = physicsLevel.platformContacts?.wetness?.humidity(above, submerged) ?: 0f
        return (material.baseSlip + humidity * material.slipFactor).coerceIn(0f, 1f)
    }
}

/** 物理线程在建形时取一次相对刚体原点的外包盒，双精度加回平台局部原点。 */
internal fun CollisionShape.localBounds(origin: Vec3): AABB {
    val box = boundingBoxWithoutRecalculate(Vector3f.ZERO, Matrix3f.IDENTITY, null)
    val center = box.getCenter(null)
    val x = origin.x + center.x
    val y = origin.y + center.y
    val z = origin.z + center.z
    return AABB(x - box.xExtent, y - box.yExtent, z - box.zExtent,
        x + box.xExtent, y + box.yExtent, z + box.zExtent)
}

/** 建形时按格内坐标冻结有效子盒，排除不能交给 Bullet 的退化形状。 */
internal fun VoxelShape.collisionBoxes(): List<AABB> {
    val boxes = ArrayList<AABB>()
    forAllBoxes { x0, y0, z0, x1, y1, z1 ->
        if (x1 > x0 && y1 > y0 && z1 > z0) boxes.add(AABB(x0, y0, z0, x1, y1, z1))
    }
    return boxes
}

/** 物理线程按半开区间检查方块子盒，格内空隙返回 NaN。 */
internal fun List<AABB>.collisionTop(dx: Double, y: Int, dz: Double): Double {
    // 极小负坐标减去向下取整的块坐标时，格内小数可能舍入到右端点 1.0。
    val x = if (dx == 1.0) Math.nextDown(1.0) else dx
    val z = if (dz == 1.0) Math.nextDown(1.0) else dz
    var top = Double.NEGATIVE_INFINITY
    for (i in indices) {
        val box = this[i]
        if (x >= box.minX && x < box.maxX && z >= box.minZ && z < box.maxZ && box.maxY > top) top = box.maxY
    }
    return if (top.isFinite()) y + top else Double.NaN
}
