package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 16³ 微体素的纯几何雕刻算法（球形、圆柱、圆台）。
 *
 * 特点：
 * - 使用世界微体素整数坐标 `(vx, vy, vz)` + `seed` 计算毛刺噪声，跨方块边界完全连续；
 * - 线段雕刻保证中心线微体素必通，球形雕刻保证中心点微体素必中（当 radius > 0）；
 * - 仅返回实际新挖掉实心位的 `deltaMask`（无新增时返回 `null`）。
 */
object VoxelCarveMath {

    private const val N = VoxelBitMath.GRID_SIZE
    private const val VOXEL = VoxelBitMath.VOXEL_SIZE
    private const val VOXEL_F = VoxelBitMath.VOXEL_SIZE_F

    @JvmStatic
    fun maxJitterAmplitude(radius: Float, roughness: Float): Float {
        if (roughness <= 0f) return 0f
        // 大半径球壳（如爆炸弹坑 R=2~5m）毛刺基准上限钳制在 0.35m，避免产生过宽的异常尖刺
        val base = max(0.75f * VOXEL_F, min(0.35f, 0.40f * max(0f, radius)))
        return roughness * base
    }

    /** 遍历球形雕刻可能触及的全部方块坐标。 */
    @JvmStatic
    fun forEachBlockInSphere(
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile,
        consumer: (Int, Int, Int) -> Unit
    ) {
        if (!radius.isFinite() || radius <= 0f) return
        if (!isFinite(center)) return
        val reach = radius.toDouble() + maxJitterAmplitude(radius, profile.roughness).toDouble() + VOXEL
        val minX = floor(center.x - reach).toInt()
        val maxX = floor(center.x + reach).toInt()
        val minY = floor(center.y - reach).toInt()
        val maxY = floor(center.y + reach).toInt()
        val minZ = floor(center.z - reach).toInt()
        val maxZ = floor(center.z + reach).toInt()
        for (bx in minX..maxX) {
            for (by in minY..maxY) {
                for (bz in minZ..maxZ) {
                    consumer(bx, by, bz)
                }
            }
        }
    }

    /** 遍历圆台/圆柱雕刻可能触及的全部方块坐标（用线段 AABB + 距离预筛避免遍历大片无关空气）。 */
    @JvmStatic
    fun forEachBlockInCone(
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile,
        consumer: (Int, Int, Int) -> Unit
    ) {
        if (!isFinite(start) || !isFinite(end)) return
        val sr = if (startRadius.isFinite()) max(0f, startRadius) else 0f
        val er = if (endRadius.isFinite()) max(0f, endRadius) else 0f
        val maxR = max(sr, er)
        val reach = maxR.toDouble() + maxJitterAmplitude(maxR, profile.roughness).toDouble() + VOXEL

        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val lenSq = dx * dx + dy * dy + dz * dz
        if (lenSq < 1e-12) {
            if (maxR > 0f) forEachBlockInSphere(start, maxR, profile, consumer)
            return
        }

        val minX = floor(min(start.x, end.x) - reach).toInt()
        val maxX = floor(max(start.x, end.x) + reach).toInt()
        val minY = floor(min(start.y, end.y) - reach).toInt()
        val maxY = floor(max(start.y, end.y) + reach).toInt()
        val minZ = floor(min(start.z, end.z) - reach).toInt()
        val maxZ = floor(max(start.z, end.z) + reach).toInt()

        // 方块外接球半径 sqrt(3)/2 ≈ 0.8661，用于快速剔除远离斜线段的方块
        val blockCullDist = reach + 0.867
        val blockCullDistSq = blockCullDist * blockCullDist
        val invLenSq = 1.0 / lenSq

        for (bx in minX..maxX) {
            val cx = bx + 0.5
            for (by in minY..maxY) {
                val cy = by + 0.5
                for (bz in minZ..maxZ) {
                    val cz = bz + 0.5
                    val t = (((cx - start.x) * dx + (cy - start.y) * dy + (cz - start.z) * dz) * invLenSq)
                        .coerceIn(0.0, 1.0)
                    val px = start.x + dx * t - cx
                    val py = start.y + dy * t - cy
                    val pz = start.z + dz * t - cz
                    if (px * px + py * py + pz * pz <= blockCullDistSq) {
                        consumer(bx, by, bz)
                    }
                }
            }
        }
    }

    /**
     * 计算球形雕刻在单个方块内新挖掉的实心微体素掩码。
     * 若没有新挖掉任何实心位则返回 `null`。
     */
    @JvmStatic
    fun computeSphereDelta(
        blockPos: BlockPos,
        originalSolid: LongArray,
        existingMainHoles: LongArray?,
        existingPendingHoles: LongArray?,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile
    ): LongArray? {
        if (!radius.isFinite() || radius <= 0f || !isFinite(center)) return null
        val bx = blockPos.x
        val by = blockPos.y
        val bz = blockPos.z

        val roughness = profile.roughness
        val seed = profile.seed
        val jitterAmp = maxJitterAmplitude(radius, roughness)
        val maxReach = radius.toDouble() + jitterAmp.toDouble()

        val lxMin = floor((center.x - maxReach - bx) * N).toInt().coerceIn(0, N - 1)
        val lxMax = ceil((center.x + maxReach - bx) * N).toInt().coerceIn(0, N - 1)
        val lyMin = floor((center.y - maxReach - by) * N).toInt().coerceIn(0, N - 1)
        val lyMax = ceil((center.y + maxReach - by) * N).toInt().coerceIn(0, N - 1)
        val lzMin = floor((center.z - maxReach - bz) * N).toInt().coerceIn(0, N - 1)
        val lzMax = ceil((center.z + maxReach - bz) * N).toInt().coerceIn(0, N - 1)

        var delta: LongArray? = null
        val baseVx = bx * N
        val baseVy = by * N
        val baseVz = bz * N

        for (lz in lzMin..lzMax) {
            val wz = bz + (lz + 0.5) * VOXEL
            val dz = wz - center.z
            val dzSq = dz * dz
            val zOff = lz shl 8
            for (ly in lyMin..lyMax) {
                val wy = by + (ly + 0.5) * VOXEL
                val dy = wy - center.y
                val dyzSq = dzSq + dy * dy
                val yzOff = zOff + (ly shl 4)
                for (lx in lxMin..lxMax) {
                    val idx = yzOff + lx
                    if (!isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) continue
                    val wx = bx + (lx + 0.5) * VOXEL
                    val dx = wx - center.x
                    val distSq = dyzSq + dx * dx
                    val effR = if (roughness > 0f) {
                        val noise = VoxelBitMath.fractalCarveNoise(baseVx + lx, baseVy + ly, baseVz + lz, seed)
                        max(0f, radius + noise * jitterAmp).toDouble()
                    } else {
                        radius.toDouble()
                    }
                    if (distSq <= effR * effR) {
                        if (delta == null) delta = LongArray(VoxelBitMath.WORD_COUNT)
                        VoxelBitMath.setBit(delta, idx)
                    }
                }
            }
        }

        // 小半径保底：若球心落在本方块内（或紧贴表面），保证至少挖掉球心最近的 1 格实心微体素
        val clx = floor((center.x - bx) * N).toInt()
        val cly = floor((center.y - by) * N).toInt()
        val clz = floor((center.z - bz) * N).toInt()
        if (clx in 0 until N && cly in 0 until N && clz in 0 until N) {
            val idx = VoxelBitMath.index(clx, cly, clz)
            if (isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) {
                if (delta == null) delta = LongArray(VoxelBitMath.WORD_COUNT)
                VoxelBitMath.setBit(delta, idx)
            }
        }

        return delta
    }

    /**
     * 计算圆台/圆柱线段雕刻在单个方块内新挖掉的实心微体素掩码。
     * 若没有新挖掉任何实心位则返回 `null`。
     */
    @JvmStatic
    fun computeConeDelta(
        blockPos: BlockPos,
        originalSolid: LongArray,
        existingMainHoles: LongArray?,
        existingPendingHoles: LongArray?,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile
    ): LongArray? {
        if (!isFinite(start) || !isFinite(end)) return null
        val sr = if (startRadius.isFinite()) max(0f, startRadius) else 0f
        val er = if (endRadius.isFinite()) max(0f, endRadius) else 0f
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        val lenSq = dx * dx + dy * dy + dz * dz
        if (lenSq < 1e-12) {
            return computeSphereDelta(
                blockPos, originalSolid, existingMainHoles, existingPendingHoles,
                start, max(sr, er), profile
            )
        }

        val len = sqrt(lenSq)
        val invLenSq = 1.0 / lenSq
        val bx = blockPos.x
        val by = blockPos.y
        val bz = blockPos.z

        val roughness = profile.roughness
        val seed = profile.seed
        val maxR = max(sr, er)
        val maxReach = maxR.toDouble() + maxJitterAmplitude(maxR, roughness).toDouble() + VOXEL

        // 仅扫描线段外包 AABB 与本方块相交的局部体素区间
        val lxMin = floor((min(start.x, end.x) - maxReach - bx) * N).toInt().coerceIn(0, N - 1)
        val lxMax = ceil((max(start.x, end.x) + maxReach - bx) * N).toInt().coerceIn(0, N - 1)
        val lyMin = floor((min(start.y, end.y) - maxReach - by) * N).toInt().coerceIn(0, N - 1)
        val lyMax = ceil((max(start.y, end.y) + maxReach - by) * N).toInt().coerceIn(0, N - 1)
        val lzMin = floor((min(start.z, end.z) - maxReach - bz) * N).toInt().coerceIn(0, N - 1)
        val lzMax = ceil((max(start.z, end.z) + maxReach - bz) * N).toInt().coerceIn(0, N - 1)

        var delta: LongArray? = null
        val baseVx = bx * N
        val baseVy = by * N
        val baseVz = bz * N
        // 轴向起止容差半格，防止圆台端面越过精确停弹点过多
        val endMarginT = 0.5 * VOXEL / len

        if (lxMin <= lxMax && lyMin <= lyMax && lzMin <= lzMax) {
            for (lz in lzMin..lzMax) {
                val wz = bz + (lz + 0.5) * VOXEL
                val zOff = lz shl 8
                for (ly in lyMin..lyMax) {
                    val wy = by + (ly + 0.5) * VOXEL
                    val yzOff = zOff + (ly shl 4)
                    for (lx in lxMin..lxMax) {
                        val idx = yzOff + lx
                        if (!isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) continue
                        val wx = bx + (lx + 0.5) * VOXEL

                        val rawT = ((wx - start.x) * dx + (wy - start.y) * dy + (wz - start.z) * dz) * invLenSq
                        if (rawT < -endMarginT || rawT > 1.0 + endMarginT) continue
                        val t = rawT.coerceIn(0.0, 1.0)

                        val px = start.x + dx * t - wx
                        val py = start.y + dy * t - wy
                        val pz = start.z + dz * t - wz
                        val distSq = px * px + py * py + pz * pz

                        val localR = (sr + (er - sr) * t.toFloat())
                        val effR = if (roughness > 0f) {
                            val noise = VoxelBitMath.fractalCarveNoise(baseVx + lx, baseVy + ly, baseVz + lz, seed)
                            max(0f, localR + noise * maxJitterAmplitude(localR, roughness)).toDouble()
                        } else {
                            localR.toDouble()
                        }
                        if (distSq <= effR * effR) {
                            if (delta == null) delta = LongArray(VoxelBitMath.WORD_COUNT)
                            VoxelBitMath.setBit(delta, idx)
                        }
                    }
                }
            }
        }

        // 中心线必通保底：即使半径极小或毛刺很强，线段中心线经过的实心体素一律挖通
        delta = carveCenterlineInBlock(
            delta, bx, by, bz, originalSolid, existingMainHoles, existingPendingHoles,
            start, dx, dy, dz, len
        )

        return delta
    }

    /** 线段与单方块 AABB 裁剪后，对中心线经过的 16³ 格做必通 DDA。 */
    private fun carveCenterlineInBlock(
        existingDelta: LongArray?,
        bx: Int, by: Int, bz: Int,
        originalSolid: LongArray,
        existingMainHoles: LongArray?,
        existingPendingHoles: LongArray?,
        start: Vec3,
        dx: Double, dy: Double, dz: Double,
        len: Double
    ): LongArray? {
        var tMin = 0.0
        var tMax = 1.0

        val rx = clipAxis(start.x, dx, bx.toDouble(), bx + 1.0, tMin, tMax) ?: return existingDelta
        tMin = rx.first; tMax = rx.second
        val ry = clipAxis(start.y, dy, by.toDouble(), by + 1.0, tMin, tMax) ?: return existingDelta
        tMin = ry.first; tMax = ry.second
        val rz = clipAxis(start.z, dz, bz.toDouble(), bz + 1.0, tMin, tMax) ?: return existingDelta
        tMin = rz.first; tMax = rz.second

        if (tMax < tMin) return existingDelta

        var delta = existingDelta
        val segLen = (tMax - tMin) * len
        val steps = max(1, ceil(segLen * N * 2.0).toInt())
        val invSteps = 1.0 / steps
        for (i in 0..steps) {
            val t = tMin + (tMax - tMin) * (i * invSteps)
            val lx = floor((start.x + dx * t - bx) * N).toInt().coerceIn(0, N - 1)
            val ly = floor((start.y + dy * t - by) * N).toInt().coerceIn(0, N - 1)
            val lz = floor((start.z + dz * t - bz) * N).toInt().coerceIn(0, N - 1)
            val idx = VoxelBitMath.index(lx, ly, lz)
            if (isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) {
                if (delta == null) delta = LongArray(VoxelBitMath.WORD_COUNT)
                VoxelBitMath.setBit(delta, idx)
            }
        }
        return delta
    }

    private fun clipAxis(
        origin: Double,
        delta: Double,
        minB: Double,
        maxB: Double,
        tMin: Double,
        tMax: Double
    ): Pair<Double, Double>? {
        if (abs(delta) < 1e-12) {
            return if (origin < minB || origin > maxB) null else Pair(tMin, tMax)
        }
        val inv = 1.0 / delta
        var t1 = (minB - origin) * inv
        var t2 = (maxB - origin) * inv
        if (t1 > t2) {
            val tmp = t1; t1 = t2; t2 = tmp
        }
        val nMin = max(tMin, t1)
        val nMax = min(tMax, t2)
        return if (nMin > nMax) null else Pair(nMin, nMax)
    }

    private fun isCarvableCell(
        originalSolid: LongArray,
        mainHoles: LongArray?,
        pendingHoles: LongArray?,
        idx: Int
    ): Boolean {
        val w = idx ushr 6
        val bit = 1L shl (idx and 63)
        if ((originalSolid[w] and bit) == 0L) return false
        if (mainHoles != null && (mainHoles[w] and bit) != 0L) return false
        if (pendingHoles != null && (pendingHoles[w] and bit) != 0L) return false
        return true
    }

    private fun isFinite(v: Vec3): Boolean {
        return v.x.isFinite() && v.y.isFinite() && v.z.isFinite()
    }
}
