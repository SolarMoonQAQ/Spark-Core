package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.api.physicsLevelOrNull
import cn.solarmoon.spark_core.physics.platform.ContraptionView
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms
import com.simibubi.create.content.contraptions.AbstractContraptionEntity
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.world.level.Level
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent
import net.neoforged.neoforge.event.level.LevelEvent
import net.neoforged.neoforge.event.tick.EntityTickEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 每个逻辑端按 Level 隔离装置。可选模组的类仅在已注册的事件适配器中使用。 */
object CreateContraptionPhysicsApplier {
    private val hosts = ConcurrentHashMap<Level, MutableMap<UUID, CreateContraptionPhysicsHost>>()
    private val views = ConcurrentHashMap<Level, MutableMap<UUID, ContraptionView>>()

    init {
        MovingPlatforms.contraptions = views
    }

    /** 主线程接收 Create 碰撞形状失效通知，下一次装置采样时重建结构。 */
    fun markDirty(contraption: Contraption) {
        val entity = contraption.entity ?: return
        val host = hosts[entity.level()]?.get(entity.uuid) ?: return
        if (host.contraption !== contraption) return
        host.invalidateShape()
        // 撤销逻辑查询，保留包围盒供主线程在换形期间判断地形尚未就绪。
        views[host.physicsLevel.mcLevel]?.get(host.id)?.frame = null
    }

    /** 主线程在实体入场时采集可用的装置，尚未收到结构时等待实体更新。 */
    @SubscribeEvent(priority = net.neoforged.bus.api.EventPriority.LOWEST)
    fun onEntityJoin(event: EntityJoinLevelEvent) {
        val entity = event.entity as? AbstractContraptionEntity ?: return
        if (!event.isCanceled) sync(entity)
    }

    /** 主线程在实体位姿更新后同步本刻的装置快照。 */
    @SubscribeEvent
    fun onEntityTick(event: EntityTickEvent.Post) {
        val entity = event.entity as? AbstractContraptionEntity ?: return
        if (!entity.isRemoved) sync(entity)
    }

    /**
     * 主线程按实体身份同步装置，结构对象切换时重建运动基准与碰撞几何。
     * @param entity 当前世界内的装置实体
     */
    private fun sync(entity: AbstractContraptionEntity) {
        val level = entity.level()
        val id = entity.uuid
        val contraption = entity.contraption
        var host = hosts[level]?.get(id)
        if (host != null && host.contraption !== contraption) {
            remove(level, id)
            host = null
        }
        if (contraption == null) return
        if (host == null) {
            val physics = level.physicsLevelOrNull ?: return
            host = CreateContraptionPhysicsHost(physics, entity, contraption)
            hosts.computeIfAbsent(level) { HashMap() }[id] = host
        }
        views.computeIfAbsent(level) { HashMap() }[id] = host.onSyncTick(entity)
    }

    /** 主线程在装置离场时立即撤销查询并安排物理线程摘除刚体。 */
    @SubscribeEvent
    fun onEntityLeave(event: EntityLeaveLevelEvent) {
        val entity = event.entity as? AbstractContraptionEntity ?: return
        remove(event.level, entity.uuid)
    }

    /** 主线程按本维度的装置 UUID 解除结构与宿主的绑定。 */
    private fun remove(level: Level, id: UUID) {
        views[level]?.remove(id)
        val host = hosts[level]?.remove(id) ?: return
        host.dispose()
    }

    /** 主线程在维度卸载时释放索引，即便对应的物理世界已关闭。 */
    @SubscribeEvent
    fun onLevelUnload(event: LevelEvent.Unload) {
        val level = event.level as? Level ?: return
        views.remove(level)
        hosts.remove(level)?.values?.forEach { host ->
            host.dispose()
        }
    }
}
