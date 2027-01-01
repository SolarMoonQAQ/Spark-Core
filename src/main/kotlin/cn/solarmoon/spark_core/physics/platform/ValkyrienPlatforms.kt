package cn.solarmoon.spark_core.physics.platform

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraftforge.fml.ModList
import org.joml.Vector3d
import org.joml.Matrix3d
import org.valkyrienskies.core.api.events.PhysTickEvent
import org.valkyrienskies.core.api.ships.LoadedShip
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.api.shipWorld
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.isChunkInShipyard
import org.valkyrienskies.core.api.world.connectivity.ConnectionStatus
import net.minecraft.core.BlockPos
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.mod.common.getShipsIntersecting
import java.util.function.Consumer

/** 加载器主线程检测 VS。缺少可选模组时返回 null，避免解析实现类。 */
internal fun platformSource(): PlatformSource? = if (ModList.get().isLoaded("valkyrienskies")) ValkyrienPlatforms else null

private object ValkyrienPlatforms : PlatformSource {
    /** 主线程通过已加载舰船表按 ID 查找，跨维度或卸载时返回 null。 */
    override fun byId(level: Level, id: String): PlatformView? =
        level.shipWorld?.loadedShips?.getById(id.toLong())?.view(level)

    /** 主线程按船厂区块坐标查询已加载舰船，未命中返回 null。 */
    override fun at(level: Level, x: Int, z: Int): PlatformView? = level.getLoadedShipManagingPos(x, z)?.view(level)

    /** 主线程通过加载表核实空间索引命中的舰船，跳过未加载的船厂数据。 */
    override fun intersecting(level: Level, bounds: AABB, strict: Boolean): Iterable<PlatformView> {
        val loaded = level.shipWorld?.loadedShips ?: return emptyList()
        return level.getShipsIntersecting(bounds).mapNotNull {
            if (strict) loaded.getById(it.id)?.view(level) else MovingPlatforms.guarded { loaded.getById(it.id)?.view(level) }
        }
    }

    /** 主线程复制舰船姿态、速度及反馈资格。静态船保留区块查询和碰撞支撑。 */
    private fun LoadedShip.view(level: Level): PlatformView? {
        if (chunkClaimDimension != level.dimensionId) return null
        val pose = transform
        val frame = PlatformFrame.capture(chunkClaimDimension, id.toString(),
            pose.positionInShip, pose.positionInWorld, pose.shipToWorldRotation, pose.shipToWorldScaling,
            velocity, angularVelocity, acceptsReactions = this is ServerShip && !isStatic) ?: return null
        val box = worldAABB
        val bounds = AABB(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())
        return PlatformView(this, frame, bounds) { x, z ->
            if (level.getLoadedShipManagingPos(x, z)?.id != id) null else level.chunkSource.getChunkNow(x, z)
        }
    }

    /** 主线程在船厂区块尚未加载时核实 VS 记录的船体占用范围。 */
    override fun isActiveChunk(view: PlatformView, x: Int, z: Int): Boolean =
        (view.instance as LoadedShip).activeChunksSet.contains(x, z)

    /** 主线程用船厂局部空气格查询 VS 连通性，未知状态按外界水体处理。 */
    override fun sealed(level: Level, pos: BlockPos): Boolean {
        val world = level.shipWorld ?: return false
        return level.getShipsIntersecting(AABB(pos)).any { ship ->
            val local = BlockPos.containing(ship.worldToShip.transformPosition(
                Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
            ).mc())
            world.isIsolatedAir(local.x, local.y, local.z, level.dimensionId) == ConnectionStatus.DISCONNECTED
        }
    }

    /** 主线程判断船厂保留区域，船舶卸载时仍能屏蔽其存储区块。 */
    override fun isStorage(level: Level, x: Int, z: Int): Boolean = level.isChunkInShipyard(x, z)

    private val targets = java.util.concurrent.ConcurrentHashMap<String, PlatformReactions>()
    private var unsubscribe: (() -> Unit)? = null

    /** 主线程拒绝静态船，向本维度的 VS 物理线程交付一次世界冲量。 */
    override fun applyImpulse(level: ServerLevel, target: PlatformView, linear: Vec3, angular: Vec3): Boolean {
        if (!target.frame.acceptsReactions) return false
        val reactions = targets[level.dimensionId] ?: return false
        return reactions.explicit.offer(PlatformReactions.Impulse(target.frame, linear, angular, 0.0))
    }

    /** 主线程按维度注册，所有维度共用一个 VS 监听器。最后一个世界离开时解绑。 */
    override fun listen(level: ServerLevel, reactions: PlatformReactions): () -> Unit {
        val dimension = level.dimensionId
        if (unsubscribe == null) {
            val listener = vsApi.physTickEvent.on(Consumer<PhysTickEvent>(::apply))
            unsubscribe = { listener.unregister() }
        }
        targets[dimension] = reactions
        return {
            targets.remove(dimension, reactions)
            reactions.explicit.clear()
            if (targets.isEmpty()) {
                unsubscribe?.invoke()
                unsubscribe = null
            }
        }
    }

    /** VS 物理线程只读本步物理舰船。各时间片的冲量除以完整步长，合力作用于质心。 */
    private fun apply(event: PhysTickEvent) {
        val world = event.world
        val reactions = targets[world.dimension] ?: return
        val dt = event.delta
        if (!dt.isFinite() || dt <= 0.0) return
        while (true) apply(event, reactions, reactions.explicit.poll() ?: break)
        for (impulse in reactions.take(world.dimension, dt)) apply(event, reactions, impulse)
    }

    /**
     * VS 物理线程对当前舰船施加力和力矩。瞬时冲量在单步内全量交付，仅接触时间片参与倍率与限幅。
     * @param event 当前维度的物理步
     * @param reactions 本维度冲量队列
     * @param impulse 待交付的世界冲量
     */
    private fun apply(event: PhysTickEvent, reactions: PlatformReactions, impulse: PlatformReactions.Impulse) {
        reactions.applySafely {
            val world = event.world
            val dt = event.delta
            val frame = impulse.frame
            val ship = world.getShipById(frame.id.toLong()) ?: return@applySafely
            if (ship.isStatic) return@applySafely
            val pose = ship.transform
            if (pose.positionInShip.distanceSquared(frame.localPivot.vector()) > 1e-8 ||
                !frame.matchesMotion(pose.positionInWorld.mc()) ||
                kotlin.math.abs(pose.shipToWorldRotation.dot(frame.rotation())) < 0.85) return@applySafely
            val scale = if (impulse.seconds == 0.0) 1.0 else impulse.scale(
                ship.mass, Matrix3d(ship.momentOfInertia).invert(), pose.shipToWorldRotation, reactions.contactScale
            )
            if (scale <= 0.0) return@applySafely
            val force = impulse.linear.vector().mul(scale / dt)
            val torque = impulse.angular.vector().mul(scale / dt)
            if (!force.isFinite || !torque.isFinite) return@applySafely
            ship.applyWorldForceToBodyPos(force, Vector3d())
            ship.applyWorldTorque(torque)
        }
    }
}
