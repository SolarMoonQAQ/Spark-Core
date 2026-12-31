package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.body.ManifoldPoint
import cn.solarmoon.spark_core.physics.toVec3
import cn.solarmoon.spark_core.physics.terrain.BlockPhysicsData
import cn.solarmoon.spark_core.util.toVec3
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3

/** 物理线程的移动接触面。仅依赖 Spark 和原版类型，涵盖地形节与实体装置。 */
interface PlatformSurface : PhysicsHost {
    /** 当前求解子步的不可变位姿，可跨线程保存。 */
    val frame: PlatformFrame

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
    fun contactBlock(point: ManifoldPoint): BlockPos =
        contactBlock(point.getPositionWorldDp().toVec3(), point.getNormalWorld().toVec3())

    /**
     * 物理线程按局部坐标读取与碰撞体一致的方块快照。
     * @param block 接触面所属平台的局部方块坐标
     * @return 空气、超出当前地形节或装置范围时返回 null
     */
    fun stateAt(block: BlockPos): BlockState?

    /**
     * 物理线程在接触回调内查询命中方块。
     * @param point 与本平台刚体同一侧的流形点
     * @return 采样状态，无法定位时返回 null
     */
    fun stateAt(point: ManifoldPoint): BlockState? = stateAt(contactBlock(point))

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
