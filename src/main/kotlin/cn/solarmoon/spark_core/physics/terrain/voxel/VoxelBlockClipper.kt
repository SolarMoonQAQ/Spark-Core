package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import kotlin.math.abs
import kotlin.math.floor

/**
 * 原版射线查询（`BlockGetter.clip`、`ProjectileUtil`、`AbstractArrow` 等）的 16³ 微体素穿孔适配器。
 *
 * - 未受损世界通过 `hasAnyDamage` O(1) 短路，零额外开销；
 * - 仅对 `COLLIDER`（全部原版与模组投射物）和 `VISUAL`（视线）生效；`OUTLINE` 保持原版整块轮廓，
 *   确保玩家仍可正常选中、挖掘或右键交互受损方块；
 * - 穿过空洞时返回 `null` 使原版 `traverseBlocks` 继续前行；撞到剩余实心微体素时返回精确的弹坑内壁命中点与法线。
 */
object VoxelBlockClipper {

    private const val N = VoxelBitMath.GRID_SIZE
    private const val INV_N = VoxelBitMath.VOXEL_SIZE
    private const val EPS = 1e-9

    /** 线程局部暂存最近一次 `ClipContext.getBlockShape` 的模式与方块坐标，供紧随其后的 `clipWithInteractionOverride` 消费。 */
    private class ThreadClipState {
        var blockPosLong: Long = Long.MIN_VALUE
        var mode: ClipContext.Block? = null
    }

    private val threadClipState: ThreadLocal<ThreadClipState> = ThreadLocal.withInitial(::ThreadClipState)

    /** 由 `ClipContextAccessor` 在 `ClipContext.getBlockShape` 入口调用。 */
    @JvmStatic
    fun recordThreadClipMode(mode: ClipContext.Block, pos: BlockPos) {
        val state = threadClipState.get()
        state.mode = mode
        state.blockPosLong = pos.asLong()
    }

    /**
     * 由 `BlockGetterVoxelClipMixin` 在 `clipWithInteractionOverride` 入口调用（零分配）。
     * 仅当紧前 `getBlockShape` 针对同一 `pos` 且模式为 `COLLIDER` 或 `VISUAL`、维度有损伤、
     * 目标方块有空洞且原始碰撞形状非空时返回 `true`。
     */
    @JvmStatic
    fun shouldInterceptBlock(level: Level, pos: BlockPos, shape: net.minecraft.world.phys.shapes.VoxelShape): Boolean {
        val st = threadClipState.get()
        val posLong = pos.asLong()
        if (st.blockPosLong != posLong) return false
        val mode = st.mode
        st.blockPosLong = Long.MIN_VALUE
        if (mode != ClipContext.Block.COLLIDER && mode != ClipContext.Block.VISUAL) return false
        if (shape.isEmpty) return false
        if (!hasAnyDamage(level)) return false
        return getHoleMask(level, pos) != null
    }

    /** 对已确认存在微体素空洞的方块执行单块 16³ 射线求交（穿过空洞返回 `null`）。 */
    @JvmStatic
    fun clipDamagedBlock(
        level: Level,
        startVec: Vec3,
        endVec: Vec3,
        pos: BlockPos,
        state: BlockState
    ): BlockHitResult? {
        val holes = getHoleMask(level, pos) ?: return null
        return clipSingleMask(startVec, endVec, pos, VoxelSolidMaskCache.getMask(state), holes)
    }

    /** O(1) 快速判断当前维度是否存在任何微体素受损方块。 */
    @JvmStatic
    fun hasAnyDamage(level: Level): Boolean {
        if (!VoxelDamageSettings.isEnabled()) return false
        if (level is ServerLevel) {
            val mgr = LevelVoxelDamageManager.getOrNull(level) ?: return false
            return mgr.hasAnyDamagedBlocks()
        }
        val bridge = LevelVoxelDamageManager.clientQueryBridge ?: return false
        return bridge.hasAnyDamage(level)
    }

    /** 读取指定方块的空洞掩码（双端统一，未受损返回 `null`）。 */
    @JvmStatic
    fun getHoleMask(level: Level, pos: BlockPos): LongArray? {
        if (level is ServerLevel) {
            if (!level.server.isSameThread) return null
            return LevelVoxelDamageManager.getOrNull(level)?.getDamage(pos)?.carvedMask
        }
        val bridge = LevelVoxelDamageManager.clientQueryBridge ?: return null
        return bridge.getHoleMask(level, pos.x, pos.y, pos.z)
    }

    /**
     * 判断世界坐标 `point` 在指定受损方块内是否落在**剩余实心微体素**中。
     * 供 `AbstractArrow` 阻止箭矢在微体素空洞半空中误判 `inGround = true`。
     */
    @JvmStatic
    fun isPointInRemainingSolid(level: Level, pos: BlockPos, state: BlockState, point: Vec3): Boolean {
        val holes = getHoleMask(level, pos) ?: return true
        val lx = floor((point.x - pos.x) * N).toInt()
        val ly = floor((point.y - pos.y) * N).toInt()
        val lz = floor((point.z - pos.z) * N).toInt()
        if (lx !in 0 until N || ly !in 0 until N || lz !in 0 until N) return false
        val idx = VoxelBitMath.index(lx, ly, lz)
        val orig = VoxelSolidMaskCache.getMask(state)
        return VoxelBitMath.isBitSet(orig, idx) && !VoxelBitMath.isBitSet(holes, idx)
    }

    /**
     * 若当前维度存在微体素损伤且 `mode` 为 `COLLIDER` 或 `VISUAL`，执行支持微体素穿孔的 `BlockGetter.clip`。
     * 否则返回 `null` 交回原版路径。
     */
    @JvmStatic
    fun clipLevel(level: Level, context: ClipContext, mode: ClipContext.Block): BlockHitResult? {
        if (mode != ClipContext.Block.COLLIDER && mode != ClipContext.Block.VISUAL) return null
        if (!hasAnyDamage(level)) return null

        return BlockGetter.traverseBlocks(
            context.from,
            context.to,
            context,
            { ctx, pos ->
                val state = level.getBlockState(pos)
                val fluidState = level.getFluidState(pos)
                val from = ctx.from
                val to = ctx.to

                val holes = getHoleMask(level, pos)
                val blockHit: BlockHitResult? = if (holes != null) {
                    val shape = ctx.getBlockShape(state, level, pos)
                    if (shape.isEmpty) {
                        null
                    } else {
                        clipSingleMask(from, to, pos, VoxelSolidMaskCache.getMask(state), holes)
                    }
                } else {
                    val shape = ctx.getBlockShape(state, level, pos)
                    level.clipWithInteractionOverride(from, to, pos, shape, state)
                }

                val fluidShape = ctx.getFluidShape(fluidState, level, pos)
                val fluidHit = fluidShape.clip(from, to, pos)
                val dBlock = if (blockHit == null) Double.MAX_VALUE else from.distanceToSqr(blockHit.location)
                val dFluid = if (fluidHit == null) Double.MAX_VALUE else from.distanceToSqr(fluidHit.location)
                if (dBlock <= dFluid) blockHit else fluidHit
            },
            { ctx ->
                val delta = ctx.from.subtract(ctx.to)
                BlockHitResult.miss(
                    ctx.to,
                    Direction.getNearest(delta.x, delta.y, delta.z),
                    BlockPos.containing(ctx.to)
                )
            }
        )
    }

    /**
     * 对单个受损方块执行零分配 16³ 3D DDA 射线求交（纯算法入口，便于单元测试）。
     *
     * @return 首个命中的剩余实心微体素交点与法线；若射线完全穿过空洞未碰到任何实心体素则返回 `null`
     */
    @JvmStatic
    fun clipSingleMask(
        from: Vec3,
        to: Vec3,
        pos: BlockPos,
        originalSolid: LongArray,
        holes: LongArray
    ): BlockHitResult? {
        val bx = pos.x.toDouble()
        val by = pos.y.toDouble()
        val bz = pos.z.toDouble()
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z

        // 1. 将线段 [from, to] 精确裁剪到方块 AABB [bx..bx+1, by..by+1, bz..bz+1]
        var tMin = 0.0
        var tMax = 1.0
        var entryFace: Direction? = null

        // X slab
        if (abs(dx) < EPS) {
            if (from.x < bx || from.x > bx + 1.0) return null
        } else {
            val inv = 1.0 / dx
            var t1 = (bx - from.x) * inv
            var t2 = (bx + 1.0 - from.x) * inv
            var face = Direction.WEST
            if (t1 > t2) {
                val tmp = t1; t1 = t2; t2 = tmp
                face = Direction.EAST
            }
            if (t1 > tMin) {
                tMin = t1
                entryFace = face
            }
            if (t2 < tMax) tMax = t2
            if (tMin > tMax) return null
        }

        // Y slab
        if (abs(dy) < EPS) {
            if (from.y < by || from.y > by + 1.0) return null
        } else {
            val inv = 1.0 / dy
            var t1 = (by - from.y) * inv
            var t2 = (by + 1.0 - from.y) * inv
            var face = Direction.DOWN
            if (t1 > t2) {
                val tmp = t1; t1 = t2; t2 = tmp
                face = Direction.UP
            }
            if (t1 > tMin) {
                tMin = t1
                entryFace = face
            }
            if (t2 < tMax) tMax = t2
            if (tMin > tMax) return null
        }

        // Z slab
        if (abs(dz) < EPS) {
            if (from.z < bz || from.z > bz + 1.0) return null
        } else {
            val inv = 1.0 / dz
            var t1 = (bz - from.z) * inv
            var t2 = (bz + 1.0 - from.z) * inv
            var face = Direction.NORTH
            if (t1 > t2) {
                val tmp = t1; t1 = t2; t2 = tmp
                face = Direction.SOUTH
            }
            if (t1 > tMin) {
                tMin = t1
                entryFace = face
            }
            if (t2 < tMax) tMax = t2
            if (tMin > tMax) return null
        }

        val startedInside = entryFace == null
        val segStartX = from.x + dx * tMin
        val segStartY = from.y + dy * tMin
        val segStartZ = from.z + dz * tMin

        // 向内轻推极小量，避免恰好落在方块/体素边界时向下取整错格
        val nudge = minOf(1e-6, (tMax - tMin) * 0.25)
        val probeX = from.x + dx * (tMin + nudge)
        val probeY = from.y + dy * (tMin + nudge)
        val probeZ = from.z + dz * (tMin + nudge)

        var vx = floor((probeX - bx) * N).toInt().coerceIn(0, N - 1)
        var vy = floor((probeY - by) * N).toInt().coerceIn(0, N - 1)
        var vz = floor((probeZ - bz) * N).toInt().coerceIn(0, N - 1)

        // 若线段退化为一点，直接测该体素
        if (tMax - tMin <= EPS) {
            val idx = VoxelBitMath.index(vx, vy, vz)
            if (isRemainingSolid(originalSolid, holes, idx)) {
                val face = entryFace ?: Direction.getNearest(-dx, -dy, -dz)
                return BlockHitResult(Vec3(segStartX, segStartY, segStartZ), face, pos.immutable(), startedInside)
            }
            return null
        }

        // 2. 在本方块 16³ 网格内执行 Amanatides–Woo 3D DDA
        val stepX = if (dx > EPS) 1 else if (dx < -EPS) -1 else 0
        val stepY = if (dy > EPS) 1 else if (dy < -EPS) -1 else 0
        val stepZ = if (dz > EPS) 1 else if (dz < -EPS) -1 else 0

        val tDeltaX = if (stepX != 0) abs(INV_N / dx) else Double.POSITIVE_INFINITY
        val tDeltaY = if (stepY != 0) abs(INV_N / dy) else Double.POSITIVE_INFINITY
        val tDeltaZ = if (stepZ != 0) abs(INV_N / dz) else Double.POSITIVE_INFINITY

        var tNextX = if (stepX > 0) ((bx + (vx + 1) * INV_N) - from.x) / dx
        else if (stepX < 0) ((bx + vx * INV_N) - from.x) / dx
        else Double.POSITIVE_INFINITY

        var tNextY = if (stepY > 0) ((by + (vy + 1) * INV_N) - from.y) / dy
        else if (stepY < 0) ((by + vy * INV_N) - from.y) / dy
        else Double.POSITIVE_INFINITY

        var tNextZ = if (stepZ > 0) ((bz + (vz + 1) * INV_N) - from.z) / dz
        else if (stepZ < 0) ((bz + vz * INV_N) - from.z) / dz
        else Double.POSITIVE_INFINITY

        var curT = tMin
        var curFace = entryFace ?: Direction.getNearest(-dx, -dy, -dz)
        var firstCell = true

        // 16³ 对角线最多穿行 16*3 = 48 个微体素
        for (step in 0 until 64) {
            val idx = VoxelBitMath.index(vx, vy, vz)
            if (isRemainingSolid(originalSolid, holes, idx)) {
                val hitT = curT.coerceIn(tMin, tMax)
                val hx = (from.x + dx * hitT).coerceIn(bx, bx + 1.0)
                val hy = (from.y + dy * hitT).coerceIn(by, by + 1.0)
                val hz = (from.z + dz * hitT).coerceIn(bz, bz + 1.0)
                return BlockHitResult(Vec3(hx, hy, hz), curFace, pos.immutable(), firstCell && startedInside)
            }
            firstCell = false

            if (tNextX <= tNextY && tNextX <= tNextZ) {
                curT = tNextX
                if (curT > tMax + EPS) break
                tNextX += tDeltaX
                vx += stepX
                curFace = if (stepX > 0) Direction.WEST else Direction.EAST
                if (vx !in 0 until N) break
            } else if (tNextY <= tNextZ) {
                curT = tNextY
                if (curT > tMax + EPS) break
                tNextY += tDeltaY
                vy += stepY
                curFace = if (stepY > 0) Direction.DOWN else Direction.UP
                if (vy !in 0 until N) break
            } else {
                curT = tNextZ
                if (curT > tMax + EPS) break
                tNextZ += tDeltaZ
                vz += stepZ
                curFace = if (stepZ > 0) Direction.NORTH else Direction.SOUTH
                if (vz !in 0 until N) break
            }
        }
        return null
    }

    private fun isRemainingSolid(orig: LongArray, holes: LongArray, idx: Int): Boolean {
        val w = idx ushr 6
        val bit = 1L shl (idx and 63)
        return (orig[w] and bit) != 0L && (holes[w] and bit) == 0L
    }
}
