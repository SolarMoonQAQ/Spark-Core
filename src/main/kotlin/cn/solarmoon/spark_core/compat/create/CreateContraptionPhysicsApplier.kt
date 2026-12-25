package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.api.physicsLevelOrNull
import cn.solarmoon.spark_core.physics.body.removePhysicsBody
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import com.simibubi.create.content.contraptions.AbstractContraptionEntity
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.world.level.Level
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent
import net.neoforged.neoforge.event.level.LevelEvent
import net.neoforged.neoforge.event.tick.EntityTickEvent
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Create 装置物理联动事件处理器。
 *
 * 关键设计：
 * 1) 以 [PhysicsLevel] 分桶存储宿主，避免单人游戏下客户端/服务端同 ID 串线；
 * 2) `Contraption -> Host` 使用弱键映射，服务于 Mixin 的脏标记回调；
 * 3) 生命周期事件与物理同步事件均只处理当前 level 对应分桶。
 */
object CreateContraptionPhysicsApplier {

    /**
     * 分桶存储：PhysicsLevel -> (entityId -> host)。
     *
     * 说明：
     * - 客户端 PhysicsLevel 与服务端 PhysicsLevel 为不同实例；
     * - 即便 entityId 相同，也会落在不同桶中，天然隔离。
     */
    private val hostsByLevel =
        ConcurrentHashMap<PhysicsLevel, ConcurrentHashMap<Int, CreateContraptionPhysicsHost>>()

    /**
     * Contraption -> Host（弱键）。
     *
     * 用于在 `Contraption.invalidateColliders()` 时快速将对应宿主标记为脏。
     */
    private val hostsByContraption =
        Collections.synchronizedMap(WeakHashMap<Contraption, CreateContraptionPhysicsHost>())

    /**
     * 获取（或创建）指定 physics level 的宿主分桶。
     */
    private fun bucket(level: PhysicsLevel): ConcurrentHashMap<Int, CreateContraptionPhysicsHost> {
        return hostsByLevel.computeIfAbsent(level) { ConcurrentHashMap() }
    }

    /**
     * 绑定 Contraption 与宿主对象映射。
     *
     * 由 Host 在检测到装置切换时调用。
     */
    fun bindContraption(contraption: Contraption, host: CreateContraptionPhysicsHost) {
        hostsByContraption[contraption] = host
    }

    /**
     * 供 Mixin 调用：Create 通知碰撞器失效时，将宿主标记为脏。
     */
    fun markDirty(contraption: Contraption) {
        hostsByContraption[contraption]?.markShapeDirty()
    }

    /**
     * 装置进入世界时创建并挂载运动学刚体。
     */
    @SubscribeEvent
    fun onEntityJoin(event: EntityJoinLevelEvent) {
        if (!CreateCompat.IS_LOADED) return
        val entity = event.entity as? AbstractContraptionEntity ?: return
        val level = event.level ?: return
        val physicsLevel = level.physicsLevelOrNull ?: return

        val host = bucket(physicsLevel).computeIfAbsent(entity.id) {
            CreateContraptionPhysicsHost(physicsLevel)
        }
        host.bindEntity(entity)

        // 若当前已有 contraption，立即在主线程预构建初始形状并发布零速度初始快照。
        if (entity.contraption != null) {
            host.onSyncTick(entity)
        }

        // 在物理线程中应用初始形状与位姿后挂载进 Bullet 世界，避免首帧停在原点。
        physicsLevel.submitImmediateTask {
            if (!host.isDisposed && !host.body.isInWorld) {
                host.applyPendingStateOnPhysicsThread()
                physicsLevel.world.addCollisionObject(host.body)
            }
        }
    }

    /**
     * 装置离开世界时释放宿主并移除刚体。
     */
    @SubscribeEvent
    fun onEntityLeave(event: EntityLeaveLevelEvent) {
        if (!CreateCompat.IS_LOADED) return
        val entity = event.entity as? AbstractContraptionEntity ?: return
        val level = event.level ?: return
        val physicsLevel = level.physicsLevelOrNull ?: return

        val levelBucket = hostsByLevel[physicsLevel] ?: return
        val host = levelBucket.remove(entity.id) ?: return

        host.dispose()
        host.currentContraption?.let { hostsByContraption.remove(it) }
        entity.contraption?.let { hostsByContraption.remove(it) }
        physicsLevel.mcLevel.removePhysicsBody(host.body)
    }

    /**
     * 主线程同步周期回调（tick 结束后触发，确保位姿已更新）。
     *
     * 这里按“实体所在 level 的 physicsLevel 分桶”定位 host，避免跨端误命中。
     * 物理线程更新由 [CreateContraptionPhysicsHost] 内部通过 `body.onPrePhysicsTick` 注册，
     * 不再额外监听 `PhysicsEntityTickEvent` 以免重复步进。
     */
    @SubscribeEvent
    fun onEntityTick(event: EntityTickEvent.Post) {
        if (!CreateCompat.IS_LOADED) return
        val entity = event.entity as? AbstractContraptionEntity ?: return
        if (entity.isRemoved) return
        val physicsLevel = entity.level().physicsLevelOrNull ?: return
        val host = hostsByLevel[physicsLevel]?.get(entity.id) ?: return
        host.onSyncTick(entity)
    }

    /**
     * 世界卸载时清理对应分桶
     *
     * 说明：
     * - 该清理用于兜底防泄漏（例如异常流程下未触发完整实体离场事件）；
     * - 只处理当前卸载 level 对应的 physicsLevel，不影响其他维度/端
     */
    @SubscribeEvent
    fun onLevelUnload(event: LevelEvent.Unload) {
        if (!CreateCompat.IS_LOADED) return
        val level = event.level as? Level ?: return
        val physicsLevel = level.physicsLevelOrNull ?: return
        val levelBucket = hostsByLevel.remove(physicsLevel) ?: return

        levelBucket.values.forEach { host ->
            host.dispose()
            host.currentContraption?.let { hostsByContraption.remove(it) }
            physicsLevel.mcLevel.removePhysicsBody(host.body)
        }
        levelBucket.clear()
    }
}
