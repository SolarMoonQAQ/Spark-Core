package cn.solarmoon.spark_core.physics.terrain.voxel

/**
 * 16×16×16 单方块微体素**悬空碎渣与悬针毛刺清理器**（纯 64-bit 位并行，无内层 4096 循环）。
 *
 * 两阶段配合：
 * 1. **悬针/孤点修剪（1 轮）**：利用 6 方向位并行半加器筛出 6-邻域实心数 `>= 2` 的体素
 *    （同时计入外部邻块贴合面的实心支撑，确保紧贴墙面的 1 体素薄壳与半砖/薄片边角不会被误删）；
 * 2. **支撑面 6-邻域 Flood-Fill**：
 *    - 若周围 6 个邻块中至少有一侧存在实心方块，以贴合邻块实心面的剩余体素为锚点，
 *      执行位并行 6-邻域膨胀直到收敛，剪除一切未连至支撑面的悬空浮岛；
 *    - 若 6 面邻块全为空气（MC 浮空单块），保留最大 6-连通分量并剪除分离出的零星浮渣。
 */
object VoxelFloatingPruner {

    private const val WORDS = VoxelBitMath.WORD_COUNT // 64
    private const val MASK_X0 = 0x0001_0001_0001_0001L
    private const val MASK_X15 = -9223231297218904064L // 0x8000_8000_8000_8000uL
    private const val NOT_X0 = -0x0001_0001_0001_0002L // MASK_X0.inv()
    private const val NOT_X15 = 0x7FFF_7FFF_7FFF_7FFFL // MASK_X15.inv()
    private const val ROW0_MASK = 0x0000_0000_0000_FFFFL
    private const val ROW3_MASK = -281474976710656L // 0xFFFF_0000_0000_0000uL

    /**
     * 邻块支撑查询接口（索引顺序：0=-X, 1=+X, 2=-Y, 3=+Y, 4=-Z, 5=+Z）。
     * - 返回 `null` 表示该方向邻块为空气/无碰撞体；
     * - 返回 [VoxelBitMath.FULL_BLOCK_MASK] 表示完整未损实心块（走 O(1) 快路径）；
     * - 返回自定义 64-long 剩余实心掩码（`orig & ~holes`）表示已受损或非满块邻块。
     */
    fun interface NeighborSupportProvider {
        fun getNeighborRemainingSolid(dirIndex: Int): LongArray?
    }

    /**
     * 对单个方块计算需要剪除的悬针与悬空浮岛位图。
     *
     * @param originalSolid 该方块原始实心掩码（64-long）
     * @param currentHoles  当前已有空洞掩码（64-long）
     * @param neighbors     6 个邻块的剩余实心支撑查询
     * @return 新剪除的微体素掩码（可直接 OR 进 `holes`），若无任何悬空/悬针则返回 `null`
     */
    @JvmStatic
    fun computePruneDelta(
        originalSolid: LongArray,
        currentHoles: LongArray,
        neighbors: NeighborSupportProvider
    ): LongArray? {
        val remaining = LongArray(WORDS)
        var initialRemCount = 0
        for (w in 0 until WORDS) {
            val r = originalSolid[w] and currentHoles[w].inv()
            remaining[w] = r
            if (r != 0L) initialRemCount += java.lang.Long.bitCount(r)
        }
        if (initialRemCount == 0) return null

        // 收集 6 个方向的外部邻块贴合面支撑掩码（映射到本方块对应边界层）
        val extXm = LongArray(WORDS)
        val extXp = LongArray(WORDS)
        val extYm = LongArray(WORDS)
        val extYp = LongArray(WORDS)
        val extZm = LongArray(WORDS)
        val extZp = LongArray(WORDS)
        var hasAnyNeighborBlock = false

        neighbors.getNeighborRemainingSolid(0)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (w in 0 until WORDS) extXm[w] = MASK_X0
            } else {
                for (w in 0 until WORDS) extXm[w] = (n[w] ushr 15) and MASK_X0
            }
        }
        neighbors.getNeighborRemainingSolid(1)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (w in 0 until WORDS) extXp[w] = MASK_X15
            } else {
                for (w in 0 until WORDS) extXp[w] = (n[w] and MASK_X0) shl 15
            }
        }
        neighbors.getNeighborRemainingSolid(2)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (lz in 0 until 16) extYm[lz shl 2] = ROW0_MASK
            } else {
                for (lz in 0 until 16) {
                    val base = lz shl 2
                    extYm[base] = n[base + 3] ushr 48
                }
            }
        }
        neighbors.getNeighborRemainingSolid(3)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (lz in 0 until 16) extYp[(lz shl 2) + 3] = ROW3_MASK
            } else {
                for (lz in 0 until 16) {
                    val base = lz shl 2
                    extYp[base + 3] = (n[base] and ROW0_MASK) shl 48
                }
            }
        }
        neighbors.getNeighborRemainingSolid(4)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (yg in 0 until 4) extZm[yg] = -1L
            } else {
                for (yg in 0 until 4) extZm[yg] = n[60 + yg]
            }
        }
        neighbors.getNeighborRemainingSolid(5)?.let { n ->
            hasAnyNeighborBlock = true
            if (n === VoxelBitMath.FULL_BLOCK_MASK) {
                for (yg in 0 until 4) extZp[60 + yg] = -1L
            } else {
                for (yg in 0 until 4) extZp[60 + yg] = n[yg]
            }
        }

        // ===== 阶段 1：1 轮 6-邻域悬针/孤点修剪（保留邻域数 >= 2 的体素） =====
        val afterNeedle = LongArray(WORDS)
        for (w in 0 until WORDS) {
            val v = remaining[w]
            if (v == 0L) continue
            val yGroup = w and 3
            val lz = w ushr 2

            val a = ((v shl 1) and NOT_X0) or extXm[w]
            val b = ((v ushr 1) and NOT_X15) or extXp[w]
            val c = (v shl 16) or (if (yGroup > 0) remaining[w - 1] ushr 48 else extYm[w])
            val d = (v ushr 16) or (if (yGroup < 3) remaining[w + 1] shl 48 else extYp[w])
            val e = if (lz > 0) remaining[w - 4] else extZm[w]
            val f = if (lz < 15) remaining[w + 4] else extZp[w]

            // 位并行计算“6 个邻位中至少有 2 位为 1”
            var one = a
            var two = 0L
            two = two or (one and b); one = one or b
            two = two or (one and c); one = one or c
            two = two or (one and d); one = one or d
            two = two or (one and e); one = one or e
            two = two or (one and f)

            afterNeedle[w] = v and two
        }

        // ===== 阶段 2：位并行 6-邻域连通性 Flood-Fill =====
        val kept = LongArray(WORDS)
        if (hasAnyNeighborBlock) {
            // 有支撑邻块：从紧贴邻块实心面的剩余体素作为锚点向内膨胀
            var anyAnchor = false
            for (w in 0 until WORDS) {
                val anchor = afterNeedle[w] and (extXm[w] or extXp[w] or extYm[w] or extYp[w] or extZm[w] or extZp[w])
                kept[w] = anchor
                if (anchor != 0L) anyAnchor = true
            }
            if (anyAnchor) {
                floodFill6(kept, afterNeedle)
            }
        } else {
            // 6 面皆为空气（MC 浮空单块）：保留最大 6-连通分量，剔除分离的小碎渣
            keepLargestComponent6(afterNeedle, kept)
        }

        // 汇总本轮被剪除的体素（remaining & ~kept）
        var delta: LongArray? = null
        for (w in 0 until WORDS) {
            val removed = remaining[w] and kept[w].inv()
            if (removed != 0L) {
                if (delta == null) delta = LongArray(WORDS)
                delta[w] = removed
            }
        }
        return delta
    }

    /** 位并行 6-邻域就地膨胀：`reached` 在 `domain` 内向外扩张直至完全收敛。 */
    private fun floodFill6(reached: LongArray, domain: LongArray) {
        while (true) {
            var changed = false
            // 正向扫描（+X / +Y / +Z 方向传播在同一轮中可连续推进多步，显著减少迭代次数）
            for (w in 0 until WORDS) {
                val dom = domain[w]
                if (dom == 0L) continue
                val cur = reached[w]
                if (cur == dom) continue
                val yGroup = w and 3
                val lz = w ushr 2

                var expanded = cur
                expanded = expanded or ((cur shl 1) and NOT_X0)
                expanded = expanded or ((cur ushr 1) and NOT_X15)
                expanded = expanded or (cur shl 16)
                expanded = expanded or (cur ushr 16)
                if (yGroup > 0) expanded = expanded or (reached[w - 1] ushr 48)
                if (yGroup < 3) expanded = expanded or (reached[w + 1] shl 48)
                if (lz > 0) expanded = expanded or reached[w - 4]
                if (lz < 15) expanded = expanded or reached[w + 4]

                val next = expanded and dom
                if (next != cur) {
                    reached[w] = next
                    changed = true
                }
            }
            if (!changed) break
            changed = false
            // 反向扫描（-X / -Y / -Z 方向传播在同一轮中可连续推进，典型 2~4 轮即全局收敛）
            for (w in WORDS - 1 downTo 0) {
                val dom = domain[w]
                if (dom == 0L) continue
                val cur = reached[w]
                if (cur == dom) continue
                val yGroup = w and 3
                val lz = w ushr 2

                var expanded = cur
                expanded = expanded or ((cur shl 1) and NOT_X0)
                expanded = expanded or ((cur ushr 1) and NOT_X15)
                expanded = expanded or (cur shl 16)
                expanded = expanded or (cur ushr 16)
                if (yGroup > 0) expanded = expanded or (reached[w - 1] ushr 48)
                if (yGroup < 3) expanded = expanded or (reached[w + 1] shl 48)
                if (lz > 0) expanded = expanded or reached[w - 4]
                if (lz < 15) expanded = expanded or reached[w + 4]

                val next = expanded and dom
                if (next != cur) {
                    reached[w] = next
                    changed = true
                }
            }
            if (!changed) break
        }
    }

    /** 6 面无支撑邻块时，在 `domain` 中找出体积最大的 6-连通分量写入 `outBest`。 */
    private fun keepLargestComponent6(domain: LongArray, outBest: LongArray) {
        val unvisited = domain.clone()
        val comp = LongArray(WORDS)
        var bestCount = 0

        while (true) {
            var seedWord = -1
            var seedBit = 0L
            for (w in 0 until WORDS) {
                val u = unvisited[w]
                if (u != 0L) {
                    seedWord = w
                    seedBit = u and -u // 取最低置位
                    break
                }
            }
            if (seedWord < 0) break

            comp.fill(0L)
            comp[seedWord] = seedBit
            floodFill6(comp, unvisited)

            var count = 0
            for (w in 0 until WORDS) {
                val c = comp[w]
                if (c != 0L) {
                    count += java.lang.Long.bitCount(c)
                    unvisited[w] = unvisited[w] and c.inv()
                }
            }
            if (count > bestCount) {
                bestCount = count
                System.arraycopy(comp, 0, outBest, 0, WORDS)
            }
        }
    }
}
