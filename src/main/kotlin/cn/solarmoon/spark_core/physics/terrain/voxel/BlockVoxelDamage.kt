package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState

/**
 * 单个受损方块的微体素空洞状态（主线程权威实例）。
 */
class BlockVoxelDamage(
    val carvedMask: LongArray = LongArray(VoxelBitMath.WORD_COUNT),
    var carvedSolidCount: Int = 0,
    var version: Int = 1,
    var recoverAtGameTime: Long = 0L,
    /** 缓存的 2×2×2 半格碰撞掩码（`0..254` 表示碰撞已变形；[VoxelHalfCollision.UNCHANGED] 表示保持原碰撞）。 */
    var effectiveHalfMask: Int = VoxelHalfCollision.UNCHANGED
) {
    /**
     * 将新增挖掘掩码合并到本方块。
     *
     * @param deltaMask 本次拟挖掉的位图（可包含非实心位，内部自动与 `originalSolid` 交集）
     * @param originalSolid 该方块原始实心位图
     * @return 实际新挖掉的实心微体素数量
     */
    fun mergeCarvedMask(deltaMask: LongArray, originalSolid: LongArray): Int {
        var newlyCarved = 0
        val limit = minOf(carvedMask.size, deltaMask.size, originalSolid.size)
        for (w in 0 until limit) {
            val effective = deltaMask[w] and originalSolid[w]
            val added = effective and carvedMask[w].inv()
            if (added != 0L) {
                carvedMask[w] = carvedMask[w] or added
                newlyCarved += java.lang.Long.bitCount(added)
            }
        }
        if (newlyCarved > 0) {
            carvedSolidCount += newlyCarved
            version++
        }
        return newlyCarved
    }

    /** 按原始实心掩码重新校准 `carvedSolidCount`（用于反序列化加载后）。 */
    fun recomputeCarvedSolidCount(originalSolid: LongArray): Int {
        var count = 0
        val limit = minOf(carvedMask.size, originalSolid.size)
        for (w in 0 until limit) {
            count += java.lang.Long.bitCount(carvedMask[w] and originalSolid[w])
        }
        carvedSolidCount = count
        return count
    }

    /** 更新并返回 [effectiveHalfMask] 是否相对之前发生了实际变化。 */
    fun updateEffectiveHalfMask(solidEntry: VoxelSolidMaskCache.Entry, thresholdRatio: Float): Boolean {
        val next = VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, carvedMask, thresholdRatio)
        if (next == effectiveHalfMask) return false
        effectiveHalfMask = next
        return true
    }

    fun isEmpty(): Boolean = VoxelBitMath.isAllZero(carvedMask)

    fun copyMask(): LongArray = carvedMask.clone()
}

/**
 * 确定性雕刻原语元数据（在物理线程与主线程间共享同一不可变实例，用于向客户端轻量同步）。
 */
sealed interface VoxelCarveOpMeta {
    data class Sphere(
        val originX: Double,
        val originY: Double,
        val originZ: Double,
        val quantizedRadius: Short,
        val roughness: Float,
        val seed: Int
    ) : VoxelCarveOpMeta

    data class Cone(
        val startX: Double,
        val startY: Double,
        val startZ: Double,
        val endX: Double,
        val endY: Double,
        val endZ: Double,
        val startRadius: Float,
        val endRadius: Float,
        val roughness: Float,
        val seed: Int
    ) : VoxelCarveOpMeta
}

/**
 * 物理线程提交给主线程的单方块待合入挖掘记录。
 * 携带 `expectedState` 用于主线程排空时校验方块是否已被替换，防止换块串孔；
 * 携带 `opMeta` 用于向客户端下发确定性雕刻原语，避免传输整块 512 字节位图。
 */
data class PendingBlockCarve(
    val blockPos: BlockPos,
    val expectedState: BlockState,
    val deltaMask: LongArray,
    val opMeta: VoxelCarveOpMeta? = null
)
