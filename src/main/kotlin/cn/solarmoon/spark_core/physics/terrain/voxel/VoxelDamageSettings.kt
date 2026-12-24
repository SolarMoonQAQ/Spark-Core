package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.SparkCoreConfig
import cn.solarmoon.spark_core.SparkCoreServerConfig

/**
 * 地形微体素破坏的全局策略读取器。
 *
 * - 世界规则项读取自 `SparkCoreServerConfig`（`ModConfig.Type.SERVER`，随存档保存并自动同步至客户端）；
 * - 客户端渲染重烘焙间隔读取自 `SparkCoreConfig`（`ModConfig.Type.COMMON`，玩家本地独立配置）；
 * - 在纯 JVM 单元测试或尚未加载世界配置时自动回退默认值，并支持测试期显式覆写。
 */
object VoxelDamageSettings {

    data class Snapshot(
        val enabled: Boolean = true,
        val collapseRemainingRatio: Float = 0.12f,
        val dropItemsOnCollapse: Boolean = false,
        val recoveryDelayTicks: Int = 0,
        val maxDamagedBlocksPerChunk: Int = 512,
        val clientRebuildIntervalTicks: Int = 2,
        val halfVoxelCollisionThreshold: Float = 0.20f
    )

    private val DEFAULTS = Snapshot()

    @Volatile
    private var testOverride: Snapshot? = null

    fun setTestOverride(override: Snapshot?) {
        testOverride = override
    }

    fun current(): Snapshot {
        testOverride?.let { return it }
        val serverLoaded = SparkCoreServerConfig.SPEC.isLoaded
        val commonLoaded = SparkCoreConfig.SPEC.isLoaded
        if (!serverLoaded && !commonLoaded) return DEFAULTS
        return Snapshot(
            enabled = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_DAMAGE_ENABLED.get() else DEFAULTS.enabled,
            collapseRemainingRatio = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_COLLAPSE_RATIO.get().toFloat() else DEFAULTS.collapseRemainingRatio,
            dropItemsOnCollapse = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_DROP_ON_COLLAPSE.get() else DEFAULTS.dropItemsOnCollapse,
            recoveryDelayTicks = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_RECOVERY_TICKS.get() else DEFAULTS.recoveryDelayTicks,
            maxDamagedBlocksPerChunk = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_MAX_BLOCKS_PER_CHUNK.get() else DEFAULTS.maxDamagedBlocksPerChunk,
            clientRebuildIntervalTicks = if (commonLoaded) SparkCoreConfig.TERRAIN_VOXEL_CLIENT_REBUILD_INTERVAL.get() else DEFAULTS.clientRebuildIntervalTicks,
            halfVoxelCollisionThreshold = if (serverLoaded) SparkCoreServerConfig.TERRAIN_VOXEL_HALF_COLLISION_THRESHOLD.get().toFloat() else DEFAULTS.halfVoxelCollisionThreshold
        )
    }

    fun isEnabled(): Boolean = current().enabled
    fun collapseRemainingRatio(): Float = current().collapseRemainingRatio
    fun dropItemsOnCollapse(): Boolean = current().dropItemsOnCollapse
    fun recoveryDelayTicks(): Int = current().recoveryDelayTicks
    fun maxDamagedBlocksPerChunk(): Int = current().maxDamagedBlocksPerChunk
    fun clientRebuildIntervalTicks(): Int = current().clientRebuildIntervalTicks
    fun halfVoxelCollisionThreshold(): Float = current().halfVoxelCollisionThreshold
}
