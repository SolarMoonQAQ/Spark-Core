package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSolidMaskCache
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.collision.shapes.CollisionShape
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import net.minecraft.core.BlockPos
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.CollisionContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 生成或获取某一 [BlockState] 对应的方块碰撞体积。
 * 各物理世界独立持有，避免竞态问题。
 */
class BlockShapeManager @JvmOverloads constructor(val physicsLevel: PhysicsLevel? = null) {

    /**
     * 单个方块内某个轴对齐子盒的 Bullet 形状与相对方块中心 `(0.5, 0.5, 0.5)` 的偏移。
     */
    data class BoxPiece(
        val shape: BoxCollisionShape,
        val offsetX: Float,
        val offsetY: Float,
        val offsetZ: Float
    ) {
        fun isCentered(): Boolean = offsetX == 0f && offsetY == 0f && offsetZ == 0f
    }

    private data class BoxKey(val hxBits: Int, val hyBits: Int, val hzBits: Int)

    companion object {
        private const val MIN_BOX_HALF_EXTENT = 1.0e-6f
        private const val MIN_BOX_MARGIN = 1.0e-4f

        /** 非半格对齐（或空碰撞），无法进入半格体素合并通道。 */
        const val HALF_VOXEL_NONE = 0

        /** 完整方块：8 个 `0.5³` 半格体素全部占满。 */
        const val HALF_VOXEL_FULL = 0xFF
    }

    val SHAPE_CACHE: MutableMap<BlockState, CollisionShape> = ConcurrentHashMap()
    val FULL_BLOCK = BoxCollisionShape(0.5f)
    val UP_HALF_BLOCK = BoxCollisionShape(0.5f, 0.25f, 0.5f)
    val DOWN_HALF_BLOCK = BoxCollisionShape(0.5f, 0.25f, 0.5f)

    /**
     * 方块包围盒缓存（BlockState → AABB 列表），供投射物精确命中判定与多子盒地形构建共享。
     */
    val AABB_CACHE: MutableMap<BlockState, List<AABB>> = ConcurrentHashMap()

    /**
     * 方块子盒描述符缓存（BlockState → Bullet 子盒与局部偏移），供 [PhysicsChunkSection] 直接写入
     * 地形 [CompoundCollisionShape]，避免为每个复杂方块分配不会进入物理世界的模板复合形状。
     */
    val BOX_PIECES_CACHE: MutableMap<BlockState, List<BoxPiece>> = ConcurrentHashMap()

    /** 可合并类型缓存（0=不可合并，1=完整方块，2=上半砖，3=下半砖）。 */
    private val mergeableTypeCache: MutableMap<BlockState, Int> = ConcurrentHashMap()

    /**
     * `2×2×2` 半格体素掩码缓存：bit 索引 `(sy shl 2) or (sz shl 1) or sx`。
     * - `0xFF`（[HALF_VOXEL_FULL]）：完整方块（通道 1）；
     * - 其他非零值：全部子盒精确落在 `{0, 0.5, 1}` 网格上的方块（半砖、全部形态楼梯等，通道 2）；
     * - `0`（[HALF_VOXEL_NONE]）：非半格对齐的复杂方块或空碰撞（通道 3）。
     */
    private val halfVoxelMaskCache: MutableMap<BlockState, Int> = ConcurrentHashMap()

    /** 按半轴尺寸复用的不可变 [BoxCollisionShape] 池，减少重复 native `btBoxShape` 分配。 */
    private val boxShapePool: MutableMap<BoxKey, BoxCollisionShape> = ConcurrentHashMap()

    private val fullBlockPieces: List<BoxPiece> = listOf(BoxPiece(FULL_BLOCK, 0f, 0f, 0f))

    /**
     * 直接通过 [BlockState] 获取缓存的 [CollisionShape]。
     * 单盒居中方块返回 [BoxCollisionShape]；偏心单盒或多子盒方块（楼梯、栅栏、石墙、炼药锅等）返回 [CompoundCollisionShape]。
     */
    fun getCollisionShape(state: BlockState): CollisionShape {
        return SHAPE_CACHE.computeIfAbsent(state) {
            buildCollisionShape(it)
        }
    }

    /**
     * 获取方块真实碰撞形状拆分后的全部 Bullet 子盒及相对方块中心的偏移。
     * 空碰撞形状返回空列表；楼梯、栅栏等复杂方块返回其全部有效子盒。
     */
    fun getBoxPieces(state: BlockState): List<BoxPiece> {
        return BOX_PIECES_CACHE.computeIfAbsent(state) {
            buildBoxPieces(it)
        }
    }

    /**
     * 获取方块的实际碰撞包围盒列表，与 [getBoxPieces] / [getCollisionShape] 共享同一 VoxelShape 数据源。
     * 对于大多数方块返回单个 AABB；对于楼梯、栅栏等复杂形状返回多个子包围盒。
     */
    fun getBlockAabbs(state: BlockState): List<AABB> {
        return AABB_CACHE.computeIfAbsent(state) {
            val voxel = it.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty())
            if (voxel.isEmpty) emptyList() else voxel.toAabbs()
        }
    }

    /**
     * 清空本物理世界持有的全部方块形状缓存。
     */
    fun clear() {
        SHAPE_CACHE.clear()
        AABB_CACHE.clear()
        BOX_PIECES_CACHE.clear()
        mergeableTypeCache.clear()
        halfVoxelMaskCache.clear()
        boxShapePool.clear()
    }

    private fun buildCollisionShape(blockState: BlockState): CollisionShape {
        val pieces = getBoxPieces(blockState)
        if (pieces.isEmpty()) return FULL_BLOCK
        if (pieces.size == 1 && pieces[0].isCentered()) {
            return pieces[0].shape
        }
        val compound = CompoundCollisionShape(pieces.size)
        for (piece in pieces) {
            compound.addChildShape(piece.shape, piece.offsetX, piece.offsetY, piece.offsetZ)
        }
        return compound
    }

    private fun buildBoxPieces(blockState: BlockState): List<BoxPiece> {
        if (blockState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return fullBlockPieces
        }
        val aabbs = getBlockAabbs(blockState)
        if (aabbs.isEmpty()) return emptyList()
        val pieces = ArrayList<BoxPiece>(aabbs.size)
        for (aabb in aabbs) {
            val hx = ((aabb.maxX - aabb.minX) * 0.5).toFloat()
            val hy = ((aabb.maxY - aabb.minY) * 0.5).toFloat()
            val hz = ((aabb.maxZ - aabb.minZ) * 0.5).toFloat()
            if (hx <= MIN_BOX_HALF_EXTENT || hy <= MIN_BOX_HALF_EXTENT || hz <= MIN_BOX_HALF_EXTENT) {
                continue
            }
            val ox = ((aabb.minX + aabb.maxX) * 0.5 - 0.5).toFloat()
            val oy = ((aabb.minY + aabb.maxY) * 0.5 - 0.5).toFloat()
            val oz = ((aabb.minZ + aabb.maxZ) * 0.5 - 0.5).toFloat()
            pieces.add(BoxPiece(getOrCreateBoxShape(hx, hy, hz), ox, oy, oz))
        }
        return if (pieces.isEmpty()) emptyList() else pieces
    }

    /**
     * 按半轴尺寸获取（或创建并缓存）不可变 [BoxCollisionShape]，供 [BlockMerger] 与复杂子盒共享。
     */
    fun getOrCreateBoxShape(hx: Float, hy: Float, hz: Float): BoxCollisionShape {
        if (hx == 0.5f && hy == 0.5f && hz == 0.5f) return FULL_BLOCK
        val key = BoxKey(
            java.lang.Float.floatToIntBits(hx),
            java.lang.Float.floatToIntBits(hy),
            java.lang.Float.floatToIntBits(hz)
        )
        return boxShapePool.computeIfAbsent(key) {
            createBoxShape(hx, hy, hz)
        }
    }

    private fun createBoxShape(hx: Float, hy: Float, hz: Float): BoxCollisionShape {
        val box = BoxCollisionShape(hx, hy, hz)
        val minHalfExtent = minOf(hx, hy, hz)
        val defaultMargin = CollisionShape.getDefaultMargin()
        if (minHalfExtent < defaultMargin) {
            // 仅对超薄子盒（如地毯、睡莲、薄雪）收缩边距，防止默认 0.04m 边距将薄片顶胖；
            // 常规厚度方块（楼梯、半砖、完整方块等）保留默认 0.04m，避免恶化接缝法线。
            box.margin = minHalfExtent.coerceAtLeast(MIN_BOX_MARGIN)
        }
        return box
    }

    /**
     * 判断方块是否是单盒且在 XZ 平面占满 `[0, 1] × [0, 1]` 的形状。
     * 必须校验单盒，避免外包盒恰好占满 XZ 的多子盒方块被误判为实心半砖。
     */
    fun isXZFullShape(state: BlockState): Boolean {
        val aabbs = getBlockAabbs(state)
        if (aabbs.size != 1) return false
        val box = aabbs[0]
        return box.minX == 0.0 && box.minZ == 0.0 && box.maxX == 1.0 && box.maxZ == 1.0
    }

    /**
     * 判断形状是否是可由 [BlockMerger] 合并的简单形状（完整方块或上下半砖）。
     */
    fun isMergeableShape(state: BlockState): Boolean = getMergeableShapeType(state) != 0

    /**
     * 单次计算并缓存可合并形状的类型标识（0=不可合并，1=完整方块，2=上半砖，3=下半砖）。
     * 与 [BlockMerger] 的 `TYPE_NONE / TYPE_FULL / TYPE_UPPER_HALF / TYPE_LOWER_HALF` 严格一致。
     */
    fun getMergeableShapeType(state: BlockState): Int {
        return mergeableTypeCache.computeIfAbsent(state) { computeMergeableShapeType(it) }
    }

    /**
     * 获取方块的 `2×2×2` 半格体素掩码（结果按 [BlockState] 缓存）。
     *
     * @return [HALF_VOXEL_FULL]（`0xFF`）表示完整方块；其他非零值表示半格对齐方块（半砖、楼梯等）；
     * [HALF_VOXEL_NONE]（`0`）表示空碰撞或非半格对齐方块。
     */
    fun getHalfVoxelMask(state: BlockState): Int {
        return halfVoxelMaskCache.computeIfAbsent(state) { computeHalfVoxelMask(it) }
    }

    private fun computeHalfVoxelMask(state: BlockState): Int {
        if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return HALF_VOXEL_FULL
        }
        val aabbs = getBlockAabbs(state)
        if (aabbs.isEmpty()) return HALF_VOXEL_NONE
        var mask = 0
        for (aabb in aabbs) {
            val x0 = halfGridCoord(aabb.minX) ?: return HALF_VOXEL_NONE
            val x1 = halfGridCoord(aabb.maxX) ?: return HALF_VOXEL_NONE
            val y0 = halfGridCoord(aabb.minY) ?: return HALF_VOXEL_NONE
            val y1 = halfGridCoord(aabb.maxY) ?: return HALF_VOXEL_NONE
            val z0 = halfGridCoord(aabb.minZ) ?: return HALF_VOXEL_NONE
            val z1 = halfGridCoord(aabb.maxZ) ?: return HALF_VOXEL_NONE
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

    private fun computeMergeableShapeType(state: BlockState): Int {
        return when (getHalfVoxelMask(state)) {
            HALF_VOXEL_FULL -> 1
            0xF0 -> 2
            0x0F -> 3
            else -> 0
        }
    }

    /**
     * 获取形状的类型标识，用于合并时的形状匹配（与 [getMergeableShapeType] 一致）。
     */
    fun getShapeType(state: BlockState): Int = getMergeableShapeType(state)

    /** 获取方块的 16×16×16 原始实心微体素掩码（共享线程安全缓存）。 */
    fun getOriginalSolidMask(state: BlockState): LongArray = VoxelSolidMaskCache.getMask(state)

    /** 获取方块的 16×16×16 原始实心微体素总数（完整方块为 4096）。 */
    fun getOriginalSolidCount(state: BlockState): Int = VoxelSolidMaskCache.getSolidCount(state)
}

fun BlockState.getBulletCollisionShape(level: PhysicsLevel): CollisionShape {
    return level.blockShapeManager.getCollisionShape(this)
}