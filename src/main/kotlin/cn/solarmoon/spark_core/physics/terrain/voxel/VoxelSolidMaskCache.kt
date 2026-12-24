package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.core.BlockPos
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.shapes.CollisionContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局共享的 `BlockState -> 16³ 原始实心掩码` 缓存。
 *
 * 线程安全，供主线程与物理线程共用；所有完整方块共享同一个 `VoxelBitMath.FULL_BLOCK_MASK` 单例。
 */
object VoxelSolidMaskCache {

    class Entry(
        val mask: LongArray,
        val solidCount: Int,
        val isFullCube: Boolean
    )

    private val FULL_ENTRY = Entry(VoxelBitMath.FULL_BLOCK_MASK, VoxelBitMath.VOXEL_COUNT, true)
    private val EMPTY_ENTRY = Entry(VoxelBitMath.EMPTY_MASK, 0, false)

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
        val mask = VoxelBitMath.rasterizeAabbs(shape.toAabbs())
        if (mask === VoxelBitMath.EMPTY_MASK) return EMPTY_ENTRY
        if (mask === VoxelBitMath.FULL_BLOCK_MASK) return FULL_ENTRY
        return Entry(mask, VoxelBitMath.countBits(mask), false)
    }
}
