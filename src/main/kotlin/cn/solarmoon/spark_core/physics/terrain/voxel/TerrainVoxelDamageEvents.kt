package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import net.neoforged.bus.api.EventPriority
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.event.level.ChunkEvent
import net.neoforged.neoforge.event.level.ChunkWatchEvent
import net.neoforged.neoforge.event.level.LevelEvent
import net.neoforged.neoforge.event.tick.LevelTickEvent

/**
 * 地形微体素破坏的公共生命周期事件监听（服务端区块加载/同步/恢复/刷包）。
 */
object TerrainVoxelDamageEvents {

    @SubscribeEvent(priority = EventPriority.LOWEST)
    fun onLevelTickPost(event: LevelTickEvent.Post) {
        val level = event.level as? ServerLevel ?: return
        val mgr = LevelVoxelDamageManager.getOrNull(level) ?: return
        mgr.tickRecovery()
        mgr.flushClientUpdates()
    }

    @SubscribeEvent
    fun onChunkWatchSent(event: ChunkWatchEvent.Sent) {
        val level = event.level
        val mgr = LevelVoxelDamageManager.getOrNull(level) ?: LevelVoxelDamageManager.get(level)
        mgr.sendChunkToPlayer(event.chunk, event.player)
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
