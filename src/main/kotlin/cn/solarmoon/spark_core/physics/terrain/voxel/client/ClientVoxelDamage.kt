package cn.solarmoon.spark_core.physics.terrain.voxel.client

import cn.solarmoon.spark_core.api.SparkLevel
import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile
import cn.solarmoon.spark_core.physics.terrain.SectionSnapshot
import cn.solarmoon.spark_core.physics.terrain.voxel.LevelVoxelDamageManager
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelDamagePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelOpsPayload
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBitMath
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelCarveMath
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelDamageSettings
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelFloatingPruner
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelHalfCollision
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSolidMaskCache
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.core.particles.BlockParticleOption
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.sounds.SoundSource
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.client.event.ClientTickEvent
import net.neoforged.neoforge.event.level.ChunkEvent
import net.neoforged.neoforge.event.level.LevelEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 客户端微体素损伤状态表、节流重烘焙调度器与本地碎屑/音效反馈器。
 *
 * - 渲染线程（主线程）写入，区块网格工作线程并发只读；
 * - 维护 `affectedSectionCounts`（含跨 Section 边界的 6 邻接段计数），使无损 Section 在
 *   `VoxelDamageBakedModel.getModelData` 中 O(1) 快速跳过；
 * - 缓存与服务端确定性一致的 8-bit `effectiveHalfMask`，使客户端实体移动与服务端无拉扯；
 * - 仅在收到实时雕刻原语（`receiveOps`）时在预算上限内生成原方块碎屑粒子与材质音效，区块加载快照不触发；
 * - 收到网络包后按 Section 合并节流触发 `setBlocksDirty`，防止连射/爆炸每帧反复重烘焙。
 */
object ClientVoxelDamage : LevelVoxelDamageManager.ClientVoxelQueryBridge {

    class ClientBlockDamage(
        val holes: LongArray,
        val version: Int,
        val effectiveHalfMask: Int
    )

    private const val MAX_DEBRIS_PARTICLES_PER_TICK = 28
    private const val MAX_SOUNDS_PER_WINDOW = 2
    private const val SOUND_WINDOW_TICKS = 2
    private const val FX_MAX_DIST_SQR = 48.0 * 48.0

    /** `SectionPos.asLong()` → (`localIdx (0..4095)` → [ClientBlockDamage]) */
    private val sections = ConcurrentHashMap<Long, ConcurrentHashMap<Int, ClientBlockDamage>>()

    /** `SectionPos.asLong()` → 影响该 Section 的受损块计数（含相邻 Section 边界块） */
    private val affectedSectionCounts = ConcurrentHashMap<Long, Int>()

    /** 待节流重烘焙的 SectionPos 集合（仅客户端主线程访问） */
    private val pendingDirtySections = LongOpenHashSet()

    private val versionCounter = AtomicInteger(1)
    private var tickCounter = 0
    private var debrisParticlesThisTick = 0
    private var soundsInWindow = 0
    private var soundWindowTick = -100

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

    override fun getEffectiveHalfMask(level: Level, bx: Int, by: Int, bz: Int): Int {
        val secLong = SectionPos.asLong(bx shr 4, by shr 4, bz shr 4)
        val secMap = sections[secLong] ?: return VoxelHalfCollision.UNCHANGED
        val localIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
        return secMap[localIdx]?.effectiveHalfMask ?: VoxelHalfCollision.UNCHANGED
    }

    override fun buildSectionCollisionHalfMasks(sectionPos: SectionPos): Int2IntOpenHashMap? {
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null
        val secMap = sections[sectionPos.asLong()] ?: return null
        if (secMap.isEmpty()) return null
        var map: Int2IntOpenHashMap? = null
        for ((localIdx, dmg) in secMap) {
            val mask = dmg.effectiveHalfMask
            if (mask < 0) continue
            if (map == null) map = Int2IntOpenHashMap()
            map.put(localIdx, mask)
        }
        return map
    }

    /** 接收服务端按 Section 批量同步的微体素损伤快照包（区块加载/重连自愈，不播碎屑粒子与音效）。 */
    fun receive(payload: SectionVoxelDamagePayload) {
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return

        val secPos = payload.sectionPos
        val secLong = secPos.asLong()
        val baseX = secPos.minBlockX()
        val baseY = secPos.minBlockY()
        val baseZ = secPos.minBlockZ()
        val mutablePos = BlockPos.MutableBlockPos()
        val halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold()

        for (entry in payload.entries) {
            val localIdx = entry.localIndex.toInt() and 0xFFF
            val lx = localIdx and 15
            val ly = (localIdx ushr 4) and 15
            val lz = (localIdx ushr 8) and 15
            mutablePos.set(baseX + lx, baseY + ly, baseZ + lz)

            if (entry.trimmedMask.isEmpty()) {
                val secMap = sections[secLong]
                val removed = secMap?.remove(localIdx)
                if (removed != null) {
                    adjustAffectedSections(mutablePos, -1)
                    if (secMap.isEmpty()) {
                        sections.remove(secLong, secMap)
                    }
                    markSectionDirtyForRebuild(secLong, mutablePos)
                    if (removed.effectiveHalfMask >= 0) {
                        level.lightEngine.checkBlock(mutablePos.immutable())
                        notifyClientPhysicsCollisionChanged(level, secPos)
                    }
                }
            } else {
                val fullMask = VoxelBitMath.expandToFull(entry.trimmedMask)
                val state = level.getBlockState(mutablePos)
                val effectiveHalf = if (!state.isAir) {
                    VoxelHalfCollision.computeEffectiveHalfMask(VoxelSolidMaskCache.get(state), fullMask, halfThreshold)
                } else {
                    VoxelHalfCollision.UNCHANGED
                }
                val secMap = sections.computeIfAbsent(secLong) { ConcurrentHashMap() }
                val newDamage = ClientBlockDamage(fullMask, versionCounter.getAndIncrement(), effectiveHalf)
                val old = secMap.put(localIdx, newDamage)
                if (old == null) {
                    adjustAffectedSections(mutablePos, +1)
                }
                markSectionDirtyForRebuild(secLong, mutablePos)
                if ((old?.effectiveHalfMask ?: VoxelHalfCollision.UNCHANGED) != effectiveHalf) {
                    level.lightEngine.checkBlock(mutablePos.immutable())
                    notifyClientPhysicsCollisionChanged(level, secPos)
                }
            }
        }
    }

    /** 接收服务端按 Section 下发的确定性雕刻原语包，在本地回放 [VoxelCarveMath] 并触发节流碎屑/音效（客户端主线程）。 */
    fun receiveOps(payload: SectionVoxelOpsPayload) {
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return

        val secPos = payload.sectionPos
        val secLong = secPos.asLong()
        val baseX = secPos.minBlockX()
        val baseY = secPos.minBlockY()
        val baseZ = secPos.minBlockZ()
        val mutablePos = BlockPos.MutableBlockPos()
        val halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold()

        for (op in payload.ops) {
            when (op) {
                is SectionVoxelOpsPayload.Op.ClearBlocks -> {
                    val secMap = sections[secLong] ?: continue
                    var anyCollisionChanged = false
                    for (rawIdx in op.localIndices) {
                        val localIdx = rawIdx.toInt() and 0xFFF
                        val removed = secMap.remove(localIdx)
                        if (removed != null) {
                            mutablePos.set(
                                baseX + (localIdx and 15),
                                baseY + ((localIdx ushr 4) and 15),
                                baseZ + ((localIdx ushr 8) and 15)
                            )
                            adjustAffectedSections(mutablePos, -1)
                            markSectionDirtyForRebuild(secLong, mutablePos)
                            if (removed.effectiveHalfMask >= 0) {
                                level.lightEngine.checkBlock(mutablePos.immutable())
                                anyCollisionChanged = true
                            }
                        }
                    }
                    if (secMap.isEmpty()) {
                        sections.remove(secLong, secMap)
                    }
                    if (anyCollisionChanged) {
                        notifyClientPhysicsCollisionChanged(level, secPos)
                    }
                }

                is SectionVoxelOpsPayload.Op.PerBlockSphere -> {
                    val origin = Vec3(op.originX, op.originY, op.originZ)
                    val profile = VoxelCarveProfile.rough(op.roughness, op.seed)
                    val n = minOf(op.localIndices.size, op.quantizedRadii.size)
                    val carvedLocalIndices = ArrayList<Int>(n)
                    var batchCarved = 0
                    var bestCarved = 0
                    var bestState: BlockState? = null
                    var bestX = 0.0
                    var bestY = 0.0
                    var bestZ = 0.0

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
                        val newlyCarved = VoxelBitMath.countBits(delta)
                        applyClientDelta(secLong, localIdx, mutablePos, solidEntry, existing, delta, halfThreshold)
                        carvedLocalIndices.add(localIdx)

                        if (newlyCarved > 0) {
                            batchCarved += newlyCarved
                            val fxX = op.originX.coerceIn(mutablePos.x.toDouble(), mutablePos.x + 1.0)
                            val fxY = op.originY.coerceIn(mutablePos.y.toDouble(), mutablePos.y + 1.0)
                            val fxZ = op.originZ.coerceIn(mutablePos.z.toDouble(), mutablePos.z + 1.0)
                            spawnDebrisParticles(mc, level, state, fxX, fxY, fxZ, newlyCarved)
                            if (newlyCarved > bestCarved) {
                                bestCarved = newlyCarved
                                bestState = state
                                bestX = fxX
                                bestY = fxY
                                bestZ = fxZ
                            }
                        }
                    }
                    pruneClientBatch(level, secLong, baseX, baseY, baseZ, carvedLocalIndices, mutablePos, halfThreshold)
                    if (bestState != null && batchCarved > 0) {
                        playCarveSound(mc, level, bestState, bestX, bestY, bestZ, batchCarved)
                    }
                }

                is SectionVoxelOpsPayload.Op.ConeCarve -> {
                    val start = Vec3(op.startX, op.startY, op.startZ)
                    val end = Vec3(op.endX, op.endY, op.endZ)
                    val midX = (op.startX + op.endX) * 0.5
                    val midY = (op.startY + op.endY) * 0.5
                    val midZ = (op.startZ + op.endZ) * 0.5
                    val profile = VoxelCarveProfile.rough(op.roughness, op.seed)
                    val carvedLocalIndices = ArrayList<Int>(op.localIndices.size)
                    var batchCarved = 0
                    var bestCarved = 0
                    var bestState: BlockState? = null
                    var bestX = 0.0
                    var bestY = 0.0
                    var bestZ = 0.0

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
                        val newlyCarved = VoxelBitMath.countBits(delta)
                        applyClientDelta(secLong, localIdx, mutablePos, solidEntry, existing, delta, halfThreshold)
                        carvedLocalIndices.add(localIdx)

                        if (newlyCarved > 0) {
                            batchCarved += newlyCarved
                            val fxX = midX.coerceIn(mutablePos.x.toDouble(), mutablePos.x + 1.0)
                            val fxY = midY.coerceIn(mutablePos.y.toDouble(), mutablePos.y + 1.0)
                            val fxZ = midZ.coerceIn(mutablePos.z.toDouble(), mutablePos.z + 1.0)
                            spawnDebrisParticles(mc, level, state, fxX, fxY, fxZ, newlyCarved)
                            if (newlyCarved > bestCarved) {
                                bestCarved = newlyCarved
                                bestState = state
                                bestX = fxX
                                bestY = fxY
                                bestZ = fxZ
                            }
                        }
                    }
                    pruneClientBatch(level, secLong, baseX, baseY, baseZ, carvedLocalIndices, mutablePos, halfThreshold)
                    if (bestState != null && batchCarved > 0) {
                        playCarveSound(mc, level, bestState, bestX, bestY, bestZ, batchCarved)
                    }
                }
            }
        }
    }

    private fun spawnDebrisParticles(
        mc: Minecraft,
        level: Level,
        state: BlockState,
        x: Double,
        y: Double,
        z: Double,
        newlyCarved: Int
    ) {
        if (debrisParticlesThisTick >= MAX_DEBRIS_PARTICLES_PER_TICK) return
        val cam = mc.gameRenderer.mainCamera.position
        val dx = x - cam.x
        val dy = y - cam.y
        val dz = z - cam.z
        if (dx * dx + dy * dy + dz * dz > FX_MAX_DIST_SQR) return

        val desired = when {
            newlyCarved >= 600 -> 4
            newlyCarved >= 200 -> 3
            newlyCarved >= 40 -> 2
            else -> 1
        }
        val budget = MAX_DEBRIS_PARTICLES_PER_TICK - debrisParticlesThisTick
        val count = minOf(desired, budget)
        if (count <= 0) return

        val particleData = BlockParticleOption(ParticleTypes.BLOCK, state)
        val rand = level.random
        repeat(count) {
            val ox = (rand.nextDouble() - 0.5) * 0.35
            val oy = (rand.nextDouble() - 0.5) * 0.35
            val oz = (rand.nextDouble() - 0.5) * 0.35
            val vx = (rand.nextDouble() - 0.5) * 0.28
            val vy = 0.06 + rand.nextDouble() * 0.18
            val vz = (rand.nextDouble() - 0.5) * 0.28
            level.addParticle(particleData, x + ox, y + oy, z + oz, vx, vy, vz)
        }
        debrisParticlesThisTick += count
    }

    private fun playCarveSound(
        mc: Minecraft,
        level: Level,
        state: BlockState,
        x: Double,
        y: Double,
        z: Double,
        totalCarved: Int
    ) {
        val cam = mc.gameRenderer.mainCamera.position
        val dx = x - cam.x
        val dy = y - cam.y
        val dz = z - cam.z
        if (dx * dx + dy * dy + dz * dz > FX_MAX_DIST_SQR) return

        if (tickCounter - soundWindowTick >= SOUND_WINDOW_TICKS) {
            soundWindowTick = tickCounter
            soundsInWindow = 0
        }
        if (soundsInWindow >= MAX_SOUNDS_PER_WINDOW) return
        soundsInWindow++

        val soundType = state.soundType
        val rand = level.random
        if (totalCarved < 200) {
            val volume = (0.35f + totalCarved / 600f).coerceAtMost(0.75f)
            val pitch = 1.15f + rand.nextFloat() * 0.30f
            level.playLocalSound(x, y, z, soundType.hitSound, SoundSource.BLOCKS, volume, pitch, false)
        } else {
            val volume = (0.55f + totalCarved / 2400f).coerceAtMost(1.0f)
            val pitch = 0.78f + rand.nextFloat() * 0.22f
            level.playLocalSound(x, y, z, soundType.breakSound, SoundSource.BLOCKS, volume, pitch, false)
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
        mutablePos: BlockPos.MutableBlockPos,
        halfThreshold: Float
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
            applyClientDelta(secLong, localIdx, mutablePos, solidEntry, existing, pruneDelta, halfThreshold)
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
        solidEntry: VoxelSolidMaskCache.Entry,
        existing: ClientBlockDamage?,
        delta: LongArray,
        halfThreshold: Float
    ) {
        val merged = if (existing != null) existing.holes.clone() else LongArray(VoxelBitMath.WORD_COUNT)
        for (w in 0 until VoxelBitMath.WORD_COUNT) {
            merged[w] = merged[w] or delta[w]
        }
        val effectiveHalf = VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, merged, halfThreshold)
        val secMap = sections.computeIfAbsent(secLong) { ConcurrentHashMap() }
        val newDamage = ClientBlockDamage(merged, versionCounter.getAndIncrement(), effectiveHalf)
        val prev = secMap.put(localIdx, newDamage)
        if (prev == null) {
            adjustAffectedSections(pos, +1)
        }
        markSectionDirtyForRebuild(secLong, pos)
        if ((prev?.effectiveHalfMask ?: VoxelHalfCollision.UNCHANGED) != effectiveHalf) {
            Minecraft.getInstance().level?.let { lvl ->
                lvl.lightEngine.checkBlock(pos.immutable())
                notifyClientPhysicsCollisionChanged(lvl, SectionPos.of(secLong))
            }
        }
    }

    private fun notifyClientPhysicsCollisionChanged(level: Level, secPos: SectionPos) {
        SparkLevel.getPhysicsLevelOrNull(level)?.terrainManager?.markDirtySections(setOf(secPos))
    }

    @SubscribeEvent
    fun onClientTickPost(event: ClientTickEvent.Post) {
        tickCounter++
        debrisParticlesThisTick = 0
        if (pendingDirtySections.isEmpty()) return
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
        debrisParticlesThisTick = 0
        soundsInWindow = 0
        soundWindowTick = -100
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
