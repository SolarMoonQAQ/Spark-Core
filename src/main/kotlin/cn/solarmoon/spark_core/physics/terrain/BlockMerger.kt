package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.math.Vector3f
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import net.minecraft.world.level.block.state.BlockState

/**
 * 16×16×16 section 的三通道碰撞盒合并器：
 *
 * 1. **通道 1（完整方块，`mask == 0xFF`）**：每 Y 层在 `16×16` 网格上做单趟扫描线 2D 合并，
 *    再将相邻层水平范围完全一致的矩形沿 Y 竖向堆叠（不打穿任何一层的水平大平板）。
 * 2. **通道 2（半格对齐方块：半砖、全部形态楼梯等，`mask != 0 && mask != 0xFF`）**：
 *    将 8-bit 半格掩码投影到当前层的下半层（`Y∈[0,0.5]`）与上半层（`Y∈[0.5,1.0]`）两张 `32×32` 位图，
 *    各做 2D 合并，并跨相邻半层（`hy = 0..31`）对同水平矩形做竖向堆叠。
 *    正放楼梯的底板与下半砖自动合板、上台阶与相邻楼梯及拐角楼梯自动合条，踏面内零内部拼缝。
 * 3. **通道 3（非半格对齐的复杂方块，`mask == 0`）**：原样输出交由 [PhysicsChunkSection] 按真实子盒写入。
 */
class BlockMerger private constructor(
    private val shapeManagerProvider: () -> BlockShapeManager
) {
    constructor(physicsLevel: PhysicsLevel) : this({ physicsLevel.blockShapeManager })
    constructor(shapeManager: BlockShapeManager) : this({ shapeManager })

    companion object {
        private const val TYPE_NONE = 0
        private const val TYPE_FULL = 1
        private const val TYPE_UPPER_HALF = 2
        private const val TYPE_LOWER_HALF = 3

        private const val FULL_GRID_SIZE = 16
        private const val HALF_GRID_SIZE = 32

        private fun centerOffsetFor(shapeType: Int): Float = when (shapeType) {
            TYPE_UPPER_HALF -> 0.25f
            TYPE_LOWER_HALF -> -0.25f
            else -> 0f
        }
    }

    /**
     * 合并后的轴对齐长方体（半开区间 `[minH, maxH)`，单位为 **0.5 格**，范围 `0..32`）。
     */
    data class MergedBox(
        val minHx: Int, val minHy: Int, val minHz: Int,
        val maxHx: Int, val maxHy: Int, val maxHz: Int
    ) {
        val halfExtentX: Float get() = (maxHx - minHx) * 0.25f
        val halfExtentY: Float get() = (maxHy - minHy) * 0.25f
        val halfExtentZ: Float get() = (maxHz - minHz) * 0.25f

        /** 相对 section 中心 `(8, 8, 8)` 的 X 偏移。 */
        val centerX: Float get() = (minHx + maxHx) * 0.25f - 8f

        /** 相对 section 中心 `(8, 8, 8)` 的 Y 偏移。 */
        val centerY: Float get() = (minHy + maxHy) * 0.25f - 8f

        /** 相对 section 中心 `(8, 8, 8)` 的 Z 偏移。 */
        val centerZ: Float get() = (minHz + maxHz) * 0.25f - 8f

        fun toCollisionShape(shapeManager: BlockShapeManager): BoxCollisionShape =
            shapeManager.getOrCreateBoxShape(halfExtentX, halfExtentY, halfExtentZ)
    }

    /** 通道 3：非半格对齐的复杂方块条目（相对 section 的格坐标 `0..15`）。 */
    data class ComplexBlockEntry(
        val x: Int,
        val y: Int,
        val z: Int,
        val state: BlockState
    )

    /** 整个 section 的三通道合并结果。 */
    data class SectionMergeResult(
        val mergedBoxes: List<MergedBox>,
        val complexBlocks: List<ComplexBlockEntry>
    )

    /**
     * 保留的逐层矩形表示，兼容旧的 [mergeLayer] 调用方。
     */
    data class MergedRect(
        val minX: Int, val minZ: Int,
        val maxX: Int, val maxZ: Int,
        val shapeType: Int,
        val centerOffsetY: Float = 0f
    ) {
        val width: Int get() = maxX - minX + 1
        val depth: Int get() = maxZ - minZ + 1

        fun toCollisionShape(): BoxCollisionShape {
            val height = when (shapeType) {
                TYPE_FULL -> 0.5f
                TYPE_UPPER_HALF, TYPE_LOWER_HALF -> 0.25f
                else -> 0.5f
            }
            return BoxCollisionShape(width / 2.0f, height, depth / 2.0f)
        }

        fun getCenter(levelY: Int): Vector3f {
            return Vector3f(
                minX + width / 2.0f - 8f,
                levelY + 0.5f + centerOffsetY - 8f,
                minZ + depth / 2.0f - 8f
            )
        }
    }

    /**
     * 从 [SectionSnapshot] 执行整节三通道合并。
     *
     * @param halfMaskOverrides 可选的微体素降采样半格掩码覆写表（key = `localIndex`，value = `0..255`；
     *                          `0` 表示该受损方块 8 个 0.5m 象限均已被掏空，直接跳过碰撞生成）。
     */
    @JvmOverloads
    fun mergeSection(
        snapshot: SectionSnapshot,
        halfMaskOverrides: Int2IntOpenHashMap? = null
    ): SectionMergeResult {
        val blocks = snapshot.blockSnapshots
        return mergeSection(halfMaskOverrides) { x, y, z ->
            blocks[x + (y shl 4) + (z shl 8)]?.state
        }
    }

    /**
     * 对 `16×16×16` 区块 section 执行三通道合并（完整方块 + 半格对齐方块 + 复杂方块分流）。
     */
    fun mergeSection(
        halfMaskOverrides: Int2IntOpenHashMap? = null,
        stateAt: (x: Int, y: Int, z: Int) -> BlockState?
    ): SectionMergeResult {
        val shapeManager = shapeManagerProvider()
        val mergedBoxes = ArrayList<MergedBox>()
        val complexBlocks = ArrayList<ComplexBlockEntry>()

        // 复用三张平铺位图：mergeGrid2D 会原地清零，因此 16 层间零重复分配
        val fullGrid = BooleanArray(FULL_GRID_SIZE * FULL_GRID_SIZE)
        val lowerHalfGrid = BooleanArray(HALF_GRID_SIZE * HALF_GRID_SIZE)
        val upperHalfGrid = BooleanArray(HALF_GRID_SIZE * HALF_GRID_SIZE)

        val fullStacker = VerticalStacker(mergedBoxes)
        val halfStacker = VerticalStacker(mergedBoxes)

        for (y in 0 until 16) {
            var hasFull = false
            var hasLower = false
            var hasUpper = false

            for (z in 0 until 16) {
                val fullRowBase = z shl 4
                val hz0 = z shl 1
                val halfRow0 = hz0 shl 5
                val halfRow1 = (hz0 + 1) shl 5

                for (x in 0 until 16) {
                    val state = stateAt(x, y, z) ?: continue
                    val localIdx = x + (y shl 4) + (z shl 8)
                    val mask = if (halfMaskOverrides != null && halfMaskOverrides.containsKey(localIdx)) {
                        val overridden = halfMaskOverrides.get(localIdx)
                        if (overridden == 0) continue
                        overridden
                    } else {
                        shapeManager.getHalfVoxelMask(state)
                    }
                    when (mask) {
                        BlockShapeManager.HALF_VOXEL_FULL -> {
                            fullGrid[fullRowBase or x] = true
                            hasFull = true
                        }
                        BlockShapeManager.HALF_VOXEL_NONE -> {
                            complexBlocks.add(ComplexBlockEntry(x, y, z, state))
                        }
                        else -> {
                            val hx0 = x shl 1
                            val hx1 = hx0 + 1
                            val low = mask and 0x0F
                            if (low != 0) {
                                if ((low and 0x1) != 0) lowerHalfGrid[halfRow0 or hx0] = true
                                if ((low and 0x2) != 0) lowerHalfGrid[halfRow0 or hx1] = true
                                if ((low and 0x4) != 0) lowerHalfGrid[halfRow1 or hx0] = true
                                if ((low and 0x8) != 0) lowerHalfGrid[halfRow1 or hx1] = true
                                hasLower = true
                            }
                            val high = (mask ushr 4) and 0x0F
                            if (high != 0) {
                                if ((high and 0x1) != 0) upperHalfGrid[halfRow0 or hx0] = true
                                if ((high and 0x2) != 0) upperHalfGrid[halfRow0 or hx1] = true
                                if ((high and 0x4) != 0) upperHalfGrid[halfRow1 or hx0] = true
                                if ((high and 0x8) != 0) upperHalfGrid[halfRow1 or hx1] = true
                                hasUpper = true
                            }
                        }
                    }
                }
            }

            // 通道 1：完整方块 16×16 2D 合并 + 跨 Y 同矩形竖向堆叠
            val hyBottom = y shl 1
            val hyMid = hyBottom + 1
            val hyTop = hyBottom + 2
            if (hasFull) {
                mergeGrid2D(fullGrid, FULL_GRID_SIZE) { x0, z0, x1, z1 ->
                    fullStacker.accept(x0 shl 1, z0 shl 1, x1 shl 1, z1 shl 1, hyBottom, hyTop)
                }
            }
            fullStacker.endLayer()

            // 通道 2：半格对齐方块（半砖/楼梯）下半层 + 上半层 32×32 2D 合并 + 相邻半层同矩形竖向堆叠
            if (hasLower) {
                mergeGrid2D(lowerHalfGrid, HALF_GRID_SIZE) { hx0, hz0, hx1, hz1 ->
                    halfStacker.accept(hx0, hz0, hx1, hz1, hyBottom, hyMid)
                }
            }
            halfStacker.endLayer()

            if (hasUpper) {
                mergeGrid2D(upperHalfGrid, HALF_GRID_SIZE) { hx0, hz0, hx1, hz1 ->
                    halfStacker.accept(hx0, hz0, hx1, hz1, hyMid, hyTop)
                }
            }
            halfStacker.endLayer()
        }

        fullStacker.finish()
        halfStacker.finish()

        return SectionMergeResult(mergedBoxes, complexBlocks)
    }

    /**
     * 兼容接口：按单 Y 层合并完整方块与上下半砖。
     */
    fun mergeLayer(
        levelY: Int,
        blockStates: Array<Array<BlockState?>>
    ): List<MergedRect> {
        val shapeManager = shapeManagerProvider()
        val fullGrid = BooleanArray(FULL_GRID_SIZE * FULL_GRID_SIZE)
        val upperGrid = BooleanArray(FULL_GRID_SIZE * FULL_GRID_SIZE)
        val lowerGrid = BooleanArray(FULL_GRID_SIZE * FULL_GRID_SIZE)
        var hasFull = false
        var hasUpper = false
        var hasLower = false

        for (z in 0 until FULL_GRID_SIZE) {
            val rowBase = z shl 4
            for (x in 0 until FULL_GRID_SIZE) {
                val state = blockStates[x][z] ?: continue
                when (shapeManager.getMergeableShapeType(state)) {
                    TYPE_FULL -> {
                        fullGrid[rowBase or x] = true
                        hasFull = true
                    }
                    TYPE_UPPER_HALF -> {
                        upperGrid[rowBase or x] = true
                        hasUpper = true
                    }
                    TYPE_LOWER_HALF -> {
                        lowerGrid[rowBase or x] = true
                        hasLower = true
                    }
                    else -> Unit
                }
            }
        }

        val rects = ArrayList<MergedRect>()
        if (hasFull) {
            mergeGrid2D(fullGrid, FULL_GRID_SIZE) { x0, z0, x1, z1 ->
                rects.add(MergedRect(x0, z0, x1 - 1, z1 - 1, TYPE_FULL, centerOffsetFor(TYPE_FULL)))
            }
        }
        if (hasUpper) {
            mergeGrid2D(upperGrid, FULL_GRID_SIZE) { x0, z0, x1, z1 ->
                rects.add(MergedRect(x0, z0, x1 - 1, z1 - 1, TYPE_UPPER_HALF, centerOffsetFor(TYPE_UPPER_HALF)))
            }
        }
        if (hasLower) {
            mergeGrid2D(lowerGrid, FULL_GRID_SIZE) { x0, z0, x1, z1 ->
                rects.add(MergedRect(x0, z0, x1 - 1, z1 - 1, TYPE_LOWER_HALF, centerOffsetFor(TYPE_LOWER_HALF)))
            }
        }
        return rects
    }

    /**
     * 在 `size × size` 布尔位图（按 `z * size + x` 索引）上做单趟扫描线贪心矩形合并。
     * 严格 O(size²)，对相同位图确定性产出相同矩形拆分，并原地清零已合并区域供下层复用。
     */
    private inline fun mergeGrid2D(
        grid: BooleanArray,
        size: Int,
        onRect: (minX: Int, minZ: Int, maxX: Int, maxZ: Int) -> Unit
    ) {
        for (z in 0 until size) {
            val rowBase = z * size
            var x = 0
            while (x < size) {
                if (!grid[rowBase + x]) {
                    x++
                    continue
                }
                var endX = x + 1
                while (endX < size && grid[rowBase + endX]) {
                    endX++
                }
                var endZ = z + 1
                outer@ while (endZ < size) {
                    val nextRowBase = endZ * size
                    for (cx in x until endX) {
                        if (!grid[nextRowBase + cx]) break@outer
                    }
                    endZ++
                }
                for (cz in z until endZ) {
                    val clearBase = cz * size
                    for (cx in x until endX) {
                        grid[clearBase + cx] = false
                    }
                }
                onRect(x, z, endX, endZ)
                x = endX
            }
        }
    }

    /**
     * 将相邻层中水平范围 `(minHx, minHz, maxHx, maxHz)` 完全相同的矩形沿 Y 竖向堆叠。
     * 只合并精确对齐的上下层矩形，绝不打穿任意一层的水平大平板。
     */
    private class VerticalStacker(private val output: MutableList<MergedBox>) {
        private var active = HashMap<Long, MutableBox>()
        private var nextActive = HashMap<Long, MutableBox>()

        private class MutableBox(
            val minHx: Int, val minHy: Int, val minHz: Int,
            val maxHx: Int, var maxHy: Int, val maxHz: Int
        )

        fun accept(minHx: Int, minHz: Int, maxHx: Int, maxHz: Int, minHy: Int, maxHy: Int) {
            val key = packRectKey(minHx, minHz, maxHx, maxHz)
            val existing = active.remove(key)
            if (existing != null && existing.maxHy == minHy) {
                existing.maxHy = maxHy
                nextActive[key] = existing
            } else {
                if (existing != null) {
                    emit(existing)
                }
                nextActive[key] = MutableBox(minHx, minHy, minHz, maxHx, maxHy, maxHz)
            }
        }

        fun endLayer() {
            if (active.isNotEmpty()) {
                for (box in active.values) {
                    emit(box)
                }
                active.clear()
            }
            val tmp = active
            active = nextActive
            nextActive = tmp
        }

        fun finish() {
            if (active.isNotEmpty()) {
                for (box in active.values) {
                    emit(box)
                }
                active.clear()
            }
            if (nextActive.isNotEmpty()) {
                for (box in nextActive.values) {
                    emit(box)
                }
                nextActive.clear()
            }
        }

        private fun emit(box: MutableBox) {
            output.add(MergedBox(box.minHx, box.minHy, box.minHz, box.maxHx, box.maxHy, box.maxHz))
        }

        companion object {
            private fun packRectKey(minHx: Int, minHz: Int, maxHx: Int, maxHz: Int): Long {
                return (minHx.toLong() and 0x3FL) or
                    ((minHz.toLong() and 0x3FL) shl 6) or
                    ((maxHx.toLong() and 0x3FL) shl 12) or
                    ((maxHz.toLong() and 0x3FL) shl 18)
            }
        }
    }
}
