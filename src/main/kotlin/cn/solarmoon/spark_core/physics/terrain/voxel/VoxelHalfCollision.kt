package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape

/**
 * 16³ 微体素空洞 → `2×2×2` 半格（0.5m）碰撞降采样与 256 态预烘焙 [VoxelShape] 查表器。
 *
 * 设计要点：
 * - 位序与 [BlockShapeManager.getHalfVoxelMask] / `BlockMerger` 严格一致：bit = `(sy shl 2) or (sz shl 1) or sx`；
 * - 仅对原本半格对齐的方块（完整方块、半砖、全部形态楼梯）生效；栅栏/玻璃板/地毯等非半格方块返回 [UNCHANGED]（`-1`），
 *   避免将薄方块错误膨胀为半格体；
 * - 64-word 单趟位运算 + 8 个栈上局部变量统计，零堆分配（~50ns）；
 * - 256 种半格组合预烘焙为不可变 `VoxelShape[256]`，原版 `getCollisionShape` 命中时 O(1) 零分配返回。
 */
object VoxelHalfCollision {

    /** 哨兵值：不覆写碰撞（未受损、配置禁用、非半格方块，或 8 个象限均未跌破清空阈值）。 */
    const val UNCHANGED = -1

    /** 64-bit word 内 4 行 × 16 列中 `lx ∈ 0..7`（sx=0）的位掩码。 */
    private const val LOW_X_HALF_MASK = 0x00FF_00FF_00FF_00FFL

    /** 64-bit word 内 4 行 × 16 列中 `lx ∈ 8..15`（sx=1）的位掩码。 */
    private const val HIGH_X_HALF_MASK = -0x00FF_00FF_00FF_0100L // 0xFF00_FF00_FF00_FF00L

    /** 256 种 8-bit 半格掩码的预烘焙 [VoxelShape] 常量表（懒初始化，避免纯 JVM 单测提前触发 MC 静态类加载）。 */
    private val HALF_VOXEL_SHAPES: Array<VoxelShape> by lazy {
        Array(256) { mask -> buildVoxelShapeForMask(mask) }
    }

    @JvmStatic
    fun shapeForMask(mask: Int): VoxelShape {
        return HALF_VOXEL_SHAPES[mask and 0xFF]
    }

    /**
     * 统计原始 16³ 掩码在 8 个 0.5m³ 象限中的实心体素数（仅在 [VoxelSolidMaskCache] 首次缓存该方块状态时调用一次）。
     */
    @JvmStatic
    fun countOctants(solidMask: LongArray): IntArray {
        val counts = IntArray(8)
        val limit = minOf(solidMask.size, VoxelBitMath.WORD_COUNT)
        for (w in 0 until limit) {
            val word = solidMask[w]
            if (word == 0L) continue
            val baseOct = (((w ushr 1) and 1) shl 2) or ((w ushr 5) shl 1)
            counts[baseOct] += java.lang.Long.bitCount(word and LOW_X_HALF_MASK)
            counts[baseOct or 1] += java.lang.Long.bitCount(word and HIGH_X_HALF_MASK)
        }
        return counts
    }

    /**
     * 计算受损方块的 8-bit 有效碰撞半格掩码（零分配）。
     *
     * @return 若碰撞未变化（或方块不参与半格碰撞变形、或阈值 `<= 0`）返回 [UNCHANGED]（`-1`）；
     * 否则返回 `0..254`（至少削掉了 1 个原本实心的 0.5m 象限）。
     */
    @JvmStatic
    fun computeEffectiveHalfMask(
        solidEntry: VoxelSolidMaskCache.Entry,
        holes: LongArray?,
        thresholdRatio: Float
    ): Int {
        if (holes == null || thresholdRatio <= 0f) return UNCHANGED
        val origMask = solidEntry.origHalfMask
        if (origMask == BlockShapeManager.HALF_VOXEL_NONE) return UNCHANGED

        val solid = solidEntry.mask
        val limit = minOf(solid.size, holes.size, VoxelBitMath.WORD_COUNT)
        var c0 = 0
        var c1 = 0
        var c2 = 0
        var c3 = 0
        var c4 = 0
        var c5 = 0
        var c6 = 0
        var c7 = 0

        for (w in 0 until limit) {
            val rem = solid[w] and holes[w].inv()
            if (rem == 0L) continue
            val lo = java.lang.Long.bitCount(rem and LOW_X_HALF_MASK)
            val hi = java.lang.Long.bitCount(rem and HIGH_X_HALF_MASK)
            when ((((w ushr 1) and 1) shl 1) or (w ushr 5)) {
                0 -> { c0 += lo; c1 += hi }
                1 -> { c2 += lo; c3 += hi }
                2 -> { c4 += lo; c5 += hi }
                else -> { c6 += lo; c7 += hi }
            }
        }

        val origCounts = solidEntry.origOctantCounts
        var effective = 0
        if ((origMask and 0x01) != 0 && c0 > origCounts[0] * thresholdRatio) effective = effective or 0x01
        if ((origMask and 0x02) != 0 && c1 > origCounts[1] * thresholdRatio) effective = effective or 0x02
        if ((origMask and 0x04) != 0 && c2 > origCounts[2] * thresholdRatio) effective = effective or 0x04
        if ((origMask and 0x08) != 0 && c3 > origCounts[3] * thresholdRatio) effective = effective or 0x08
        if ((origMask and 0x10) != 0 && c4 > origCounts[4] * thresholdRatio) effective = effective or 0x10
        if ((origMask and 0x20) != 0 && c5 > origCounts[5] * thresholdRatio) effective = effective or 0x20
        if ((origMask and 0x40) != 0 && c6 > origCounts[6] * thresholdRatio) effective = effective or 0x40
        if ((origMask and 0x80) != 0 && c7 > origCounts[7] * thresholdRatio) effective = effective or 0x80

        return if (effective == origMask) UNCHANGED else effective
    }

    /**
     * 供 `BlockStateBaseVoxelCollisionMixin` 在 `getCollisionShape` 入口调用（热路径零分配）。
     *
     * 非 `Level`（如 `EmptyBlockGetter` / `BlockShapeManager` / `SectionSnapshot`）直接返回 `null`；
     * 维度无损时 O(1) 早退；仅对 `effectiveHalfMask >= 0` 的受损块返回预烘焙 `VoxelShape`。
     */
    @JvmStatic
    fun resolveCollisionShape(getter: BlockGetter, pos: BlockPos): VoxelShape? {
        val level = getter as? Level ?: return null
        if (!VoxelBlockClipper.hasAnyDamage(level)) return null
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null
        val mask = getEffectiveHalfMask(level, pos)
        if (mask < 0) return null
        return HALF_VOXEL_SHAPES[mask and 0xFF]
    }

    /**
     * 判断指定方块是否因 2×2×2 半格降采样而不再是完整实心方块（至少被削去 1 个 0.5m 象限）。
     * 供 `isSuffocating` / `isViewBlocking` 与原版半砖/楼梯语义对齐：半格受损块不造成窒息，
     * 也不在第一人称触发全屏 `0.1f` 暗色贴图遮挡（`ScreenEffectRenderer.getOverlayBlock`）。
     */
    @JvmStatic
    fun isHalfCollisionReduced(getter: BlockGetter, pos: BlockPos): Boolean {
        return getReducedHalfMaskThreadSafe(getter, pos) >= 0
    }

    /**
     * 任意线程安全（供服务端光照线程与客户端主线程共用）：
     * 若目标方块存在至少 1 个贯通顶底的 0.5m×0.5m 竖直空列（`(low | high) != 0x0F`），返回 `true` 允许天光直射穿透。
     */
    @JvmStatic
    fun allowsSkylightPropagation(getter: BlockGetter, pos: BlockPos): Boolean {
        val mask = getReducedHalfMaskThreadSafe(getter, pos)
        if (mask < 0) return false
        val blockedCols = (mask and 0x0F) or ((mask ushr 4) and 0x0F)
        return blockedCols != 0x0F
    }

    private fun getReducedHalfMaskThreadSafe(getter: BlockGetter, pos: BlockPos): Int {
        val level = getter as? Level ?: return UNCHANGED
        if (!VoxelBlockClipper.hasAnyDamage(level)) return UNCHANGED
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return UNCHANGED
        if (level is ServerLevel) {
            val mgr = LevelVoxelDamageManager.getOrNull(level) ?: return UNCHANGED
            return mgr.getReducedHalfMaskThreadSafe(pos.asLong())
        }
        val bridge = LevelVoxelDamageManager.clientQueryBridge ?: return UNCHANGED
        return bridge.getEffectiveHalfMask(level, pos.x, pos.y, pos.z)
    }

    /** 双端统一读取已缓存的受损方块有效碰撞半格掩码（未受损或未变形返回 [UNCHANGED]）。 */
    @JvmStatic
    fun getEffectiveHalfMask(level: Level, pos: BlockPos): Int {
        if (level is ServerLevel) {
            if (!level.server.isSameThread) return UNCHANGED
            val mgr = LevelVoxelDamageManager.getOrNull(level) ?: return UNCHANGED
            return mgr.getEffectiveHalfMask(pos)
        }
        val bridge = LevelVoxelDamageManager.clientQueryBridge ?: return UNCHANGED
        return bridge.getEffectiveHalfMask(level, pos.x, pos.y, pos.z)
    }

    private fun buildVoxelShapeForMask(mask: Int): VoxelShape {
        if (mask == 0) return Shapes.empty()
        if (mask == 0xFF) return Shapes.block()
        var shape = Shapes.empty()
        for (oct in 0 until 8) {
            if ((mask and (1 shl oct)) == 0) continue
            val sx = oct and 1
            val sz = (oct ushr 1) and 1
            val sy = (oct ushr 2) and 1
            val box = Shapes.box(
                sx * 0.5, sy * 0.5, sz * 0.5,
                (sx + 1) * 0.5, (sy + 1) * 0.5, (sz + 1) * 0.5
            )
            shape = Shapes.or(shape, box)
        }
        return shape.optimize()
    }
}
