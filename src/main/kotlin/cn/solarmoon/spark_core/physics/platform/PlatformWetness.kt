package cn.solarmoon.spark_core.physics.platform

import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level

/** 在物理线程记录实际接触点，主线程仅在两轮求解之间采样。 */
internal class PlatformWetness {
    private val rainProbes = HashSet<BlockPos>()
    private val waterProbes = HashSet<BlockPos>()
    private val dry = HashSet<BlockPos>()
    private val exposed = HashSet<BlockPos>()
    private var rain = 0f

    /**
     * 主线程在物理空闲窗口检测上一轮接触点的降雨与水体遮挡，只查询已加载区块。
     * @param level 当前维度
     */
    fun sample(level: Level) {
        dry.clear()
        val source = MovingPlatforms.source
        if (source != null) for (pos in waterProbes) {
            if (level.hasChunkAt(pos) && MovingPlatforms.guarded { source.sealed(level, pos) } == true) dry.add(pos)
        }
        waterProbes.clear()
        rain = if (level.isRaining) level.getRainLevel(1f) else 0f
        exposed.clear()
        if (rain > 0f) {
            for (pos in rainProbes) {
                if (level.hasChunkAt(pos) && level.isRainingAt(pos)) exposed.add(pos)
            }
        }
        rainProbes.clear()
    }

    /**
     * 物理线程请求检测接触点上方是否露天，连续接触按世界格合并。
     * @param pos 接触面上方的世界方块坐标
     * @param submerged 世界流体快照是否淹没检测点
     * @return 湿度 0..1，已确认的密封舱内为 0，水下首次接触按外界水体处理
     */
    fun humidity(pos: BlockPos, submerged: Boolean): Float {
        if (submerged) {
            waterProbes.add(pos)
            return if (pos in dry) 0f else 1f
        }
        if (rain <= 0f) return 0f
        rainProbes.add(pos)
        return if (pos in exposed) rain else 0f
    }
}
