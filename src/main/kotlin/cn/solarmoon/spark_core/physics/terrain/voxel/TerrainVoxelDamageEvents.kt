package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.level.ChunkDataEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.level.ChunkWatchEvent
import net.minecraftforge.event.level.LevelEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent

/**
 * 地形微体素破坏的公共生命周期事件监听（1.20.1 Forge：服务端区块 NBT 持久化/加载/同步/恢复/刷包）。
 */
object TerrainVoxelDamageEvents {

    @SubscribeEvent(priority = EventPriority.LOWEST)
    fun onLevelTick(event: TickEvent.LevelTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val level = event.level as? ServerLevel ?: return
        val mgr = LevelVoxelDamageManager.getOrNull(level) ?: return
        mgr.tickRecovery()
        mgr.flushClientUpdates()
    }

    @SubscribeEvent
    fun onChunkWatch(event: ChunkWatchEvent.Watch) {
        val level = event.level
        val mgr = LevelVoxelDamageManager.getOrNull(level) ?: LevelVoxelDamageManager.get(level)
        mgr.sendChunkToPlayer(event.chunk, event.player)
    }

    @SubscribeEvent
    fun onChunkDataLoad(event: ChunkDataEvent.Load) {
        val level = event.level as? ServerLevel ?: return
        LevelVoxelDamageManager.get(level).onChunkDataLoad(event.chunk.pos, event.data)
    }

    @SubscribeEvent
    fun onChunkDataSave(event: ChunkDataEvent.Save) {
        val level = event.level as? ServerLevel ?: return
        LevelVoxelDamageManager.getOrNull(level)?.onChunkDataSave(event.chunk.pos, event.data)
    }

    @SubscribeEvent
    fun onChunkLoad(event: ChunkEvent.Load) {
        val level = event.level as? ServerLevel ?: return
        val chunk = event.chunk as? LevelChunk ?: return
        LevelVoxelDamageManager.get(level).onChunkLoaded(chunk)
    }

    @SubscribeEvent
    fun onChunkUnload(event: ChunkEvent.Unload) {
        val level = event.level as? ServerLevel ?: return
        val chunk = event.chunk as? LevelChunk ?: return
        LevelVoxelDamageManager.getOrNull(level)?.onChunkUnloaded(chunk)
    }

    @SubscribeEvent
    fun onLevelUnload(event: LevelEvent.Unload) {
        val level = event.level as? ServerLevel ?: return
        LevelVoxelDamageManager.remove(level)
    }
}
