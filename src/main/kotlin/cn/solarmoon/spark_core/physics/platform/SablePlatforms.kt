package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.api.physicsLevelOrNull
import cn.solarmoon.spark_core.event.PhysicsSnapshotReadyEvent
import dev.ryanhcode.sable.api.physics.PhysicsPipelineBody
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer
import dev.ryanhcode.sable.companion.SableCompanion
import dev.ryanhcode.sable.companion.math.BoundingBox3d
import dev.ryanhcode.sable.neoforge.event.ForgeSablePrePhysicsTickEvent
import dev.ryanhcode.sable.physics.impl.none.StaticPhysicsPipeline
import dev.ryanhcode.sable.sublevel.ServerSubLevel
import dev.ryanhcode.sable.sublevel.SubLevel
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.fml.ModList
import net.neoforged.neoforge.common.NeoForge
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import java.util.UUID

/** 加载器主线程检测 Sable。缺少可选模组时返回 null，避免解析实现类。 */
internal fun platformSource(): PlatformSource? = if (ModList.get().isLoaded("sable")) SablePlatforms else null

/**
 * 主线程扣除质量分布变化造成的枢轴位移。Sable 的线速度来自相邻游戏刻的枢轴世界坐标差。
 * @param velocity Sable 记录的世界线速度，单位为格/秒
 * @param pivot 当前存储空间枢轴，单位为格
 * @param lastPivot 上一游戏刻的存储空间枢轴，单位为格
 * @param lastRotation 上一游戏刻的局部到世界旋转
 * @return 当前枢轴对应的同一物质点的世界线速度，单位为格/秒
 */
internal fun sablePivotVelocity(
    velocity: Vector3dc, pivot: Vector3dc, lastPivot: Vector3dc, lastRotation: Quaterniondc
): Vector3d {
    val shift = pivot.sub(lastPivot, Vector3d())
    return lastRotation.transform(shift).mul(-20.0).add(velocity)
}

private object SablePlatforms : PlatformSource {
    // Sable 1.2.2 满浸 1 m³ 的浮力为 10.5，默认重力加速度为 11，排水质量约为 1 kpg。
    // 以 Spark 默认水密度 1000 kg/m³ 近似标定质量单位。
    private const val KG_PER_KPG = 1000.0
    private val helper = SableCompanion.INSTANCE

    /** 主线程按 Sable UUID 查找仍在本维度的子世界，卸载时返回 null。 */
    override fun byId(level: Level, id: String): PlatformView? =
        SubLevelContainer.getContainer(level)?.getSubLevel(UUID.fromString(id))?.view(level)

    /** 主线程按存储区块坐标查找存活的子世界，未命中返回 null。 */
    override fun at(level: Level, x: Int, z: Int): PlatformView? =
        (helper.getContaining(level, x, z) as? SubLevel)?.view(level)

    /** 主线程取得与世界包围盒相交的刚性子世界，跳过失效实例。 */
    override fun intersecting(level: Level, bounds: AABB, strict: Boolean): Iterable<PlatformView> {
        val box = BoundingBox3d(bounds.minX, bounds.minY, bounds.minZ, bounds.maxX, bounds.maxY, bounds.maxZ)
        return helper.getAllIntersecting(level, box).mapNotNull {
            if (strict) (it as? SubLevel)?.view(level) else MovingPlatforms.guarded { (it as? SubLevel)?.view(level) }
        }
    }

    /** 主线程复制逻辑姿态，暂停时表面速度为零。区块访问限于当前子世界的地块。 */
    private fun SubLevel.view(level: Level): PlatformView? {
        if (this.level !== level || isRemoved) return null
        val pose = logicalPose()
        val moving = (this as? ServerSubLevel)?.takeIf { SubLevelPhysicsSystem.get(level)?.paused == false }
        val last = moving?.lastPose()
        val linear = if (last == null) Vector3d() else sablePivotVelocity(
            moving.latestLinearVelocity, pose.rotationPoint(), last.rotationPoint(), last.orientation()
        )
        // Sable 从 last⁻¹ · current 的局部转轴计算角速度。
        val angular = if (moving == null) Vector3d() else pose.orientation().transform(moving.latestAngularVelocity, Vector3d())
        val frame = PlatformFrame.capture(level.dimension().location().toString(), uniqueId.toString(),
            pose.rotationPoint(), pose.position(), pose.orientation(), pose.scale(), linear, angular) ?: return null
        val box = boundingBox()
        val bounds = AABB(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())
        return PlatformView(this, frame, bounds) { x, z ->
            val pos = ChunkPos(x, z)
            plot.getChunk(plot.toLocal(pos))?.takeIf { it.pos == pos }
        }
    }

    /** 主线程按区块坐标判断 Sable 地块保留区，包含当前未装载的地块。 */
    override fun isStorage(level: Level, x: Int, z: Int): Boolean = helper.isInPlotGrid(level, x, z)

    /** 主线程采样世界水体遮挡区域，包含转换到世界空间的子世界密封舱。 */
    override fun sealed(level: Level, pos: net.minecraft.core.BlockPos): Boolean =
        dev.ryanhcode.sable.sublevel.water_occlusion.WaterOcclusionContainer.getContainer(level)
            ?.isOccluded(net.minecraft.world.phys.Vec3.atCenterOf(pos)) == true

    /** 服务端主线程直接写入 Sable 动态刚体。暂停或静态管线拒绝本次请求。 */
    override fun applyImpulse(level: ServerLevel, target: PlatformView, linear: Vec3, angular: Vec3): Boolean {
        val system = SubLevelPhysicsSystem.get(level) ?: return false
        if (system.paused || system.pipeline is StaticPhysicsPipeline) return false
        val ship = target.instance as? ServerSubLevel ?: return false
        return applyToShip(system, ship, target.frame, linear, angular, 1.0 / KG_PER_KPG)
    }

    /**
     * 服务端主线程将世界冲量转到 Sable 刚体的局部坐标，校验质心与句柄。
     * @param system 本维度物理系统
     * @param ship 当前动态子世界
     * @param current 计算力臂时使用的质心对应的当前位姿
     * @param linear 世界线冲量，单位为 N·s
     * @param angular 绕质心的世界角冲量，单位为 N·m·s
     * @param scale 含 kg 到 kpg 换算的倍率
     * @return 有效刚体已接收冲量时为 true
     */
    private fun applyToShip(system: SubLevelPhysicsSystem, ship: ServerSubLevel, current: PlatformFrame,
                            linear: Vec3, angular: Vec3, scale: Double): Boolean {
        if (scale <= 0.0 || ship.runtimeId == PhysicsPipelineBody.NULL_RUNTIME_ID) return false
        val mass = ship.massTracker
        val center = mass.centerOfMass ?: return false
        if (mass.isInvalid || center.distanceSquared(current.localPivot.vector()) > 1e-10) return false
        val handle = system.getPhysicsHandle(ship) ?: return false
        if (!handle.isValid) return false
        handle.applyLinearAndAngularImpulse(
            current.toLocalDirection(linear).vector().mul(scale),
            current.toLocalDirection(angular).vector().mul(scale)
        )
        return true
    }

    /** 服务端主线程按维度注册物理步监听，返回对应的解绑操作。 */
    override fun listen(level: ServerLevel, reactions: PlatformReactions): () -> Unit {
        val listener = Feedback(level, reactions)
        NeoForge.EVENT_BUS.register(listener)
        return { NeoForge.EVENT_BUS.unregister(listener) }
    }

    class Feedback(private val level: ServerLevel, private val reactions: PlatformReactions) {
        /** 主线程在 Bullet 空闲时采样。Sable 暂停时跳过预步事件，暂停期间的接触仅用于承托。 */
        @SubscribeEvent
        fun sample(event: PhysicsSnapshotReadyEvent) {
            if (event.physicsLevel.mcLevel !== level) return
            reactions.paused = MovingPlatforms.guarded {
                val system = SubLevelPhysicsSystem.get(level)
                system == null || system.paused || system.pipeline is StaticPhysicsPipeline
            } != false
        }

        /** 服务端主线程在 Sable 求解前，将世界冲量和绕质心的角冲量旋转到当前局部坐标。 */
        @SubscribeEvent
        fun beforeStep(event: ForgeSablePrePhysicsTickEvent) {
            val system = event.physicsSystem
            if (system.level !== level || !level.server.isSameThread) return
            if (reactions.paused || system.paused || system.pipeline is StaticPhysicsPipeline) return
            val batch = reactions.take(level.dimension().location().toString(), event.timeStep)
            if (batch.isEmpty()) return
            val container = SubLevelContainer.getContainer(level) ?: return
            // partialPhysicsTick 指向本子步末端，预步回调读取的是步首姿态。
            val elapsed = (system.partialPhysicsTick * 0.05 - event.timeStep).coerceAtLeast(0.0)
            for (impulse in batch) reactions.applySafely {
                val frame = impulse.frame
                val ship = container.getSubLevel(UUID.fromString(frame.id)) as? ServerSubLevel ?: return@applySafely
                if (level.physicsLevelOrNull?.platformTerrain?.owns(frame.id, ship) != true) return@applySafely
                val current = ship.view(level)?.frame ?: return@applySafely
                if (!current.continuousFrom(frame, elapsed) || current.localPivot != frame.localPivot) return@applySafely
                val mass = ship.massTracker
                val scale = impulse.scale(mass.mass, mass.inverseInertiaTensor, current.rotation(),
                    KG_PER_KPG, reactions.contactScale)
                applyToShip(system, ship, current, impulse.linear, impulse.angular, scale)
            }
        }
    }
}
