package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile
import cn.solarmoon.spark_core.api.terrain.VoxelCarveResult
import cn.solarmoon.spark_core.api.terrain.VoxelSliceVisitor
import cn.solarmoon.spark_core.physics.network.PhysicsNetwork
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection
import cn.solarmoon.spark_core.physics.terrain.SectionSnapshot
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.Vec3
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 服务端主线程的微体素地形破坏管理器（每 [ServerLevel] 一份实例）。
 *
 * 职责：
 * 1. 维护主线程权威的微体素空洞（持久化在 `LevelChunk` 的 `CHUNK_VOXEL_DAMAGE` Attachment）；
 * 2. 排空物理线程投射物提交的 [PendingBlockCarve] 队列并核对 `expectedState`；
 * 3. 在 `PhysicsLevel.requestStep()` 空闲窗口向 `PhysicsChunkSection` 推送脏块掩码；
 * 4. 在 `LevelTickEvent.Post` 按 `SectionPos` 批量发包同步给追踪区块的客户端；
 * 5. 当配置了 `recoveryDelayTicks > 0` 时定期清理到期损伤。
 */
class LevelVoxelDamageManager(val level: ServerLevel) {

    companion object {
        private val MANAGERS = Collections.synchronizedMap(WeakHashMap<ServerLevel, LevelVoxelDamageManager>())

        /** 客户端侧读取钩子，由客户端模块在启动时注入，避免服务端类直接依赖客户端包。 */
        @JvmStatic
        @Volatile
        var clientQueryBridge: ClientVoxelQueryBridge? = null

        @JvmStatic
        fun get(level: ServerLevel): LevelVoxelDamageManager {
            return MANAGERS.computeIfAbsent(level) { LevelVoxelDamageManager(it) }
        }

        @JvmStatic
        fun getOrNull(level: Level): LevelVoxelDamageManager? {
            return if (level is ServerLevel) MANAGERS[level] else null
        }

        @JvmStatic
        fun remove(level: ServerLevel) {
            MANAGERS.remove(level)
        }

        /** `ServerLevelMixin.onBlockStateChange` 入口（必须在满块提前返回之前调用）。 */
        @JvmStatic
        fun onBlockStateChanged(level: ServerLevel, pos: BlockPos, oldState: BlockState, newState: BlockState) {
            if (oldState == newState) return
            val mgr = MANAGERS[level] ?: return
            // 世界生成工作线程（WorldGenRegion.setBlock）不得回派主线程查区块，避免与 Preparing spawn area 发生 ABBA 死锁；
            // 且处于生成阶段的区块不可能存在微体素损伤，无损维度亦可 O(1) 短路。
            if (!mgr.hasAnyDamagedBlocks() || !level.server.isSameThread) return
            mgr.clearBlock(pos)
        }

        /** 判断方块在服务端是否允许进行微体素雕刻。 */
        @JvmStatic
        fun isBlockCarvable(level: ServerLevel, pos: BlockPos, state: BlockState): Boolean {
            if (state.isAir) return false
            if (state.hasBlockEntity()) return false
            if (state.renderShape != RenderShape.MODEL) return false
            if (!level.worldBorder.isWithinBounds(pos)) return false
            val destroySpeed = state.getDestroySpeed(level, pos)
            if (destroySpeed < 0f) return false
            return VoxelSolidMaskCache.getSolidCount(state) > 0
        }

        /** 邻块 6 方向偏移表（与 [VoxelFloatingPruner.NeighborSupportProvider] 严格一致：-X,+X,-Y,+Y,-Z,+Z）。 */
        private val PRUNE_DX = intArrayOf(-1, 1, 0, 0, 0, 0)
        private val PRUNE_DY = intArrayOf(0, 0, -1, 1, 0, 0)
        private val PRUNE_DZ = intArrayOf(0, 0, 0, 0, -1, 1)

        /** 物理线程可用的不可变方块状态可雕刻预判（不访问主线程 Level）。 */
        @JvmStatic
        fun isBlockStateCarvableStateless(state: BlockState): Boolean {
            if (state.isAir) return false
            if (state.hasBlockEntity()) return false
            if (state.renderShape != RenderShape.MODEL) return false
            val destroySpeed = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
            if (destroySpeed < 0f) return false
            return VoxelSolidMaskCache.getSolidCount(state) > 0
        }
    }

    /** 客户端查询桥接接口（供 `TerrainVoxelDamage`、`VoxelBlockClipper` 与 `VoxelHalfCollision` 在客户端只读查询时使用）。 */
    interface ClientVoxelQueryBridge {
        fun hasAnyDamage(level: Level): Boolean
        fun hasDamage(level: Level, pos: BlockPos): Boolean
        fun getHoleMask(level: Level, bx: Int, by: Int, bz: Int): LongArray?
        fun getEffectiveHalfMask(level: Level, bx: Int, by: Int, bz: Int): Int
        fun buildSectionCollisionHalfMasks(sectionPos: SectionPos): Int2IntOpenHashMap?
    }

    /** 各已加载区块的微体素损伤表（key = `ChunkPos.toLong()`；随 `ChunkDataEvent` 读写区块 NBT）。 */
    private val chunkDamages = ConcurrentHashMap<Long, ChunkVoxelDamage>()

    /** 从区块 NBT 读出但尚未在主线程完成 `ChunkEvent.Load` 校准的暂存表。 */
    private val pendingLoadedChunks = ConcurrentHashMap<Long, ChunkVoxelDamage>()

    /** 物理线程 → 主线程的待合入挖掘队列（无锁并发队列）。 */
    private val pendingPhysicsCarves = ConcurrentLinkedQueue<PendingBlockCarve>()

    /** 本 tick 发生变动、需要在下次 `PhysicsLevel.requestStep()` 同步给物理地形的 Section 集合。 */
    private val dirtySectionsForPhysics = LongOpenHashSet()

    /** 本 tick 中 `2×2×2` 半格碰撞掩码发生实际变化、需要重建 Bullet 地形刚体的 Section 集合。 */
    private val dirtySectionsForBulletCollision = LongOpenHashSet()

    /** 本 tick 发生变动、需要发给客户端的回退位图集合（仅用于无原语元数据的路径）。 */
    private val dirtyBlocksForClient = Long2ObjectOpenHashMap<LongOpenHashSet>()

    /** 本 tick 待发给客户端的确定性雕刻原语队列（按 `SectionPos.asLong()` 保序分桶）。 */
    private val pendingOpsForClient = Long2ObjectOpenHashMap<ArrayList<SectionVoxelOpsPayload.Op>>()

    /** 记录存在恢复倒计时的区块（仅在 `recoveryDelayTicks > 0` 时使用）。 */
    private val activeRecoveryChunks = HashSet<LevelChunk>()

    /** 当前维度已加载区块中的受损方块总数（供 `VoxelBlockClipper` 与跨线程事件入口 O(1) 短路）。 */
    @Volatile
    private var totalDamagedBlocks: Int = 0

    /**
     * 线程安全的「半格碰撞已变形方块」并发索引（`BlockPos.asLong() -> effectiveHalfMask (0..254)`）。
     * 供服务端光照线程（`ThreadedLevelLightEngine`）无锁 O(1) 查询，绝不触碰 `ServerChunkCache`。
     */
    private val reducedCollisionHalfMasks = ConcurrentHashMap<Long, Int>()

    fun hasAnyDamagedBlocks(): Boolean = totalDamagedBlocks > 0

    /** 任意线程安全：查询指定坐标的半格碰撞变形掩码（未变形返回 [VoxelHalfCollision.UNCHANGED]）。 */
    fun getReducedHalfMaskThreadSafe(posLong: Long): Int {
        if (reducedCollisionHalfMasks.isEmpty()) return VoxelHalfCollision.UNCHANGED
        return reducedCollisionHalfMasks[posLong] ?: VoxelHalfCollision.UNCHANGED
    }

    private val mainThreadProvider = MainThreadVoxelBlockProvider(this)

    // ==================== 物理线程入队（线程安全） ====================

    /** 仅供物理线程 [PhysicsTerrainVoxels] 调用。 */
    fun enqueuePhysicsCarve(carve: PendingBlockCarve) {
        pendingPhysicsCarves.add(carve)
    }

    // ==================== 主线程只读查询 ====================

    fun hasDamage(pos: BlockPos): Boolean {
        val chunkDamage = chunkDamages[ChunkPos.asLong(pos.x shr 4, pos.z shr 4)] ?: return false
        return chunkDamage.entries.containsKey(pos.asLong())
    }

    fun getDamage(pos: BlockPos): BlockVoxelDamage? {
        val chunkDamage = chunkDamages[ChunkPos.asLong(pos.x shr 4, pos.z shr 4)] ?: return null
        return chunkDamage.entries.get(pos.asLong())
    }

    fun getEffectiveHalfMask(pos: BlockPos): Int {
        val dmg = getDamage(pos) ?: return VoxelHalfCollision.UNCHANGED
        return dmg.effectiveHalfMask
    }

    fun getRemainingSolidRatio(pos: BlockPos): Float {
        val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4) ?: return 1f
        val state = getBlockStateFast(chunk, pos.x, pos.y, pos.z) ?: return 0f
        val totalSolid = VoxelSolidMaskCache.getSolidCount(state)
        if (totalSolid <= 0) return 0f
        val dmg = chunkDamages[chunk.pos.toLong()]?.entries?.get(pos.asLong())
        if (dmg == null) return 1f
        val remaining = (totalSolid - dmg.carvedSolidCount).coerceAtLeast(0)
        return remaining.toFloat() / totalSolid.toFloat()
    }

    fun walkSolidSlices(start: Vec3, end: Vec3, probeRadius: Float, visitor: VoxelSliceVisitor) {
        VoxelSliceWalker.walk(mainThreadProvider, start, end, probeRadius, visitor)
    }

    // ==================== 主线程雕刻写入 ====================

    fun carveSphere(center: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled || !radius.isFinite() || radius <= 0f) return VoxelCarveResult.EMPTY
        val qRadius = VoxelBitMath.quantizeRadius(radius)
        val effRadius = VoxelBitMath.dequantizeRadius(qRadius)
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY

        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()
        val survivedPositions = ArrayList<BlockPos>(8)

        VoxelCarveMath.forEachBlockInSphere(center, effRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveSphereSingleBlock(mutablePos, center, effRadius, profile, settings, recordFallbackClientDirty = false)
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
                survivedPositions.add(mutablePos.immutable())
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        val pruneRes = pruneFloatingBatch(survivedPositions, settings)
        newlyCarved += pruneRes.extraPruned
        collapsed += pruneRes.extraCollapsed

        val survivedBySection = Long2ObjectOpenHashMap<ArrayList<Short>>()
        for (pos in survivedPositions) {
            if (!hasDamage(pos)) continue
            val secLong = SectionPos.asLong(pos)
            val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15).toShort()
            survivedBySection.computeIfAbsent(secLong) { ArrayList(8) }.add(localIdx)
        }
        val secIt = survivedBySection.long2ObjectEntrySet().fastIterator()
        while (secIt.hasNext()) {
            val e = secIt.next()
            val list = e.value
            list.sort()
            val indices = ShortArray(list.size) { list[it] }
            val radii = ShortArray(list.size) { qRadius }
            enqueueClientOp(
                e.longKey,
                SectionVoxelOpsPayload.Op.PerBlockSphere(
                    center.x, center.y, center.z, profile.roughness, profile.seed, indices, radii
                )
            )
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    fun carveSphereInBlock(
        blockPos: BlockPos,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled || !radius.isFinite() || radius <= 0f) return VoxelCarveResult.EMPTY
        val qRadius = VoxelBitMath.quantizeRadius(radius)
        val effRadius = VoxelBitMath.dequantizeRadius(qRadius)
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY

        val outcome = carveSphereSingleBlock(blockPos, center, effRadius, profile, settings, recordFallbackClientDirty = false)
        if (outcome == 0) return VoxelCarveResult.EMPTY
        if (outcome < 0) return VoxelCarveResult(1, -outcome, 1)

        val immutablePos = blockPos.immutable()
        val pruneOutcome = pruneFloatingSingleBlock(immutablePos, settings, recordFallbackClientDirty = false)
        if (pruneOutcome < 0) {
            return VoxelCarveResult(1, outcome + (-pruneOutcome), 1)
        }
        val secLong = SectionPos.asLong(immutablePos)
        val localIdx = SectionSnapshot.getIndexFromRelativePos(
            immutablePos.x and 15, immutablePos.y and 15, immutablePos.z and 15
        ).toShort()
        enqueueClientOp(
            secLong,
            SectionVoxelOpsPayload.Op.PerBlockSphere(
                center.x, center.y, center.z, profile.roughness, profile.seed,
                shortArrayOf(localIdx), shortArrayOf(qRadius)
            )
        )
        return VoxelCarveResult(1, outcome + pruneOutcome, 0)
    }

    /**
     * 批量逐块球壳雕刻（爆炸遮挡薄壳与混合材质弹坑专用）：
     * 对 `blockRadii` 中每个服务端核准方块分别按其独立半径 `r` 以统一球心 `origin` 和 `profile` 雕刻，
     * 并按 Section 合并为单条极小的 [SectionVoxelOpsPayload.Op.PerBlockSphere] 原语（每块仅 4 字节）发给客户端。
     */
    fun carveSpherePerBlock(
        origin: Vec3,
        blockRadii: Map<BlockPos, Float>,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled || blockRadii.isEmpty()) return VoxelCarveResult.EMPTY

        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val survivedPositions = ArrayList<BlockPos>(blockRadii.size)
        val survivedRadii = HashMap<BlockPos, Short>(blockRadii.size)

        for ((pos, rawRadius) in blockRadii) {
            if (!rawRadius.isFinite() || rawRadius <= 0f) continue
            val qRadius = VoxelBitMath.quantizeRadius(rawRadius)
            val effRadius = VoxelBitMath.dequantizeRadius(qRadius)
            if (effRadius <= 0f) continue

            val outcome = carveSphereSingleBlock(pos, origin, effRadius, profile, settings, recordFallbackClientDirty = false)
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
                val imm = pos.immutable()
                survivedPositions.add(imm)
                survivedRadii[imm] = qRadius
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }

        val pruneRes = pruneFloatingBatch(survivedPositions, settings)
        newlyCarved += pruneRes.extraPruned
        collapsed += pruneRes.extraCollapsed

        val idxBySection = Long2ObjectOpenHashMap<ArrayList<Pair<Short, Short>>>()
        for (pos in survivedPositions) {
            if (!hasDamage(pos)) continue
            val qRadius = survivedRadii[pos] ?: continue
            val secLong = SectionPos.asLong(pos)
            val localIdx = SectionSnapshot.getIndexFromRelativePos(
                pos.x and 15, pos.y and 15, pos.z and 15
            ).toShort()
            idxBySection.computeIfAbsent(secLong) { ArrayList(16) }.add(Pair(localIdx, qRadius))
        }

        val secIt = idxBySection.long2ObjectEntrySet().fastIterator()
        while (secIt.hasNext()) {
            val e = secIt.next()
            val secLong = e.longKey
            val pairs = e.value
            pairs.sortBy { it.first.toInt() and 0xFFF }
            val n = pairs.size
            val indices = ShortArray(n) { pairs[it].first }
            val radii = ShortArray(n) { pairs[it].second }
            enqueueClientOp(
                secLong,
                SectionVoxelOpsPayload.Op.PerBlockSphere(
                    origin.x, origin.y, origin.z, profile.roughness, profile.seed, indices, radii
                )
            )
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    fun carveTunnel(start: Vec3, end: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        return carveCone(start, end, radius, radius, profile)
    }

    fun carveCone(
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled) return VoxelCarveResult.EMPTY

        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()
        val survivedPositions = ArrayList<BlockPos>(4)

        VoxelCarveMath.forEachBlockInCone(start, end, startRadius, endRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveConeSingleBlock(mutablePos, start, end, startRadius, endRadius, profile, settings, recordFallbackClientDirty = false)
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
                survivedPositions.add(mutablePos.immutable())
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        val pruneRes = pruneFloatingBatch(survivedPositions, settings)
        newlyCarved += pruneRes.extraPruned
        collapsed += pruneRes.extraCollapsed

        val survivedBySection = Long2ObjectOpenHashMap<ArrayList<Short>>()
        for (pos in survivedPositions) {
            if (!hasDamage(pos)) continue
            val secLong = SectionPos.asLong(pos)
            val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15).toShort()
            survivedBySection.computeIfAbsent(secLong) { ArrayList(4) }.add(localIdx)
        }
        val secIt = survivedBySection.long2ObjectEntrySet().fastIterator()
        while (secIt.hasNext()) {
            val e = secIt.next()
            val list = e.value
            list.sort()
            val indices = ShortArray(list.size) { list[it] }
            enqueueClientOp(
                e.longKey,
                SectionVoxelOpsPayload.Op.ConeCarve(
                    start.x, start.y, start.z, end.x, end.y, end.z,
                    startRadius, endRadius, profile.roughness, profile.seed, indices
                )
            )
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    /** 清除某方块的微体素损伤（方块被替换/破坏时自动调用）。 */
    fun clearBlock(pos: BlockPos) {
        if (!hasAnyDamagedBlocks()) return
        val chunkKey = ChunkPos.asLong(pos.x shr 4, pos.z shr 4)
        val chunkDamage = chunkDamages[chunkKey] ?: return
        val removed = chunkDamage.entries.remove(pos.asLong())
        if (removed != null) {
            totalDamagedBlocks = (totalDamagedBlocks - 1).coerceAtLeast(0)
            val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4)
            chunk?.setUnsaved(true)
            val secLong = SectionPos.asLong(pos)
            markDirtySectionForPhysics(secLong)
            if (removed.effectiveHalfMask >= 0) {
                reducedCollisionHalfMasks.remove(pos.asLong())
                dirtySectionsForBulletCollision.add(secLong)
                level.lightEngine.checkBlock(pos)
            }
            enqueueClientClear(pos)
            if (chunkDamage.entries.isEmpty()) {
                chunkDamages.remove(chunkKey)
                if (chunk != null) activeRecoveryChunks.remove(chunk)
            }
        }
    }

    // ==================== 物理线程排空与双向同步（主线程空闲窗口调用） ====================

    /**
     * 在 `PhysicsLevel.requestStep()` 顶部（`PhysicsSnapshotReadyEvent` 之前）调用：
     * 将上一物理步投射物提交的 [PendingBlockCarve] 全部合入主线程权威表。
     */
    fun applyPendingPhysicsEdits() {
        if (pendingPhysicsCarves.isEmpty()) return
        val settings = VoxelDamageSettings.current()
        // 将同一物理步、同一原语元数据且落入同一 Section 的存活方块聚合成单条 Op，避免按块拆包
        val groupedOps = LinkedHashMap<VoxelCarveOpMeta, ArrayList<BlockPos>>()
        val survivedAll = ArrayList<BlockPos>(8)
        while (true) {
            val edit = pendingPhysicsCarves.poll() ?: break
            val pos = edit.blockPos
            val secLong = SectionPos.asLong(pos)
            // 无论该条挖掘是否有效，均标记该 Section 待同步，确保物理侧 pendingPhysicsHoles 必定清空不残留
            markDirtySectionForPhysics(secLong)
            if (!settings.enabled) continue
            val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4) ?: continue
            val currentState = getBlockStateFast(chunk, pos.x, pos.y, pos.z) ?: continue
            // 核对 expectedState，防止换块串孔
            if (currentState != edit.expectedState) continue
            if (!isBlockCarvable(level, pos, currentState)) continue
            val hasOp = edit.opMeta != null
            val outcome = applyDeltaToBlock(chunk, pos, currentState, edit.deltaMask, settings, recordFallbackClientDirty = !hasOp)
            if (outcome > 0) {
                survivedAll.add(pos)
                if (hasOp) {
                    groupedOps.computeIfAbsent(edit.opMeta!!) { ArrayList(4) }.add(pos)
                }
            }
        }
        // 在批量合入后统一执行悬针修剪与支撑面 Flood-Fill，确保与客户端回放顺序一致
        pruneFloatingBatch(survivedAll, settings)

        for ((meta, posList) in groupedOps) {
            val secMap = Long2ObjectOpenHashMap<ArrayList<Short>>()
            for (pos in posList) {
                if (!hasDamage(pos)) continue
                val secLong = SectionPos.asLong(pos)
                val localIdx = SectionSnapshot.getIndexFromRelativePos(
                    pos.x and 15, pos.y and 15, pos.z and 15
                ).toShort()
                secMap.computeIfAbsent(secLong) { ArrayList(4) }.add(localIdx)
            }
            val secIt = secMap.long2ObjectEntrySet().fastIterator()
            while (secIt.hasNext()) {
                val e = secIt.next()
                e.value.sort()
                val indices = ShortArray(e.value.size) { e.value[it] }
                val op: SectionVoxelOpsPayload.Op = when (meta) {
                    is VoxelCarveOpMeta.Sphere -> SectionVoxelOpsPayload.Op.PerBlockSphere(
                        meta.originX, meta.originY, meta.originZ,
                        meta.roughness, meta.seed,
                        indices, ShortArray(indices.size) { meta.quantizedRadius }
                    )
                    is VoxelCarveOpMeta.Cone -> SectionVoxelOpsPayload.Op.ConeCarve(
                        meta.startX, meta.startY, meta.startZ,
                        meta.endX, meta.endY, meta.endZ,
                        meta.startRadius, meta.endRadius,
                        meta.roughness, meta.seed,
                        indices
                    )
                }
                enqueueClientOp(e.longKey, op)
            }
        }
    }

    /**
     * 排空本 tick 待同步到物理地形的脏 Section，并把对应 `syncedMainHoles` 写入 [PhysicsChunkSection]。
     * 必须在 `PhysicsLevel.requestStep()` 确认物理线程 IDLE 后、唤醒物理线程前调用。
     */
    fun drainDirtySectionsForPhysics(consumer: (Long) -> Unit) {
        if (dirtySectionsForPhysics.isEmpty()) return
        val it = dirtySectionsForPhysics.iterator()
        while (it.hasNext()) {
            consumer(it.nextLong())
        }
        dirtySectionsForPhysics.clear()
    }

    /** 排空本 tick 中 `2×2×2` 半格碰撞发生实际变化的 Section（供 Bullet 地形按需异步重建）。 */
    fun drainDirtySectionsForBulletCollision(consumer: (Long) -> Unit) {
        if (dirtySectionsForBulletCollision.isEmpty()) return
        val it = dirtySectionsForBulletCollision.iterator()
        while (it.hasNext()) {
            consumer(it.nextLong())
        }
        dirtySectionsForBulletCollision.clear()
    }

    /** 捕获目标 Section 当前所有已变形受损块的 `localIdx -> effectiveHalfMask` 供后台 `BlockMerger` 无锁读取。 */
    fun buildSectionCollisionHalfMasks(section: PhysicsChunkSection): Int2IntOpenHashMap? {
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null
        val chunkDamage = chunkDamages[section.chunk.pos.toLong()] ?: return null
        if (chunkDamage.entries.isEmpty()) return null
        val targetSectionY = section.sectionPos.y()
        var map: Int2IntOpenHashMap? = null
        val it = chunkDamage.entries.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val halfMask = entry.value.effectiveHalfMask
            if (halfMask < 0) continue
            val posLong = entry.longKey
            val by = BlockPos.getY(posLong)
            if ((by shr 4) != targetSectionY) continue
            val localIdx = SectionSnapshot.getIndexFromRelativePos(
                BlockPos.getX(posLong) and 15,
                by and 15,
                BlockPos.getZ(posLong) and 15
            )
            if (map == null) map = Int2IntOpenHashMap()
            map.put(localIdx, halfMask)
        }
        return map
    }

    /** 将区块内属于指定 `sectionPos` 的全部权威空洞掩码填充到目标 `PhysicsChunkSection`。 */
    fun populateSectionMainHoles(section: PhysicsChunkSection) {
        val chunk = section.chunk
        val chunkDamage = chunkDamages[chunk.pos.toLong()]
        if (chunkDamage == null || chunkDamage.entries.isEmpty()) {
            section.replaceSyncedMainHoles(null)
            return
        }
        val targetSectionY = section.sectionPos.y()
        var map: Int2ObjectOpenHashMap<LongArray>? = null
        val it = chunkDamage.entries.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val posLong = entry.longKey
            val by = BlockPos.getY(posLong)
            if ((by shr 4) != targetSectionY) continue
            val lx = BlockPos.getX(posLong) and 15
            val ly = by and 15
            val lz = BlockPos.getZ(posLong) and 15
            val localIdx = SectionSnapshot.getIndexFromRelativePos(lx, ly, lz)
            if (map == null) map = Int2ObjectOpenHashMap()
            map.put(localIdx, entry.value.copyMask())
        }
        section.replaceSyncedMainHoles(map)
    }

    // ==================== 客户端网络同步与自动恢复 ====================

    /** 在 `TickEvent.LevelTickEvent(END)` 末尾按 Section 批量发包（优先发送轻量确定性雕刻原语包）。 */
    fun flushClientUpdates() {
        if (!pendingOpsForClient.isEmpty()) {
            val opIt = pendingOpsForClient.long2ObjectEntrySet().fastIterator()
            while (opIt.hasNext()) {
                val entry = opIt.next()
                val secPos = SectionPos.of(entry.longKey)
                val rawOps = entry.value
                if (rawOps.isEmpty()) continue
                val chunk = getLoadedChunk(secPos.x(), secPos.z()) ?: continue
                val coalesced = coalesceClearOps(rawOps)
                PhysicsNetwork.sendVoxelOpsToTrackingChunk(
                    chunk,
                    SectionVoxelOpsPayload(secPos, coalesced)
                )
            }
            pendingOpsForClient.clear()
        }

        if (dirtyBlocksForClient.isEmpty()) return
        val secIt = dirtyBlocksForClient.long2ObjectEntrySet().fastIterator()
        while (secIt.hasNext()) {
            val secEntry = secIt.next()
            val secLong = secEntry.longKey
            val secPos = SectionPos.of(secLong)
            val chunk = getLoadedChunk(secPos.x(), secPos.z()) ?: continue
            val chunkDamage = chunkDamages[chunk.pos.toLong()]

            val posSet = secEntry.value
            val entries = ArrayList<SectionVoxelDamagePayload.BlockEntry>(posSet.size)
            val posIt = posSet.iterator()
            while (posIt.hasNext()) {
                val posLong = posIt.nextLong()
                val localIdx = SectionSnapshot.getIndexFromRelativePos(
                    BlockPos.getX(posLong) and 15,
                    BlockPos.getY(posLong) and 15,
                    BlockPos.getZ(posLong) and 15
                ).toShort()
                val dmg = chunkDamage?.entries?.get(posLong)
                val mask = if (dmg == null || dmg.isEmpty()) {
                    LongArray(0)
                } else {
                    VoxelBitMath.trimTrailingZeros(dmg.carvedMask)
                }
                entries.add(SectionVoxelDamagePayload.BlockEntry(localIdx, mask))
            }
            if (entries.isNotEmpty()) {
                PhysicsNetwork.sendVoxelDamageToTrackingChunk(
                    chunk,
                    SectionVoxelDamagePayload(secPos, entries)
                )
            }
        }
        dirtyBlocksForClient.clear()
    }

    /** 玩家新收到区块时（`ChunkWatchEvent.Watch`），按 Section 补发该区块已有微体素损伤。 */
    fun sendChunkToPlayer(chunk: LevelChunk, player: ServerPlayer) {
        val chunkDamage = chunkDamages[chunk.pos.toLong()] ?: return
        if (chunkDamage.entries.isEmpty()) return

        val bySection = Long2ObjectOpenHashMap<ArrayList<SectionVoxelDamagePayload.BlockEntry>>()
        val it = chunkDamage.entries.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val posLong = entry.longKey
            val trimmed = VoxelBitMath.trimTrailingZeros(entry.value.carvedMask)
            if (trimmed.isEmpty()) continue
            val secLong = SectionPos.asLong(
                BlockPos.getX(posLong) shr 4,
                BlockPos.getY(posLong) shr 4,
                BlockPos.getZ(posLong) shr 4
            )
            val localIdx = SectionSnapshot.getIndexFromRelativePos(
                BlockPos.getX(posLong) and 15,
                BlockPos.getY(posLong) and 15,
                BlockPos.getZ(posLong) and 15
            ).toShort()
            bySection.computeIfAbsent(secLong) { ArrayList() }
                .add(SectionVoxelDamagePayload.BlockEntry(localIdx, trimmed))
        }

        val secIt = bySection.long2ObjectEntrySet().fastIterator()
        while (secIt.hasNext()) {
            val secEntry = secIt.next()
            PhysicsNetwork.sendVoxelDamageToPlayer(
                player,
                SectionVoxelDamagePayload(SectionPos.of(secEntry.longKey), secEntry.value)
            )
        }
    }

    fun onChunkDataLoad(chunkPos: ChunkPos, data: CompoundTag) {
        val loaded = ChunkVoxelDamage.readFromChunkTag(data) ?: return
        pendingLoadedChunks[chunkPos.toLong()] = loaded
    }

    fun onChunkDataSave(chunkPos: ChunkPos, data: CompoundTag) {
        val chunkDamage = chunkDamages[chunkPos.toLong()]
        if (chunkDamage == null || chunkDamage.isEmpty()) {
            data.remove(ChunkVoxelDamage.NBT_KEY)
            return
        }
        val list = chunkDamage.writeToNbt()
        if (list.isEmpty()) {
            data.remove(ChunkVoxelDamage.NBT_KEY)
        } else {
            data.put(ChunkVoxelDamage.NBT_KEY, list)
        }
    }

    fun onChunkLoaded(chunk: LevelChunk) {
        val chunkKey = chunk.pos.toLong()
        val loaded = pendingLoadedChunks.remove(chunkKey)
        val chunkDamage = if (loaded != null) {
            chunkDamages[chunkKey] = loaded
            loaded
        } else {
            chunkDamages[chunkKey] ?: return
        }
        if (chunkDamage.entries.isEmpty()) {
            chunkDamages.remove(chunkKey)
            return
        }

        // 校准反序列化后的 carvedSolidCount 与 2×2×2 半格碰撞掩码
        val halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold()
        val it = chunkDamage.entries.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val posLong = entry.longKey
            val state = getBlockStateFast(chunk, BlockPos.getX(posLong), BlockPos.getY(posLong), BlockPos.getZ(posLong))
            if (state == null || state.isAir) {
                it.remove()
                continue
            }
            val solidEntry = VoxelSolidMaskCache.get(state)
            entry.value.recomputeCarvedSolidCount(solidEntry.mask)
            entry.value.updateEffectiveHalfMask(solidEntry, halfThreshold)
            if (entry.value.effectiveHalfMask >= 0) {
                reducedCollisionHalfMasks[posLong] = entry.value.effectiveHalfMask
            }
        }
        if (chunkDamage.entries.isEmpty()) {
            chunkDamages.remove(chunkKey)
            return
        }
        totalDamagedBlocks += chunkDamage.entries.size

        val recoveryTicks = VoxelDamageSettings.recoveryDelayTicks()
        if (recoveryTicks > 0 && chunkDamage.entries.isNotEmpty()) {
            val now = level.gameTime
            val iter = chunkDamage.entries.values.iterator()
            while (iter.hasNext()) {
                val dmg = iter.next()
                if (dmg.recoverAtGameTime <= 0L) {
                    dmg.recoverAtGameTime = now + recoveryTicks
                }
            }
            activeRecoveryChunks.add(chunk)
        }
    }

    fun onChunkUnloaded(chunk: LevelChunk) {
        val chunkKey = chunk.pos.toLong()
        pendingLoadedChunks.remove(chunkKey)
        val removed = chunkDamages.remove(chunkKey)
        if (removed != null) {
            val count = removed.entries.size
            if (count > 0) {
                totalDamagedBlocks = (totalDamagedBlocks - count).coerceAtLeast(0)
                if (reducedCollisionHalfMasks.isNotEmpty()) {
                    val it = removed.entries.long2ObjectEntrySet().fastIterator()
                    while (it.hasNext()) {
                        val e = it.next()
                        if (e.value.effectiveHalfMask >= 0) {
                            reducedCollisionHalfMasks.remove(e.longKey)
                        }
                    }
                }
            }
        }
        activeRecoveryChunks.remove(chunk)
    }

    /** 自动恢复 tick（仅在 `recoveryDelayTicks > 0` 且存在待恢复区块时每 5 tick 运行）。 */
    fun tickRecovery() {
        if (activeRecoveryChunks.isEmpty()) return
        if (level.gameTime % 5L != 0L) return
        val now = level.gameTime

        val chunkIt = activeRecoveryChunks.iterator()
        while (chunkIt.hasNext()) {
            val chunk = chunkIt.next()
            val chunkKey = chunk.pos.toLong()
            val chunkDamage = chunkDamages[chunkKey]
            if (chunkDamage == null) {
                chunkIt.remove()
                continue
            }
            var changed = false
            val it = chunkDamage.entries.long2ObjectEntrySet().fastIterator()
            while (it.hasNext()) {
                val entry = it.next()
                val recoverAt = entry.value.recoverAtGameTime
                if (recoverAt > 0L && recoverAt <= now) {
                    val pos = BlockPos.of(entry.longKey)
                    val hadCollisionChange = entry.value.effectiveHalfMask >= 0
                    it.remove()
                    totalDamagedBlocks = (totalDamagedBlocks - 1).coerceAtLeast(0)
                    val secLong = SectionPos.asLong(pos)
                    markDirtySectionForPhysics(secLong)
                    if (hadCollisionChange) {
                        reducedCollisionHalfMasks.remove(entry.longKey)
                        dirtySectionsForBulletCollision.add(secLong)
                        level.lightEngine.checkBlock(pos)
                    }
                    enqueueClientClear(pos)
                    changed = true
                }
            }
            if (changed) chunk.setUnsaved(true)
            if (chunkDamage.entries.isEmpty()) {
                chunkDamages.remove(chunkKey)
                chunkIt.remove()
            }
        }
    }

    // ==================== 内部实现 ====================

    /** 返回值：`0` 未挖到；`> 0` 新挖微体素数；`< 0` 新挖微体素数的相反数且触发了整块崩塌。 */
    private fun carveSphereSingleBlock(
        pos: BlockPos,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile,
        settings: VoxelDamageSettings.Snapshot,
        recordFallbackClientDirty: Boolean = true
    ): Int {
        val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4) ?: return 0
        val state = getBlockStateFast(chunk, pos.x, pos.y, pos.z) ?: return 0
        if (!isBlockCarvable(level, pos, state)) return 0

        val solidEntry = VoxelSolidMaskCache.get(state)
        val existing = getExistingDamage(chunk, pos.asLong())
        val delta = VoxelCarveMath.computeSphereDelta(
            pos, solidEntry.mask, existing?.carvedMask, null, center, radius, profile
        ) ?: return 0

        return applyDeltaToBlock(chunk, pos.immutable(), state, delta, settings, recordFallbackClientDirty)
    }

    private fun carveConeSingleBlock(
        pos: BlockPos,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile,
        settings: VoxelDamageSettings.Snapshot,
        recordFallbackClientDirty: Boolean = true
    ): Int {
        val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4) ?: return 0
        val state = getBlockStateFast(chunk, pos.x, pos.y, pos.z) ?: return 0
        if (!isBlockCarvable(level, pos, state)) return 0

        val solidEntry = VoxelSolidMaskCache.get(state)
        val existing = getExistingDamage(chunk, pos.asLong())
        val delta = VoxelCarveMath.computeConeDelta(
            pos, solidEntry.mask, existing?.carvedMask, null, start, end, startRadius, endRadius, profile
        ) ?: return 0

        return applyDeltaToBlock(chunk, pos.immutable(), state, delta, settings, recordFallbackClientDirty)
    }

    private fun applyDeltaToBlock(
        chunk: LevelChunk,
        pos: BlockPos,
        state: BlockState,
        deltaMask: LongArray,
        settings: VoxelDamageSettings.Snapshot,
        recordFallbackClientDirty: Boolean = true
    ): Int {
        val solidEntry = VoxelSolidMaskCache.get(state)
        if (solidEntry.solidCount <= 0) return 0

        val chunkKey = chunk.pos.toLong()
        val chunkDamage = chunkDamages.computeIfAbsent(chunkKey) { ChunkVoxelDamage() }
        val posKey = pos.asLong()
        var blockDamage = chunkDamage.entries.get(posKey)
        var newlyInserted = false
        if (blockDamage == null) {
            if (chunkDamage.entries.size >= settings.maxDamagedBlocksPerChunk) {
                if (chunkDamage.entries.isEmpty()) chunkDamages.remove(chunkKey)
                return 0
            }
            blockDamage = BlockVoxelDamage()
            chunkDamage.entries.put(posKey, blockDamage)
            totalDamagedBlocks++
            newlyInserted = true
        }

        val newlyCarved = blockDamage.mergeCarvedMask(deltaMask, solidEntry.mask)
        if (newlyCarved <= 0) {
            if (blockDamage.isEmpty()) {
                chunkDamage.entries.remove(posKey)
                if (newlyInserted) totalDamagedBlocks = (totalDamagedBlocks - 1).coerceAtLeast(0)
                if (chunkDamage.entries.isEmpty()) chunkDamages.remove(chunkKey)
            }
            return 0
        }

        val remaining = (solidEntry.solidCount - blockDamage.carvedSolidCount).coerceAtLeast(0)
        val remainingRatio = remaining.toFloat() / solidEntry.solidCount.toFloat()

        if (remaining == 0 || remainingRatio <= settings.collapseRemainingRatio) {
            // 触发全局崩塌阈值：移除损伤记录并拆块，同时向客户端发 2 字节清理原语
            val removed = chunkDamage.entries.remove(posKey)
            if (removed != null) {
                totalDamagedBlocks = (totalDamagedBlocks - 1).coerceAtLeast(0)
                if (removed.effectiveHalfMask >= 0) {
                    reducedCollisionHalfMasks.remove(posKey)
                }
            }
            if (chunkDamage.entries.isEmpty()) {
                chunkDamages.remove(chunkKey)
            }
            chunk.setUnsaved(true)
            markDirtySectionForPhysics(SectionPos.asLong(pos))
            enqueueClientClear(pos)
            if (settings.dropItemsOnCollapse) {
                level.destroyBlock(pos, true)
            } else {
                level.removeBlock(pos, false)
            }
            return -newlyCarved
        }

        if (settings.recoveryDelayTicks > 0) {
            blockDamage.recoverAtGameTime = level.gameTime + settings.recoveryDelayTicks
            activeRecoveryChunks.add(chunk)
        }

        if (blockDamage.updateEffectiveHalfMask(solidEntry, settings.halfVoxelCollisionThreshold)) {
            val newMask = blockDamage.effectiveHalfMask
            if (newMask >= 0) {
                reducedCollisionHalfMasks[posKey] = newMask
            } else {
                reducedCollisionHalfMasks.remove(posKey)
            }
            dirtySectionsForBulletCollision.add(SectionPos.asLong(pos))
            level.lightEngine.checkBlock(pos)
        }

        chunk.setUnsaved(true)
        if (recordFallbackClientDirty) {
            markDirtyBlock(pos)
        } else {
            markDirtySectionForPhysics(SectionPos.asLong(pos))
        }
        return newlyCarved
    }

    private data class PruneBatchResult(val extraPruned: Int, val extraCollapsed: Int)

    /** 对本批受影响方块按确定性局部索引排序后执行悬针修剪与支撑面 Flood-Fill。 */
    private fun pruneFloatingBatch(
        positions: List<BlockPos>,
        settings: VoxelDamageSettings.Snapshot
    ): PruneBatchResult {
        if (positions.isEmpty()) return PruneBatchResult(0, 0)
        val ordered = if (positions.size <= 1) positions else positions.sortedBy {
            SectionSnapshot.getIndexFromRelativePos(it.x and 15, it.y and 15, it.z and 15)
        }
        var extraPruned = 0
        var extraCollapsed = 0
        for (pos in ordered) {
            val outcome = pruneFloatingSingleBlock(pos, settings, recordFallbackClientDirty = false)
            if (outcome > 0) {
                extraPruned += outcome
            } else if (outcome < 0) {
                extraPruned += -outcome
                extraCollapsed++
            }
        }
        return PruneBatchResult(extraPruned, extraCollapsed)
    }

    /** 对单个已受损方块运行 [VoxelFloatingPruner]，若剪出悬空浮岛则合入空洞并复检崩塌阈值。 */
    private fun pruneFloatingSingleBlock(
        pos: BlockPos,
        settings: VoxelDamageSettings.Snapshot,
        recordFallbackClientDirty: Boolean
    ): Int {
        val chunk = getLoadedChunk(pos.x shr 4, pos.z shr 4) ?: return 0
        val dmg = getExistingDamage(chunk, pos.asLong()) ?: return 0
        val state = getBlockStateFast(chunk, pos.x, pos.y, pos.z) ?: return 0
        val solidEntry = VoxelSolidMaskCache.get(state)
        if (solidEntry.solidCount <= 0) return 0

        val pruneDelta = VoxelFloatingPruner.computePruneDelta(
            solidEntry.mask,
            dmg.carvedMask
        ) { dirIdx ->
            getNeighborRemainingSolid(pos.x + PRUNE_DX[dirIdx], pos.y + PRUNE_DY[dirIdx], pos.z + PRUNE_DZ[dirIdx])
        } ?: return 0

        return applyDeltaToBlock(chunk, pos, state, pruneDelta, settings, recordFallbackClientDirty)
    }

    private fun getNeighborRemainingSolid(nx: Int, ny: Int, nz: Int): LongArray? {
        val chunk = getLoadedChunk(nx shr 4, nz shr 4) ?: return null
        val state = getBlockStateFast(chunk, nx, ny, nz) ?: return null
        val solidEntry = VoxelSolidMaskCache.get(state)
        if (solidEntry.solidCount <= 0) return null
        val dmg = getExistingDamage(chunk, BlockPos.asLong(nx, ny, nz))
        if (dmg == null) {
            return if (solidEntry.isFullCube) VoxelBitMath.FULL_BLOCK_MASK else solidEntry.mask
        }
        val orig = solidEntry.mask
        val holes = dmg.carvedMask
        val rem = LongArray(VoxelBitMath.WORD_COUNT)
        var any = false
        for (w in 0 until VoxelBitMath.WORD_COUNT) {
            val v = orig[w] and holes[w].inv()
            rem[w] = v
            if (v != 0L) any = true
        }
        return if (any) rem else null
    }

    private fun enqueueClientOp(secLong: Long, op: SectionVoxelOpsPayload.Op) {
        pendingOpsForClient.computeIfAbsent(secLong) { ArrayList(4) }.add(op)
    }

    private fun enqueueClientClear(pos: BlockPos) {
        val secLong = SectionPos.asLong(pos)
        val localIdx = SectionSnapshot.getIndexFromRelativePos(
            pos.x and 15, pos.y and 15, pos.z and 15
        ).toShort()
        enqueueClientOp(secLong, SectionVoxelOpsPayload.Op.ClearBlocks(shortArrayOf(localIdx)))
    }

    private fun coalesceClearOps(ops: List<SectionVoxelOpsPayload.Op>): List<SectionVoxelOpsPayload.Op> {
        if (ops.size <= 1) return ops
        val out = ArrayList<SectionVoxelOpsPayload.Op>(ops.size)
        var pendingClears: ArrayList<Short>? = null
        fun flushClears() {
            val list = pendingClears ?: return
            out.add(SectionVoxelOpsPayload.Op.ClearBlocks(ShortArray(list.size) { list[it] }))
            pendingClears = null
        }
        for (op in ops) {
            if (op is SectionVoxelOpsPayload.Op.ClearBlocks) {
                val list = pendingClears ?: ArrayList<Short>(4).also { pendingClears = it }
                for (idx in op.localIndices) list.add(idx)
            } else {
                flushClears()
                out.add(op)
            }
        }
        flushClears()
        return out
    }

    private fun getExistingDamage(chunk: LevelChunk, posKey: Long): BlockVoxelDamage? {
        return chunkDamages[chunk.pos.toLong()]?.entries?.get(posKey)
    }

    private fun markDirtyBlock(pos: BlockPos) {
        val secLong = SectionPos.asLong(pos)
        dirtySectionsForPhysics.add(secLong)
        dirtyBlocksForClient.computeIfAbsent(secLong) { LongOpenHashSet() }.add(pos.asLong())
    }

    private fun markDirtySectionForPhysics(secLong: Long) {
        dirtySectionsForPhysics.add(secLong)
    }

    internal fun getLoadedChunk(chunkX: Int, chunkZ: Int): LevelChunk? {
        // 必须使用非阻塞 getChunkNow：绝不跨线程回派主线程或进入 managedBlock，避免世界生成线程 ABBA 死锁。
        return level.chunkSource.getChunkNow(chunkX, chunkZ)
    }

    internal fun getBlockStateFast(chunk: LevelChunk, bx: Int, by: Int, bz: Int): BlockState? {
        if (by < level.minBuildHeight || by >= level.maxBuildHeight) return null
        val sectionIndex = chunk.getSectionIndex(by)
        if (sectionIndex < 0 || sectionIndex >= chunk.sectionsCount) return null
        val section = chunk.getSection(sectionIndex)
        if (section == null || section.hasOnlyAir()) return null
        val state = section.getBlockState(bx and 15, by and 15, bz and 15)
        return if (state.isAir) null else state
    }

    private class MainThreadVoxelBlockProvider(
        private val manager: LevelVoxelDamageManager
    ) : VoxelBlockProvider {
        private var cachedChunkX = Int.MIN_VALUE
        private var cachedChunkZ = Int.MIN_VALUE
        private var cachedChunk: LevelChunk? = null
        private var cachedChunkDamage: ChunkVoxelDamage? = null

        private fun resolveChunk(bx: Int, bz: Int): LevelChunk? {
            val cx = bx shr 4
            val cz = bz shr 4
            if (cx != cachedChunkX || cz != cachedChunkZ) {
                cachedChunkX = cx
                cachedChunkZ = cz
                val chunk = manager.getLoadedChunk(cx, cz)
                cachedChunk = chunk
                cachedChunkDamage = if (chunk != null) manager.chunkDamages[chunk.pos.toLong()] else null
            }
            return cachedChunk
        }

        override fun getSolidBlockState(bx: Int, by: Int, bz: Int): BlockState? {
            val chunk = resolveChunk(bx, bz) ?: return null
            val state = manager.getBlockStateFast(chunk, bx, by, bz) ?: return null
            return if (VoxelSolidMaskCache.getSolidCount(state) > 0) state else null
        }

        override fun getOriginalSolidMask(state: BlockState): LongArray = VoxelSolidMaskCache.getMask(state)

        override fun isFullSolidCube(state: BlockState): Boolean = VoxelSolidMaskCache.isFullCube(state)

        override fun hasHoleDamage(bx: Int, by: Int, bz: Int): Boolean {
            resolveChunk(bx, bz)
            val dmg = cachedChunkDamage ?: return false
            return dmg.entries.containsKey(BlockPos.asLong(bx, by, bz))
        }

        override fun isHoleBitSet(bx: Int, by: Int, bz: Int, localIndex: Int): Boolean {
            resolveChunk(bx, bz)
            val blockDmg = cachedChunkDamage?.entries?.get(BlockPos.asLong(bx, by, bz)) ?: return false
            return VoxelBitMath.isBitSet(blockDmg.carvedMask, localIndex)
        }
    }
}
