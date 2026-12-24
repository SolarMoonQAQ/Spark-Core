package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.world.phys.AABB
import kotlin.math.ceil

/**
 * 16×16×16 块内微体素位图与世界坐标确定性哈希工具。
 *
 * 索引编码与 `SectionSnapshot.getIndexFromRelativePos` 完全一致：
 * `index = lx + (ly shl 4) + (lz shl 8)`（0..4095），存储为 `LongArray(64)`（512 字节）。
 */
object VoxelBitMath {

    const val GRID_SIZE = 16
    const val VOXEL_COUNT = GRID_SIZE * GRID_SIZE * GRID_SIZE // 4096
    const val WORD_COUNT = VOXEL_COUNT / 64 // 64
    const val VOXEL_SIZE = 1.0 / GRID_SIZE // 0.0625
    const val VOXEL_SIZE_F = 1.0f / GRID_SIZE

    /** 完整方块的只读实心掩码单例（全部 4096 位为 1）。 */
    @JvmField
    val FULL_BLOCK_MASK: LongArray = LongArray(WORD_COUNT).also { java.util.Arrays.fill(it, -1L) }

    /** 空掩码单例（全部 4096 位为 0）。 */
    @JvmField
    val EMPTY_MASK: LongArray = LongArray(WORD_COUNT)

    @JvmStatic
    fun index(lx: Int, ly: Int, lz: Int): Int = lx + (ly shl 4) + (lz shl 8)

    @JvmStatic
    fun isInside(coord: Int): Boolean = coord in 0 until GRID_SIZE

    @JvmStatic
    fun isBitSet(mask: LongArray?, index: Int): Boolean {
        if (mask == null) return false
        val word = index ushr 6
        if (word >= mask.size) return false
        return (mask[word] and (1L shl (index and 63))) != 0L
    }

    @JvmStatic
    fun isBitSet(mask: LongArray?, lx: Int, ly: Int, lz: Int): Boolean {
        if (!isInside(lx) || !isInside(ly) || !isInside(lz)) return false
        return isBitSet(mask, index(lx, ly, lz))
    }

    @JvmStatic
    fun setBit(mask: LongArray, index: Int) {
        val word = index ushr 6
        mask[word] = mask[word] or (1L shl (index and 63))
    }

    @JvmStatic
    fun setBit(mask: LongArray, lx: Int, ly: Int, lz: Int) {
        setBit(mask, index(lx, ly, lz))
    }

    /** 将方块的一组 AABB 栅格化到 16×16×16 实心掩码。 */
    @JvmStatic
    fun rasterizeAabbs(aabbs: List<AABB>): LongArray {
        if (aabbs.isEmpty()) return EMPTY_MASK
        val mask = LongArray(WORD_COUNT)
        var filled = 0
        for (box in aabbs) {
            val minX = rasterBound(box.minX)
            val maxX = rasterBound(box.maxX)
            val minY = rasterBound(box.minY)
            val maxY = rasterBound(box.maxY)
            val minZ = rasterBound(box.minZ)
            val maxZ = rasterBound(box.maxZ)
            if (minX >= maxX || minY >= maxY || minZ >= maxZ) continue
            for (z in minZ until maxZ) {
                for (y in minY until maxY) {
                    val base = (y shl 4) + (z shl 8)
                    for (x in minX until maxX) {
                        val idx = base + x
                        val w = idx ushr 6
                        val bit = 1L shl (idx and 63)
                        if ((mask[w] and bit) == 0L) {
                            mask[w] = mask[w] or bit
                            filled++
                        }
                    }
                }
            }
        }
        return when (filled) {
            0 -> EMPTY_MASK
            VOXEL_COUNT -> FULL_BLOCK_MASK
            else -> mask
        }
    }

    private fun rasterBound(coord: Double): Int {
        return ceil(coord * GRID_SIZE - 0.5).toInt().coerceIn(0, GRID_SIZE)
    }

    /** 统计掩码中置 1 的总位数。 */
    @JvmStatic
    fun countBits(mask: LongArray): Int {
        var total = 0
        for (word in mask) {
            total += java.lang.Long.bitCount(word)
        }
        return total
    }

    /** 统计 `originalSolid & ~holes` 的剩余实心体素数。 */
    @JvmStatic
    fun countRemainingSolid(originalSolid: LongArray, holes: LongArray?): Int {
        if (holes == null) return countBits(originalSolid)
        var total = 0
        val limit = minOf(originalSolid.size, holes.size)
        for (w in 0 until limit) {
            total += java.lang.Long.bitCount(originalSolid[w] and holes[w].inv())
        }
        for (w in limit until originalSolid.size) {
            total += java.lang.Long.bitCount(originalSolid[w])
        }
        return total
    }

    /** 统计 `originalSolid & ~(mainHoles | pendingHoles)` 的剩余实心体素数。 */
    @JvmStatic
    fun countRemainingSolid(originalSolid: LongArray, mainHoles: LongArray?, pendingHoles: LongArray?): Int {
        var total = 0
        for (w in 0 until WORD_COUNT) {
            val solid = originalSolid[w]
            if (solid == 0L) continue
            val m = if (mainHoles != null && w < mainHoles.size) mainHoles[w] else 0L
            val p = if (pendingHoles != null && w < pendingHoles.size) pendingHoles[w] else 0L
            total += java.lang.Long.bitCount(solid and (m or p).inv())
        }
        return total
    }

    /** 判断掩码是否全 0。 */
    @JvmStatic
    fun isAllZero(mask: LongArray?): Boolean {
        if (mask == null) return true
        for (word in mask) {
            if (word != 0L) return false
        }
        return true
    }

    /** 截断尾部全 0 的 long，便于网络与 NBT 紧凑存储。 */
    @JvmStatic
    fun trimTrailingZeros(mask: LongArray): LongArray {
        var lastNonZero = mask.size - 1
        while (lastNonZero >= 0 && mask[lastNonZero] == 0L) {
            lastNonZero--
        }
        if (lastNonZero < 0) return LongArray(0)
        return mask.copyOf(lastNonZero + 1)
    }

    /** 将截断后的掩码展开为标准 64 长度数组。 */
    @JvmStatic
    fun expandToFull(trimmed: LongArray): LongArray {
        val full = LongArray(WORD_COUNT)
        val len = minOf(trimmed.size, WORD_COUNT)
        System.arraycopy(trimmed, 0, full, 0, len)
        return full
    }

    /**
     * 基于世界微体素整数坐标的确定性 3D 哈希噪声，返回范围 `[-1f, 1f]`。
     * 仅依赖世界坐标与种子，跨方块与跨 Section 边界完全连续。
     */
    @JvmStatic
    fun signedNoise(vx: Int, vy: Int, vz: Int, seed: Int): Float {
        var h = seed
        h = h xor (vx * 0x27d4eb2d)
        h = Integer.rotateLeft(h, 13) * 0x165667b1
        h = h xor (vy * 0x85ebca6b.toInt())
        h = Integer.rotateLeft(h, 15) * 0xc2b2ae35.toInt()
        h = h xor (vz * 0x27d4eb2d)
        h = h xor (h ushr 16)
        h *= 0x85ebca6b.toInt()
        h = h xor (h ushr 13)
        h *= 0xc2b2ae35.toInt()
        h = h xor (h ushr 16)
        // 取高 24 位映射到 [-1f, 1f]
        val unit = (h ushr 8) / 8388607.5f - 1.0f
        return unit.coerceIn(-1.0f, 1.0f)
    }

    /**
     * 双频 3D 连续雕刻噪声（零分配），返回范围 `[-1f, 1f]`：
     * - 78% 4-体素（0.25m）三线性平滑值噪声，塑造跨方块边界连续的自然岩石/混凝土碎裂起伏；
     * - 22% 1-体素细粒度毛刺，提供断口粗粝质感且不会在弹坑外围炸出孤立悬空单像素渣。
     */
    @JvmStatic
    fun fractalCarveNoise(vx: Int, vy: Int, vz: Int, seed: Int): Float {
        val cx = vx shr 2
        val cy = vy shr 2
        val cz = vz shr 2
        val fx = ((vx and 3) + 0.5f) * 0.25f
        val fy = ((vy and 3) + 0.5f) * 0.25f
        val fz = ((vz and 3) + 0.5f) * 0.25f
        val ux = fx * fx * (3.0f - 2.0f * fx)
        val uy = fy * fy * (3.0f - 2.0f * fy)
        val uz = fz * fz * (3.0f - 2.0f * fz)

        val c000 = signedNoise(cx, cy, cz, seed)
        val c100 = signedNoise(cx + 1, cy, cz, seed)
        val c010 = signedNoise(cx, cy + 1, cz, seed)
        val c110 = signedNoise(cx + 1, cy + 1, cz, seed)
        val c001 = signedNoise(cx, cy, cz + 1, seed)
        val c101 = signedNoise(cx + 1, cy, cz + 1, seed)
        val c011 = signedNoise(cx, cy + 1, cz + 1, seed)
        val c111 = signedNoise(cx + 1, cy + 1, cz + 1, seed)

        val x00 = c000 + (c100 - c000) * ux
        val x10 = c010 + (c110 - c010) * ux
        val x01 = c001 + (c101 - c001) * ux
        val x11 = c011 + (c111 - c011) * ux
        val y0 = x00 + (x10 - x00) * uy
        val y1 = x01 + (x11 - x01) * uy
        val coarse = y0 + (y1 - y0) * uz

        val fine = signedNoise(vx, vy, vz, seed xor 0x517cc1b7)
        return (coarse * 0.78f + fine * 0.22f).coerceIn(-1.0f, 1.0f)
    }

    /** 将半径（米，范围 `0..32.7675m`）量化为 0.5mm 精度的无符号 16 位短整型，确保双端逐位一致。 */
    @JvmStatic
    fun quantizeRadius(radius: Float): Short {
        if (!radius.isFinite() || radius <= 0f) return 0
        val q = kotlin.math.round(radius * 2000.0f).toInt().coerceIn(0, 65535)
        return q.toShort()
    }

    /** 将 [quantizeRadius] 编码的 16 位定点数还原为米。 */
    @JvmStatic
    fun dequantizeRadius(encoded: Short): Float {
        return (encoded.toInt() and 0xFFFF) * 0.0005f
    }

    /**
     * 将 64-long 微体素掩码按 0 游程 + 任意重复字游程 + 字面量压缩写入缓冲（适合区块初次加载快照同步）。
     * 空掩码仅占 1 字节；常见弹孔与切面通常压至 20～180 字节。
     */
    @JvmStatic
    fun writeCompactMask(buf: net.minecraft.network.FriendlyByteBuf, mask: LongArray) {
        val trimmed = trimTrailingZeros(mask)
        if (trimmed.isEmpty()) {
            buf.writeByte(0)
            return
        }
        // header byte: high 2 bits = tag (0=结束, 1=全0游程, 2=相同字重复游程[后跟1个long], 3=字面量段), low 6 bits = count (1..63)
        var i = 0
        val n = trimmed.size
        while (i < n) {
            val v = trimmed[i]
            if (v == 0L) {
                var run = 1
                while (i + run < n && run < 63 && trimmed[i + run] == 0L) run++
                buf.writeByte((1 shl 6) or run)
                i += run
            } else {
                var sameRun = 1
                while (i + sameRun < n && sameRun < 63 && trimmed[i + sameRun] == v) sameRun++
                if (sameRun >= 2) {
                    buf.writeByte((2 shl 6) or sameRun)
                    buf.writeLong(v)
                    i += sameRun
                } else {
                    var litRun = 1
                    while (i + litRun < n && litRun < 63) {
                        val cur = trimmed[i + litRun]
                        if (cur == 0L) break
                        if (i + litRun + 1 < n && trimmed[i + litRun + 1] == cur) break
                        litRun++
                    }
                    buf.writeByte((3 shl 6) or litRun)
                    for (k in 0 until litRun) {
                        buf.writeLong(trimmed[i + k])
                    }
                    i += litRun
                }
            }
        }
        buf.writeByte(0)
    }

    /** 读取 [writeCompactMask] 编码的微体素掩码（空掩码返回长度 0 数组，非空返回 64-long 全长数组）。 */
    @JvmStatic
    fun readCompactMask(buf: net.minecraft.network.FriendlyByteBuf): LongArray {
        val firstHeader = buf.readUnsignedByte().toInt()
        if (firstHeader == 0) return LongArray(0)
        val out = LongArray(WORD_COUNT)
        var pos = 0
        var header = firstHeader
        while (header != 0) {
            val tag = (header ushr 6) and 3
            val count = header and 63
            when (tag) {
                1 -> pos = minOf(WORD_COUNT, pos + count)
                2 -> {
                    val word = buf.readLong()
                    val end = minOf(WORD_COUNT, pos + count)
                    while (pos < end) out[pos++] = word
                }
                3 -> {
                    for (k in 0 until count) {
                        val word = buf.readLong()
                        if (pos < WORD_COUNT) out[pos++] = word
                    }
                }
            }
            header = buf.readUnsignedByte().toInt()
        }
        return out
    }
}
