package cn.solarmoon.spark_core.physics.level

import cn.solarmoon.spark_core.SparkCoreConfig
import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.api.processTasks
import cn.solarmoon.spark_core.event.PhysicsInputEvent
import cn.solarmoon.spark_core.event.PhysicsLevelInitEvent
import cn.solarmoon.spark_core.mixin_interface.ILevelMixin
import cn.solarmoon.spark_core.util.PPhase
import cn.solarmoon.spark_core.util.TaskSubmitOffice
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.level.ChunkTicketLevelUpdatedEvent
import net.minecraftforge.event.level.LevelEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent

object PhysicsLevelApplier {

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun load(event: LevelEvent.Load) {
        val level = event.level
        if (level is Level) {
            // 初始化物理世界(客户端在客户端监听器进行)
            if (level is ServerLevel) {
                val singleThread = SparkCoreConfig.SINGLE_THREAD_PHYSICS.get()
                (level as ILevelMixin).setPhysicsLevel(ServerPhysicsLevel(level as ServerLevel, 5, singleThread))
                level.physicsLevel.start {
                    // 从 SavedData 恢复区块高程索引（投影片加载前恢复索引数据）
                    level.physicsLevel.terrainManager.loadFromAttachment(level)
                    // 广播通知物理世界初始化完成
                    MinecraftForge.EVENT_BUS.post(PhysicsLevelInitEvent(level.physicsLevel))
                }
            }
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun unLoad(event: LevelEvent.Unload) {
        val level = event.level
        if (level is Level) {
            (level as? TaskSubmitOffice)?.closeTaskOffice("Minecraft Level unloaded")
            level.physicsLevel.close()
        }
    }

    /**
     * 世界保存时持久化区块高程索引到 Forge SavedData。
     */
    @SubscribeEvent
    fun save(event: LevelEvent.Save) {
        val level = event.level
        if (level is ServerLevel) {
            level.physicsLevel.terrainManager.saveToAttachment(level)
        }
    }

    /**
     * 维度主线程在 START 同步接收输入，交付任务后请求步进，在 END 交付待结算结果。
     * @param event 当前维度的游戏刻阶段
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun mcLevelTask(event: TickEvent.LevelTickEvent) {
        val level = event.level
        if (event.phase == TickEvent.Phase.START) {
            MinecraftForge.EVENT_BUS.post(PhysicsInputEvent(level))
            level.processTasks(PPhase.ALL)
            level.processTasks(PPhase.PRE)
            level.physicsLevel.requestStep()
        } else {
            level.processTasks(PPhase.ALL)
            level.processTasks(PPhase.POST)
        }
    }

    /**
     * 区块加载时触发地形刚体管理器相关方法
     */
    @SubscribeEvent
    fun chunkLoad(event: ChunkEvent.Load) {
        val level = event.level as Level
        val physLevel: PhysicsLevel = level.physicsLevel
        physLevel.terrainManager.onChunkLoaded(event.chunk.pos, event.chunk as LevelChunk)
    }

    /**
     * 区块卸载时触发地形刚体管理器相关方法
     */
    @SubscribeEvent
    fun chunkUnload(event: ChunkEvent.Unload) {
        val level = event.level as Level
        val physLevel: PhysicsLevel = level.physicsLevel
        physLevel.terrainManager.onChunkUnloaded(event.chunk.pos)
    }

    @SubscribeEvent
    fun chunkTicketUpdate(event: ChunkTicketLevelUpdatedEvent) {
        val level = event.level as Level
        val physLevel: PhysicsLevel = level.physicsLevel
        val chunkPos = ChunkPos(event.chunkPos)
        // 卸载优先级过低的物理区块，而非等到区块卸载事件触发
        if (event.newTicketLevel > 33 && physLevel.tickCount > 0 && physLevel.terrainManager.loaded(chunkPos)) {
            physLevel.terrainManager.unloadPhysicsChunk(chunkPos)
        }
    }

}
