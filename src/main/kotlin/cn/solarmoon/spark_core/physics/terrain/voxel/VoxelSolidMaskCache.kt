package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import net.minecraft.core.BlockPos
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.CollisionContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局共享的 `BlockState -> 16³ 原始实心掩码` 与 `2×2×2 原始半格象限计数` 缓存。
 *
 * 线程安全，供主线程与物理线程共用；所有完整方块共享同一个 `VoxelBitMath.FULL_BLOCK_MASK` 单例。
 */
object VoxelSolidMaskCache {

    private val FULL_OCTANT_COUNTS = IntArray(8) { 512 }
    private val EMPTY_OCTANT_COUNTS = IntArray(8)

    class Entry(
        val mask: LongArray,
        val solidCount: Int,
        val isFullCube: Boolean,
        /**
         * 与 [BlockShapeManager.getHalfVoxelMask] 同位序（`(sy shl 2) or (sz shl 1) or sx`）的原始 8-bit 半格掩码。
         * `0` 表示空碰撞或非半格对齐的复杂方块（栅栏/玻璃板/地毯等），这类方块不参与 2×2×2 半格碰撞变形。
         */
        val origHalfMask: Int,
        /** 8 个 0.5m³ 象限各自原始实心微体素数（满块均为 512）。 */
        val origOctantCounts: IntArray
    )

    private val FULL_ENTRY = Entry(
        VoxelBitMath.FULL_BLOCK_MASK,
        VoxelBitMath.VOXEL_COUNT,
        true,
        BlockShapeManager.HALF_VOXEL_FULL,
        FULL_OCTANT_COUNTS
    )
    private val EMPTY_ENTRY = Entry(
        VoxelBitMath.EMPTY_MASK,
        0,
        false,
        BlockShapeManager.HALF_VOXEL_NONE,
        EMPTY_OCTANT_COUNTS
    )

    private val cache = ConcurrentHashMap<BlockState, Entry>()

    @JvmStatic
    fun get(state: BlockState): Entry {
        return cache.computeIfAbsent(state) { compute(it) }
    }

    @JvmStatic
    fun getMask(state: BlockState): LongArray = get(state).mask

    @JvmStatic
    fun getSolidCount(state: BlockState): Int = get(state).solidCount

    @JvmStatic
    fun isFullCube(state: BlockState): Boolean = get(state).isFullCube

    @JvmStatic
    fun clear() {
        cache.clear()
    }

    private fun compute(state: BlockState): Entry {
        if (state.isAir) return EMPTY_ENTRY
        if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return FULL_ENTRY
        }
        val shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty())
        if (shape.isEmpty) return EMPTY_ENTRY
        val aabbs = shape.toAabbs()
        val mask = VoxelBitMath.rasterizeAabbs(aabbs)
        if (mask === VoxelBitMath.EMPTY_MASK) return EMPTY_ENTRY
        if (mask === VoxelBitMath.FULL_BLOCK_MASK) return FULL_ENTRY

        val origHalfMask = computeHalfVoxelMask(aabbs)
        val octCounts = if (origHalfMask != BlockShapeManager.HALF_VOXEL_NONE) {
            VoxelHalfCollision.countOctants(mask)
        } else {
            EMPTY_OCTANT_COUNTS
        }
        return Entry(mask, VoxelBitMath.countBits(mask), false, origHalfMask, octCounts)
    }

    private fun computeHalfVoxelMask(aabbs: List<AABB>): Int {
        if (aabbs.isEmpty()) return BlockShapeManager.HALF_VOXEL_NONE
        var mask = 0
        for (aabb in aabbs) {
            val x0 = halfGridCoord(aabb.minX) ?: return BlockShapeManager.HALF_VOXEL_NONE
            val x1 = halfGridCoord(aabb.maxX) ?: return BlockShapeManager.HALF_VOXEL_NONE
            val y0 = halfGridCoord(aabb.minY) ?: return BlockShapeManager.HALF_VOXEL_NONE
            val y1 = halfGridCoord(aabb.maxY) ?: return BlockShapeManager.HALF_VOXEL_NONE
            val z0 = halfGridCoord(aabb.minZ) ?: return BlockShapeManager.HALF_VOXEL_NONE
            val z1 = halfGridCoord(aabb.maxZ) ?: return BlockShapeManager.HALF_VOXEL_NONE
            if (x1 <= x0 || y1 <= y0 || z1 <= z0) continue
            for (sy in y0 until y1) {
                for (sz in z0 until z1) {
                    for (sx in x0 until x1) {
                        mask = mask or (1 shl ((sy shl 2) or (sz shl 1) or sx))
                    }
                }
            }
        }
        return mask
    }

    private fun halfGridCoord(value: Double): Int? = when (value) {
        0.0 -> 0
        0.5 -> 1
        1.0 -> 2
        else -> null
    }
}
