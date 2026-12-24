package cn.solarmoon.spark_core.physics.terrain.voxel.client

import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile
import cn.solarmoon.spark_core.physics.terrain.SectionSnapshot
import cn.solarmoon.spark_core.physics.terrain.voxel.LevelVoxelDamageManager
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelDamagePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelOpsPayload
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBitMath
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelCarveMath
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelDamageSettings
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelFloatingPruner
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSolidMaskCache
import net.minecraft.world.phys.Vec3
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.level.Level
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.level.LevelEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 客户端微体素损伤状态表与节流重烘焙调度器。
 *
 * - 渲染线程（主线程）写入，区块网格工作线程并发只读；
 * - 维护 `affectedSectionCounts`（含跨 Section 边界的 6 邻接段计数），使无损 Section 在
 *   `VoxelDamageBakedModel.getModelData` 中 O(1) 快速跳过；
 * - 收到网络包后按 Section 合并节流触发 `setBlocksDirty`，防止连射/爆炸每帧反复重烘焙。
 */
object ClientVoxelDamage : LevelVoxelDamageManager.ClientVoxelQueryBridge {

    class ClientBlockDamage(
        val holes: LongArray,
        val version: Int
    )

    /** `SectionPos.asLong()` → (`localIdx (0..4095)` → [ClientBlockDamage]) */
    private val sections = ConcurrentHashMap<Long, ConcurrentHashMap<Int, ClientBlockDamage>>()

    /** `SectionPos.asLong()` → 影响该 Section 的受损块计数（含相邻 Section 边界块） */
    private val affectedSectionCounts = ConcurrentHashMap<Long, Int>()

    /** 待节流重烘焙的 SectionPos 集合（仅客户端主线程访问） */
    private val pendingDirtySections = LongOpenHashSet()

    private val versionCounter = AtomicInteger(1)
    private var tickCounter = 0

    private val DIRECTIONS = Direction.entries.toTypedArray()
    private val PRUNE_DX = intArrayOf(-1, 1, 0, 0, 0, 0)
    private val PRUNE_DY = intArrayOf(0, 0, -1, 1, 0, 0)
    private val PRUNE_DZ = intArrayOf(0, 0, 0, 0, -1, 1)

    fun init() {
        SectionVoxelDamagePayload.clientHandler = ::receive
        SectionVoxelOpsPayload.clientHandler = ::receiveOps
        LevelVoxelDamageManager.clientQueryBridge = this
    }

    /** 供区块网格工作线程 O(1) 快速判空。 */
    fun affectsSection(pos: BlockPos): Boolean {
        return !affectedSectionCounts.isEmpty() && affectedSectionCounts.containsKey(SectionPos.asLong(pos))
    }

    fun get(pos: BlockPos): ClientBlockDamage? {
        val secMap = sections[SectionPos.asLong(pos)] ?: return null
        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        return secMap[localIdx]
    }

    override fun hasAnyDamage(level: Level): Boolean = !affectedSectionCounts.isEmpty()

    override fun hasDamage(level: Level, pos: BlockPos): Boolean = get(pos) != null

    override fun getHoleMask(level: Level, bx: Int, by: Int, bz: Int): LongArray? {
        val secLong = SectionPos.asLong(bx shr 4, by shr 4, bz shr 4)
        val secMap = sections[secLong] ?: return null
        val localIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
        return secMap[localIdx]?.holes
    }

    /** 接收服务端按 Section 批量同步的微体素损伤包（客户端主线程）。 */
    fun receive(payload: SectionVoxelDamagePayload) {
        val mc = Minecraft.getInstance()
        if (mc.level == null) return

        val secPos = payload.sectionPos
        val secLong = secPos.asLong()
        val baseX = secPos.minBlockX()
        val baseY = secPos.minBlockY()
        val baseZ = secPos.minBlockZ()
        val mutablePos = BlockPos.MutableBlockPos()

        for (entry in payload.entries) {
            val localIdx = entry.localIndex.toInt() and 0xFFF
            val lx = localIdx and 15
            val ly = (localIdx ushr 4) and 15
            val lz = (localIdx ushr 8) and 15
            mutablePos.set(baseX + lx, baseY + ly, baseZ + lz)

            if (entry.trimmedMask.isEmpty()) {
                val secMap = sections[secLong]
                if (secMap != null && secMap.remove(localIdx) != null) {
                    adjustAffectedSections(mutablePos, -1)
                    if (secMap.isEmpty()) {
                        sections.remove(secLong, secMap)
                    }
                    markSectionDirtyForRebuild(secLong, mutablePos)
                }
            } else {
                val fullMask = VoxelBitMath.expandToFull(entry.trimmedMask)
                val secMap = sections.computeIfAbsent(secLong) { ConcurrentHashMap() }
                val newDamage = ClientBlockDamage(fullMask, versionCounter.getAndIncrement())
                val old = secMap.put(localIdx, newDamage)
                if (old == null) {
                    adjustAffectedSections(mutablePos, +1)
                }
                markSectionDirtyForRebuild(secLong, mutablePos)
            }
        }
    }

    /** 接收服务端按 Section 下发的确定性雕刻原语包，在本地按完全相同的 [VoxelCarveMath] 回放（客户端主线程）。 */
    fun receiveOps(payload: SectionVoxelOpsPayload) {
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return

        val secPos = payload.sectionPos
        val secLong = secPos.asLong()
        val baseX = secPos.minBlockX()
        val baseY = secPos.minBlockY()
        val baseZ = secPos.minBlockZ()
        val mutablePos = BlockPos.MutableBlockPos()

        for (op in payload.ops) {
            when (op) {
                is SectionVoxelOpsPayload.Op.ClearBlocks -> {
                    val secMap = sections[secLong] ?: continue
                    for (rawIdx in op.localIndices) {
                        val localIdx = rawIdx.toInt() and 0xFFF
                        if (secMap.remove(localIdx) != null) {
                            mutablePos.set(
                                baseX + (localIdx and 15),
                                baseY + ((localIdx ushr 4) and 15),
                                baseZ + ((localIdx ushr 8) and 15)
                            )
                            adjustAffectedSections(mutablePos, -1)
                            markSectionDirtyForRebuild(secLong, mutablePos)
                        }
                    }
                    if (secMap.isEmpty()) {
                        sections.remove(secLong, secMap)
                    }
                }

                is SectionVoxelOpsPayload.Op.PerBlockSphere -> {
                    val origin = Vec3(op.originX, op.originY, op.originZ)
                    val profile = VoxelCarveProfile.rough(op.roughness, op.seed)
                    val n = minOf(op.localIndices.size, op.quantizedRadii.size)
                    val carvedLocalIndices = ArrayList<Int>(n)
                    for (i in 0 until n) {
                        val localIdx = op.localIndices[i].toInt() and 0xFFF
                        val radius = VoxelBitMath.dequantizeRadius(op.quantizedRadii[i])
                        if (radius <= 0f) continue
                        mutablePos.set(
                            baseX + (localIdx and 15),
                            baseY + ((localIdx ushr 4) and 15),
                            baseZ + ((localIdx ushr 8) and 15)
                        )
                        val state = level.getBlockState(mutablePos)
                        if (state.isAir) continue
                        val solidEntry = VoxelSolidMaskCache.get(state)
                        if (solidEntry.solidCount <= 0) continue
                        val existing = sections[secLong]?.get(localIdx)
                        val delta = VoxelCarveMath.computeSphereDelta(
                            mutablePos, solidEntry.mask, existing?.holes, null, origin, radius, profile
                        ) ?: continue
                        applyClientDelta(secLong, localIdx, mutablePos, existing, delta)
                        carvedLocalIndices.add(localIdx)
                    }
                    pruneClientBatch(level, secLong, baseX, baseY, baseZ, carvedLocalIndices, mutablePos)
                }

                is SectionVoxelOpsPayload.Op.ConeCarve -> {
                    val start = Vec3(op.startX, op.startY, op.startZ)
                    val end = Vec3(op.endX, op.endY, op.endZ)
                    val profile = VoxelCarveProfile.rough(op.roughness, op.seed)
                    val carvedLocalIndices = ArrayList<Int>(op.localIndices.size)
                    for (rawIdx in op.localIndices) {
                        val localIdx = rawIdx.toInt() and 0xFFF
                        mutablePos.set(
                            baseX + (localIdx and 15),
                            baseY + ((localIdx ushr 4) and 15),
                            baseZ + ((localIdx ushr 8) and 15)
                        )
                        val state = level.getBlockState(mutablePos)
                        if (state.isAir) continue
                        val solidEntry = VoxelSolidMaskCache.get(state)
                        if (solidEntry.solidCount <= 0) continue
                        val existing = sections[secLong]?.get(localIdx)
                        val delta = VoxelCarveMath.computeConeDelta(
                            mutablePos, solidEntry.mask, existing?.holes, null,
                            start, end, op.startRadius, op.endRadius, profile
                        ) ?: continue
                        applyClientDelta(secLong, localIdx, mutablePos, existing, delta)
                        carvedLocalIndices.add(localIdx)
                    }
                    pruneClientBatch(level, secLong, baseX, baseY, baseZ, carvedLocalIndices, mutablePos)
                }
            }
        }
    }

    /** 与服务端保持同一顺序的悬针修剪 + 支撑面 Flood-Fill（保证确定性原语回放双端一致）。 */
    private fun pruneClientBatch(
        level: Level,
        secLong: Long,
        baseX: Int,
        baseY: Int,
        baseZ: Int,
        localIndices: List<Int>,
        mutablePos: BlockPos.MutableBlockPos
    ) {
        if (localIndices.isEmpty()) return
        val neighborCursor = BlockPos.MutableBlockPos()
        for (localIdx in localIndices) {
            val existing = sections[secLong]?.get(localIdx) ?: continue
            val bx = baseX + (localIdx and 15)
            val by = baseY + ((localIdx ushr 4) and 15)
            val bz = baseZ + ((localIdx ushr 8) and 15)
            mutablePos.set(bx, by, bz)
            val state = level.getBlockState(mutablePos)
            if (state.isAir) continue
            val solidEntry = VoxelSolidMaskCache.get(state)
            if (solidEntry.solidCount <= 0) continue

            val pruneDelta = VoxelFloatingPruner.computePruneDelta(
                solidEntry.mask,
                existing.holes
            ) { dirIdx ->
                getClientNeighborRemainingSolid(
                    level,
                    bx + PRUNE_DX[dirIdx],
                    by + PRUNE_DY[dirIdx],
                    bz + PRUNE_DZ[dirIdx],
                    neighborCursor
                )
            } ?: continue
            applyClientDelta(secLong, localIdx, mutablePos, existing, pruneDelta)
        }
    }

    private fun getClientNeighborRemainingSolid(
        level: Level,
        nx: Int,
        ny: Int,
        nz: Int,
        cursor: BlockPos.MutableBlockPos
    ): LongArray? {
        cursor.set(nx, ny, nz)
        val state = level.getBlockState(cursor)
        if (state.isAir) return null
        val solidEntry = VoxelSolidMaskCache.get(state)
        if (solidEntry.solidCount <= 0) return null
        val holes = getHoleMask(level, nx, ny, nz)
        if (holes == null) {
            return if (solidEntry.isFullCube) VoxelBitMath.FULL_BLOCK_MASK else solidEntry.mask
        }
        val orig = solidEntry.mask
        val rem = LongArray(VoxelBitMath.WORD_COUNT)
        var any = false
        for (w in 0 until VoxelBitMath.WORD_COUNT) {
            val v = orig[w] and holes[w].inv()
            rem[w] = v
            if (v != 0L) any = true
        }
        return if (any) rem else null
    }

    private fun applyClientDelta(
        secLong: Long,
        localIdx: Int,
        pos: BlockPos,
        existing: ClientBlockDamage?,
        delta: LongArray
    ) {
        val merged = if (existing != null) existing.holes.clone() else LongArray(VoxelBitMath.WORD_COUNT)
        for (w in 0 until VoxelBitMath.WORD_COUNT) {
            merged[w] = merged[w] or delta[w]
        }
        val secMap = sections.computeIfAbsent(secLong) { ConcurrentHashMap() }
        val newDamage = ClientBlockDamage(merged, versionCounter.getAndIncrement())
        val prev = secMap.put(localIdx, newDamage)
        if (prev == null) {
            adjustAffectedSections(pos, +1)
        }
        markSectionDirtyForRebuild(secLong, pos)
    }

    @SubscribeEvent
    fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        if (pendingDirtySections.isEmpty()) return
        tickCounter++
        val interval = VoxelDamageSettings.clientRebuildIntervalTicks().coerceAtLeast(1)
        if (tickCounter % interval != 0) return

        val mc = Minecraft.getInstance()
        val renderer = mc.levelRenderer
        if (mc.level == null) {
            pendingDirtySections.clear()
            return
        }

        val it = pendingDirtySections.iterator()
        while (it.hasNext()) {
            val secPos = SectionPos.of(it.nextLong())
            val minX = secPos.minBlockX()
            val minY = secPos.minBlockY()
            val minZ = secPos.minBlockZ()
            renderer.setBlocksDirty(minX - 1, minY - 1, minZ - 1, minX + 16, minY + 16, minZ + 16)
        }
        pendingDirtySections.clear()
    }

    @SubscribeEvent
    fun onChunkUnload(event: ChunkEvent.Unload) {
        if (!event.level.isClientSide) return
        val chunkPos = event.chunk.pos
        val minSec = event.level.minSection
        val maxSec = event.level.maxSection
        val mutablePos = BlockPos.MutableBlockPos()
        for (sy in minSec until maxSec) {
            val secLong = SectionPos.asLong(chunkPos.x, sy, chunkPos.z)
            val removed = sections.remove(secLong) ?: continue
            val baseX = chunkPos.minBlockX
            val baseY = sy shl 4
            val baseZ = chunkPos.minBlockZ
            for (localIdx in removed.keys) {
                mutablePos.set(baseX + (localIdx and 15), baseY + ((localIdx ushr 4) and 15), baseZ + ((localIdx ushr 8) and 15))
                adjustAffectedSections(mutablePos, -1)
            }
            pendingDirtySections.remove(secLong)
        }
    }

    @SubscribeEvent
    fun onLevelUnload(event: LevelEvent.Unload) {
        if (!event.level.isClientSide) return
        sections.clear()
        affectedSectionCounts.clear()
        pendingDirtySections.clear()
        VoxelDamageMeshBuilder.clearCache()
    }

    private fun markSectionDirtyForRebuild(centerSecLong: Long, pos: BlockPos) {
        pendingDirtySections.add(centerSecLong)
        // 若受损块位于 Section 边缘，相邻 Section 的邻面补绘也需要刷新
        val lx = pos.x and 15
        val ly = pos.y and 15
        val lz = pos.z and 15
        if (lx == 0) pendingDirtySections.add(SectionPos.asLong(pos.x - 1 shr 4, pos.y shr 4, pos.z shr 4))
        if (lx == 15) pendingDirtySections.add(SectionPos.asLong(pos.x + 1 shr 4, pos.y shr 4, pos.z shr 4))
        if (ly == 0) pendingDirtySections.add(SectionPos.asLong(pos.x shr 4, pos.y - 1 shr 4, pos.z shr 4))
        if (ly == 15) pendingDirtySections.add(SectionPos.asLong(pos.x shr 4, pos.y + 1 shr 4, pos.z shr 4))
        if (lz == 0) pendingDirtySections.add(SectionPos.asLong(pos.x shr 4, pos.y shr 4, pos.z - 1 shr 4))
        if (lz == 15) pendingDirtySections.add(SectionPos.asLong(pos.x shr 4, pos.y shr 4, pos.z + 1 shr 4))
    }

    private fun adjustAffectedSections(pos: BlockPos, delta: Int) {
        val center = SectionPos.asLong(pos)
        addSectionCount(center, delta)
        for (dir in DIRECTIONS) {
            val adj = SectionPos.asLong(
                (pos.x + dir.stepX) shr 4,
                (pos.y + dir.stepY) shr 4,
                (pos.z + dir.stepZ) shr 4
            )
            if (adj != center) {
                addSectionCount(adj, delta)
            }
        }
    }

    private fun addSectionCount(sectionLong: Long, delta: Int) {
        affectedSectionCounts.compute(sectionLong) { _, old ->
            val next = (old ?: 0) + delta
            if (next <= 0) null else next
        }
    }
}
