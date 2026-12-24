package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.api.terrain.VoxelRaySlice
import cn.solarmoon.spark_core.api.terrain.VoxelSliceVisitor
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 抽象方块与微体素数据源，供主线程、物理线程与纯 JVM 单元测试复用同一套零 GC 切片遍历算法。
 */
interface VoxelBlockProvider {
    /** 返回该方块状态；空气、无碰撞方块或未加载区域返回 `null`。 */
    fun getSolidBlockState(bx: Int, by: Int, bz: Int): BlockState?

    /** 返回非空方块的原始 16³ 实心掩码。 */
    fun getOriginalSolidMask(state: BlockState): LongArray

    /** 判断该状态是否为 16³ 全满的完整方块（用于 O(1) 跳跃快路径）。 */
    fun isFullSolidCube(state: BlockState): Boolean

    /**
     * 判断该方块是否存在任何微体素空洞（主线程快照或物理线程 pending 任一非空）。
     * 返回 `false` 时 [isHoleBitSet] 不必被调用。
     */
    fun hasHoleDamage(bx: Int, by: Int, bz: Int): Boolean

    /** 判断 `(bx, by, bz)` 内局部索引 `localIndex`（0..4095）是否已被挖空。 */
    fun isHoleBitSet(bx: Int, by: Int, bz: Int, localIndex: Int): Boolean
}

/**
 * 零 GC 主轴切片微体素遍历器。
 *
 * 沿射线主轴逐微体素切片（1/16 格）单调推进，使用预计算的 2D 横截面圆盘偏移表统计
 * 本片覆盖的总微体素数 `K` 与实际实心体素数 `M`（及按方块拆分的多材质计数）：
 * - 无需收集体素列表与排序；
 * - 未受损完整方块与空气区域走 O(1) 跳跃合并快路径；
 * - 复用单个 [MutableVoxelRaySlice]，热路径零堆分配。
 */
object VoxelSliceWalker {

    private const val N = VoxelBitMath.GRID_SIZE
    private const val VOXEL = VoxelBitMath.VOXEL_SIZE
    private const val MAX_DISK_RADIUS = 16

    /**
     * 预计算 2D 横截面圆盘整数偏移表：`DISK_OFFSETS[r]` 存交错的 `[du0, dv0, du1, dv1, ...]`。
     */
    private val DISK_OFFSETS: Array<IntArray> = Array(MAX_DISK_RADIUS + 1) { r ->
        val list = ArrayList<Int>((2 * r + 1) * (2 * r + 1) * 2)
        val rSq = r * r
        for (dv in -r..r) {
            for (du in -r..r) {
                if (du * du + dv * dv <= rSq) {
                    list.add(du)
                    list.add(dv)
                }
            }
        }
        IntArray(list.size) { list[it] }
    }

    /** 每线程复用的可变切片实例，避免主线程/物理线程并发冲突同时保持零 GC。 */
    private val THREAD_LOCAL_SLICE = ThreadLocal.withInitial { MutableVoxelRaySlice() }

    /** 返回给定探测半径（米）对应的截面圆盘覆盖体素总数 K。 */
    @JvmStatic
    fun footprintCountForRadius(probeRadius: Float): Int {
        val rCells = diskRadiusCells(probeRadius)
        return DISK_OFFSETS[rCells].size ushr 1
    }

    @JvmStatic
    fun diskRadiusCells(probeRadius: Float): Int {
        if (!probeRadius.isFinite() || probeRadius <= 0f) return 0
        return floor(probeRadius * N).toInt().coerceIn(0, MAX_DISK_RADIUS)
    }

    @JvmStatic
    fun walk(
        provider: VoxelBlockProvider,
        start: Vec3,
        end: Vec3,
        probeRadius: Float,
        visitor: VoxelSliceVisitor
    ) {
        if (!isFinite(start) || !isFinite(end)) return
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val lenSq = dx * dx + dy * dy + dz * dz
        if (lenSq < 1e-18) return
        val length = sqrt(lenSq)
        val invLen = 1.0 / length
        val ux = dx * invLen
        val uy = dy * invLen
        val uz = dz * invLen

        val absX = abs(ux)
        val absY = abs(uy)
        val absZ = abs(uz)

        // 主轴：0=X (u=Y, v=Z), 1=Y (u=X, v=Z), 2=Z (u=X, v=Y)
        val mainAxis: Int
        val startM: Double; val uM: Double
        val startU: Double; val uU: Double
        val startV: Double; val uV: Double
        val entryFace: Direction

        if (absX >= absY && absX >= absZ) {
            mainAxis = 0
            startM = start.x; uM = ux
            startU = start.y; uU = uy
            startV = start.z; uV = uz
            entryFace = if (ux > 0.0) Direction.WEST else Direction.EAST
        } else if (absY >= absZ) {
            mainAxis = 1
            startM = start.y; uM = uy
            startU = start.x; uU = ux
            startV = start.z; uV = uz
            entryFace = if (uy > 0.0) Direction.DOWN else Direction.UP
        } else {
            mainAxis = 2
            startM = start.z; uM = uz
            startU = start.x; uU = ux
            startV = start.y; uV = uy
            entryFace = if (uz > 0.0) Direction.NORTH else Direction.SOUTH
        }

        val mainSign = if (uM > 0.0) 1 else -1
        val invUM = 1.0 / uM
        val rCells = diskRadiusCells(probeRadius)
        val offsets = DISK_OFFSETS[rCells]
        val footprintCount = offsets.size ushr 1
        val slice = THREAD_LOCAL_SLICE.get()

        var t = 0.0
        val eps = 1e-9

        while (t < length - eps) {
            val sampleT = min(length, t + eps)
            var vMain = floor((startM + uM * sampleT) * N).toInt()
            var nextPlane = if (mainSign > 0) (vMain + 1) * VOXEL else vMain * VOXEL
            var tNext = (nextPlane - startM) * invUM
            if (tNext <= t + 1e-12) {
                vMain += mainSign
                nextPlane = if (mainSign > 0) (vMain + 1) * VOXEL else vMain * VOXEL
                tNext = (nextPlane - startM) * invUM
            }
            if (tNext > length) tNext = length
            if (tNext <= t + 1e-12) break

            val tMid = 0.5 * (t + tNext)
            val vU = floor((startU + uU * tMid) * N).toInt()
            val vV = floor((startV + uV * tMid) * N).toInt()

            // ===== 快路径：整个 2D 探测圆盘落在同一个方块内部 =====
            val minU = vU - rCells
            val maxU = vU + rCells
            val minV = vV - rCells
            val maxV = vV + rCells
            if ((minU shr 4) == (maxU shr 4) && (minV shr 4) == (maxV shr 4)) {
                val bm = vMain shr 4
                val bu = vU shr 4
                val bv = vV shr 4
                val bx: Int; val by: Int; val bz: Int
                when (mainAxis) {
                    0 -> { bx = bm; by = bu; bz = bv }
                    1 -> { bx = bu; by = bm; bz = bv }
                    else -> { bx = bu; by = bv; bz = bm }
                }

                val state = provider.getSolidBlockState(bx, by, bz)
                if (state == null) {
                    // 纯空气块：计算探测圆盘保持在本空气块内的最大安全跳跃距离
                    val tJump = computeSafeBlockJump(
                        tNext, length, bm, bu, bv, mainSign,
                        startM, invUM, startU, uU, startV, uV, rCells
                    )
                    t = tJump
                    continue
                }
                if (provider.isFullSolidCube(state) && !provider.hasHoleDamage(bx, by, bz)) {
                    // 未受损满方块：一次合并吐出整段实心切片，省去逐片位检查
                    val tJump = computeSafeBlockJump(
                        tNext, length, bm, bu, bv, mainSign,
                        startM, invUM, startU, uU, startV, uV, rCells
                    )
                    slice.reset(
                        t, tJump, footprintCount, entryFace,
                        start.x + ux * t, start.y + uy * t, start.z + uz * t
                    )
                    slice.addSolidVoxels(bx, by, bz, state, footprintCount)
                    if (!visitor.onSolidSlice(slice)) return
                    t = tJump
                    continue
                }
            }

            // ===== 通用路径：受损块 / 非满块 / 跨方块接缝，逐偏移测试 K 个格 =====
            slice.reset(
                t, tNext, footprintCount, entryFace,
                start.x + ux * t, start.y + uy * t, start.z + uz * t
            )

            // 1 项寄存器级块缓存，避免同一切片内同方块重复查表
            var cachedBx = Int.MIN_VALUE
            var cachedBy = Int.MIN_VALUE
            var cachedBz = Int.MIN_VALUE
            var cachedState: BlockState? = null
            var cachedSolidMask: LongArray? = null
            var cachedHasDamage = false

            var k = 0
            while (k < offsets.size) {
                val cu = vU + offsets[k]
                val cv = vV + offsets[k + 1]
                k += 2

                val vx: Int; val vy: Int; val vz: Int
                when (mainAxis) {
                    0 -> { vx = vMain; vy = cu; vz = cv }
                    1 -> { vx = cu; vy = vMain; vz = cv }
                    else -> { vx = cu; vy = cv; vz = vMain }
                }

                val bx = vx shr 4
                val by = vy shr 4
                val bz = vz shr 4
                if (bx != cachedBx || by != cachedBy || bz != cachedBz) {
                    cachedBx = bx; cachedBy = by; cachedBz = bz
                    cachedState = provider.getSolidBlockState(bx, by, bz)
                    if (cachedState != null) {
                        cachedSolidMask = provider.getOriginalSolidMask(cachedState)
                        cachedHasDamage = provider.hasHoleDamage(bx, by, bz)
                    } else {
                        cachedSolidMask = null
                        cachedHasDamage = false
                    }
                }

                val st = cachedState ?: continue
                val solidMask = cachedSolidMask ?: continue
                val localIdx = VoxelBitMath.index(vx and 15, vy and 15, vz and 15)
                if (!VoxelBitMath.isBitSet(solidMask, localIdx)) continue
                if (cachedHasDamage && provider.isHoleBitSet(bx, by, bz, localIdx)) continue

                slice.addSolidVoxels(bx, by, bz, st, 1)
            }

            if (slice.solidVoxelCount() > 0) {
                if (!visitor.onSolidSlice(slice)) return
            }

            t = tNext
        }
    }

    /**
     * 计算 2D 探测圆盘完全保持在方块 `(bm, bu, bv)` 内部的最大安全推进参数 `t`。
     * 横向边界保守内缩 `(rCells + 1) * VOXEL`，保证绝不会越过方块缝隙。
     */
    private fun computeSafeBlockJump(
        minT: Double,
        maxT: Double,
        bm: Int, bu: Int, bv: Int,
        mainSign: Int,
        startM: Double, invUM: Double,
        startU: Double, uU: Double,
        startV: Double, uV: Double,
        rCells: Int
    ): Double {
        val mainExitPlane = if (mainSign > 0) (bm + 1).toDouble() else bm.toDouble()
        var tLimit = (mainExitPlane - startM) * invUM

        val margin = (rCells + 1) * VOXEL
        if (abs(uU) > 1e-12) {
            val uExit = if (uU > 0.0) (bu + 1.0 - margin) else (bu + margin)
            val tU = (uExit - startU) / uU
            if (tU < tLimit) tLimit = tU
        }
        if (abs(uV) > 1e-12) {
            val vExit = if (uV > 0.0) (bv + 1.0 - margin) else (bv + margin)
            val tV = (vExit - startV) / uV
            if (tV < tLimit) tLimit = tV
        }

        val clamped = min(maxT, tLimit)
        return max(minT, clamped)
    }

    private fun isFinite(v: Vec3): Boolean = v.x.isFinite() && v.y.isFinite() && v.z.isFinite()
}

/**
 * 零 GC 可复用切片视图实现。
 */
internal class MutableVoxelRaySlice : VoxelRaySlice {

    private var startDist = 0.0
    private var endDist = 0.0
    private var footprint = 0
    private var solidTotal = 0
    private var count = 0
    private var face: Direction = Direction.UP
    private var entryX = 0.0
    private var entryY = 0.0
    private var entryZ = 0.0

    private var positions = Array(8) { BlockPos.MutableBlockPos() }
    private var states = arrayOfNulls<BlockState>(8)
    private var voxelCounts = IntArray(8)

    fun reset(
        startDistance: Double,
        endDistance: Double,
        footprintCount: Int,
        entryFace: Direction,
        ex: Double, ey: Double, ez: Double
    ) {
        this.startDist = startDistance
        this.endDist = endDistance
        this.footprint = footprintCount
        this.solidTotal = 0
        this.count = 0
        this.face = entryFace
        this.entryX = ex
        this.entryY = ey
        this.entryZ = ez
    }

    fun addSolidVoxels(bx: Int, by: Int, bz: Int, state: BlockState, amount: Int) {
        solidTotal += amount
        for (i in 0 until count) {
            val pos = positions[i]
            if (pos.x == bx && pos.y == by && pos.z == bz) {
                voxelCounts[i] += amount
                return
            }
        }
        if (count == positions.size) {
            grow()
        }
        positions[count].set(bx, by, bz)
        states[count] = state
        voxelCounts[count] = amount
        count++
    }

    private fun grow() {
        val newCap = positions.size * 2
        val newPos = Array(newCap) { idx ->
            if (idx < positions.size) positions[idx] else BlockPos.MutableBlockPos()
        }
        positions = newPos
        states = states.copyOf(newCap)
        voxelCounts = voxelCounts.copyOf(newCap)
    }

    override fun startDistance(): Double = startDist
    override fun endDistance(): Double = endDist
    override fun footprintVoxelCount(): Int = footprint
    override fun solidVoxelCount(): Int = solidTotal
    override fun entryCount(): Int = count
    override fun blockPos(index: Int): BlockPos = positions[index]
    override fun blockState(index: Int): BlockState = states[index]!!
    override fun solidVoxelCount(index: Int): Int = voxelCounts[index]
    override fun entryPoint(): Vec3 = Vec3(entryX, entryY, entryZ)
    override fun entryFace(): Direction = face
}
