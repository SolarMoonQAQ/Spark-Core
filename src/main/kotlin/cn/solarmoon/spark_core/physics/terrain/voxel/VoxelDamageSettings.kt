package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.SparkCoreConfig

/**
 * 地形微体素破坏的全局策略读取器。
 * 在纯 JVM 单元测试（未加载 NeoForge 配置）下自动回退默认值，并支持测试期显式覆写。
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

    @Volatile
    private var testOverride: Snapshot? = null

    fun setTestOverride(override: Snapshot?) {
        testOverride = override
    }

    fun current(): Snapshot {
        testOverride?.let { return it }
        if (!SparkCoreConfig.SPEC.isLoaded) return Snapshot()
        return Snapshot(
            enabled = SparkCoreConfig.TERRAIN_VOXEL_DAMAGE_ENABLED.get(),
            collapseRemainingRatio = SparkCoreConfig.TERRAIN_VOXEL_COLLAPSE_RATIO.get().toFloat(),
            dropItemsOnCollapse = SparkCoreConfig.TERRAIN_VOXEL_DROP_ON_COLLAPSE.get(),
            recoveryDelayTicks = SparkCoreConfig.TERRAIN_VOXEL_RECOVERY_TICKS.get(),
            maxDamagedBlocksPerChunk = SparkCoreConfig.TERRAIN_VOXEL_MAX_BLOCKS_PER_CHUNK.get(),
            clientRebuildIntervalTicks = SparkCoreConfig.TERRAIN_VOXEL_CLIENT_REBUILD_INTERVAL.get(),
            halfVoxelCollisionThreshold = SparkCoreConfig.TERRAIN_VOXEL_HALF_COLLISION_THRESHOLD.get().toFloat()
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
