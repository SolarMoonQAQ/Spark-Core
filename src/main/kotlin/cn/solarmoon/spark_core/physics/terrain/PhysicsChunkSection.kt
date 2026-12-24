package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.addPhysicsBody
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.body.removePhysicsBody
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.voxel.LevelVoxelDamageManager
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBitMath
import cn.solarmoon.spark_core.util.BlockCollisionUtil
import cn.solarmoon.spark_core.util.PPhase
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import kotlinx.coroutines.*
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import kotlin.math.floor

/**
 * 代表一个16x16x16区块section的物理表示
 * 每个非纯空气的section持有一个静态刚体，使用CompoundShape组合所有方块形状
 *
 * @property sectionPos 该section在世界中的坐标
 * @property physicsLevel 所属物理世界
 * @property chunk 对应的区块对象，用于获取方块状态
 */
class PhysicsChunkSection(
    val sectionPos: SectionPos,
    override val physicsLevel: PhysicsLevel,
    val chunk: LevelChunk
) : PhysicsHost {
    val blockMerger = BlockMerger(physicsLevel)
    // 缓存section内所有方块的BlockState，避免物理线程中的getBlockState调用
    private var snapshotForBuild: SectionSnapshot? = null
    @Volatile
    private var snapshotForCollision: SectionSnapshot? = null

    /**
     * 流体索引的**独立发布通道**（物理线程读取入口见 [getFluidIndex]）。
     *
     * 为什么不由 `snapshotForCollision` 携带：后者只在 `buildCollisionShape()` 成功后
     * 由 `createPhysicsBody()` 发布，而纯流体 section 永远 build 失败（无刚体），
     * 会导致「水越深、越纯，浮力越查不到」——船完全入水时采样点所在的整节全是水、
     * 一块固体都没有，恰好是最需要这份数据的场景。
     *
     * 也不能直接读 `snapshotForBuild`：它没有 `@Volatile`，物理线程读它既无可见性保证，
     * 也会与 `startAsyncUpdate()` 的重建竞争。
     *
     * 主线程写（[publishFluidIndex]）、物理线程读；`SectionFluidIndex` 实例不可变，
     * 故单个 volatile 写即可安全发布。
     *
     * 额外好处：发布点在 `prepareSnapshot()`，而它由 `PhysicsChunk.load()` 对**所有**
     * sectionY 调用 —— 因此流体索引在区块加载后、且在任何激活之前即可用，
     * 不需要该 section 被激活或建出刚体。
     */
    @Volatile
    private var fluidIndexRef: SectionFluidIndex? = null

    /**
     * 主线程同步下来的微体素空洞掩码（独立于 `snapshotForCollision`，防止异步地形重建覆盖最新掩码）。
     * 仅在 `PhysicsLevel.requestStep()` 物理线程空闲窗口由主线程整体替换。
     */
    @Volatile
    private var syncedMainHoles: Int2ObjectOpenHashMap<LongArray>? = null

    /**
     * 物理线程本步预测性新挖的微体素空洞掩码。
     * 物理线程独占写入；下一次 `PhysicsLevel.requestStep()` 排空合入主线程后，由主线程在空闲窗口清空。
     */
    private var pendingPhysicsHoles: Int2ObjectOpenHashMap<LongArray>? = null

    /**
     * 主线程与 [snapshotForBuild] 同相位捕获的 2×2×2 半格碰撞覆写表（供后台 `buildCollisionShape` 无锁只读）。
     */
    @Volatile
    private var collisionHalfMasksForBuild: Int2IntOpenHashMap? = null
    @Volatile
    private var lastSlipEpoch: Int = Int.MIN_VALUE
    @Volatile
    private var collisionShape: CompoundCollisionShape? = null
    @Volatile
    var physicsBody: PhysicsRigidBody? = null  // 公开以支持 Java 端 DDA 补充命中条目时获取刚体引用
    override val allPhysicsBodies: MutableMap<String, PhysicsCollisionObject> = mutableMapOf()
    @Volatile
    var isActive: Boolean = false
        private set

    // 新增：构建状态管理
    enum class BuildState {
        IDLE,           // 空闲
        BUILDING,       // 构建中
        BUILT,          // 已构建
        FAILED          // 构建失败
    }

    @Volatile
    private var buildState = BuildState.IDLE
    private var buildJob: Job? = null

    /**
     * 懒构建待激活标记：section 尚未构建完成时被 [activate] 请求过激活，
     * 构建完成后自动加入物理世界。激活需求取消时（deactivate/cancelPendingActivation）清除。
     */
    @Volatile
    private var pendingActivation = false

    /** 串行化主线程与构建线程对 `isActive` / `addPhysicsBody` / `removePhysicsBody` 的状态切换。 */
    private val activationLock = Any()

    /**
     * 异步构建碰撞形状
     * 在专用线程池中执行，避免阻塞主线程
     */
    private fun buildCollisionShapeAsync(scope: CoroutineScope): Deferred<Boolean> = scope.async {
        if (buildState == BuildState.BUILDING) {
            return@async false
        }

        buildState = BuildState.BUILDING
        try {
            val result = buildCollisionShape()
            buildState = if (result) BuildState.BUILT else BuildState.IDLE
            result
        } catch (e: CancellationException) {
            buildState = BuildState.IDLE
            throw e
        } catch (e: Exception) {
            buildState = BuildState.FAILED
            SparkCore.LOGGER.error("构建section ${sectionPos} 碰撞形状失败", e)
            false
        }
    }

    /**
     * 从快照执行三通道合并并构建 section 复合碰撞形状：
     * - 完整方块（16×16 2D + 跨 Y 同矩形堆叠）
     * - 半格对齐方块（半砖、楼梯等 32×32 半层 2D + 跨半层同矩形堆叠）
     * - 其余复杂方块按真实 VoxelShape 子盒拍平写入
     */
    private fun buildCollisionShape(): Boolean {
        val snapshot = snapshotForBuild
        // 守卫用 hasSolid 而非 EMPTY：纯流体 section 有流体通道内容，不是 EMPTY，
        // 但它没有任何固体方块，不应进入（必然空手而归的）刚体构建流程。
        if (snapshot == null || snapshot.isEmpty() || !snapshot.hasSolid) {
            collisionShape = null
            return false
        }

        val shapeManager = physicsLevel.blockShapeManager
        val mergeResult = blockMerger.mergeSection(snapshot, collisionHalfMasksForBuild)
        val estimatedChildren = (mergeResult.mergedBoxes.size + mergeResult.complexBlocks.size).coerceAtLeast(1)
        val compoundShape = CompoundCollisionShape(estimatedChildren)
        var hasCollision = false

        for (box in mergeResult.mergedBoxes) {
            compoundShape.addChildShape(
                box.toCollisionShape(shapeManager),
                box.centerX,
                box.centerY,
                box.centerZ
            )
            hasCollision = true
        }

        for (entry in mergeResult.complexBlocks) {
            if (addComplexBlock(compoundShape, entry.x, entry.y, entry.z, entry.state, shapeManager)) {
                hasCollision = true
            }
        }

        if (hasCollision) {
            this.collisionShape = compoundShape
            return true
        }

        collisionShape = null
        return false
    }

    /**
     * 将复杂方块的全部子盒按相对方块中心的偏移直接添加到 section 复合形状。
     */
    private fun addComplexBlock(
        compoundShape: CompoundCollisionShape,
        x: Int, y: Int, z: Int,
        state: BlockState,
        shapeManager: BlockShapeManager
    ): Boolean {
        val pieces = shapeManager.getBoxPieces(state)
        if (pieces.isEmpty()) return false
        val baseX = x + 0.5f - 8f
        val baseY = y + 0.5f - 8f
        val baseZ = z + 0.5f - 8f
        for (piece in pieces) {
            compoundShape.addChildShape(
                piece.shape,
                baseX + piece.offsetX,
                baseY + piece.offsetY,
                baseZ + piece.offsetZ
            )
        }
        return true
    }

    /**
     * 主线程调用：预填充构建快照（廉价），不排队构建作业。
     * 供懒构建使用（PhysicsChunk.load 时调用），构建作业推迟到首次激活时触发。
     */
    fun prepareSnapshot() {
        if (snapshotForBuild == null) {
            snapshotForBuild = SectionSnapshot.snapshotFromChunk(physicsLevel.mcLevel, chunk, sectionPos)
            publishFluidIndex()
            captureCollisionHalfMasks()
            val serverLevel = physicsLevel.mcLevel as? ServerLevel
            if (serverLevel != null) {
                LevelVoxelDamageManager.get(serverLevel).populateSectionMainHoles(this)
            }
        }
    }

    private fun captureCollisionHalfMasks() {
        val serverLevel = physicsLevel.mcLevel as? ServerLevel
        collisionHalfMasksForBuild = if (serverLevel != null) {
            LevelVoxelDamageManager.getOrNull(serverLevel)?.buildSectionCollisionHalfMasks(this)
        } else {
            LevelVoxelDamageManager.clientQueryBridge?.buildSectionCollisionHalfMasks(sectionPos)
        }
    }

    /**
     * 主线程发布流体索引引用。
     *
     * 必须在每次 `snapshotForBuild` 被重新赋值后调用（[prepareSnapshot] / [startAsyncUpdate]）。
     */
    private fun publishFluidIndex() {
        fluidIndexRef = snapshotForBuild?.fluidIndex
    }

    /**
     * 获取本 section 的流体索引（物理线程调用）。
     *
     * **不得**加 `isEmpty()` / `hasSolid` 守卫：纯流体 section 的 `collisionShape` 恒为 null，
     * `isEmpty()` 恒为 true，顺手加守卫就会把整个功能挡掉。
     */
    fun getFluidIndex(): SectionFluidIndex? = fluidIndexRef

    /**
     * 开始异步构建过程(主线程调用)
     */
    fun startAsyncBuild(manager: PhysicsChunkManager) {
        // 取消之前的构建任务，并在新协程入口等待其彻底收尾，避免 buildState 残留 BUILDING
        val previousJob = buildJob
        previousJob?.cancel()
        // 缓存section内所有方块信息（懒构建路径下已由 prepareSnapshot 预填充，此处兜底）
        prepareSnapshot()
        buildJob = manager.terrainBuilderScope.launch {
            previousJob?.join()
            val buildResult = buildCollisionShapeAsync(this).await()

            if (buildResult) {
                // 纯Java部分在构建线程完成（含内部replaceCollisionSnapshot），刚体不加入世界，等待激活
                createPhysicsBody()
                // 懒构建：若构建期间该 section 已被请求激活，构建完成后自动加入物理世界
                if (pendingActivation) {
                    activate()
                }
            }
            // 注意：构建结果为空时保留 pendingActivation（仅由 deactivate / cancelPendingActivation / destroy 清除），
            // 确保该 section 仍在 PhysicsChunk.activeSectionYs 中时，后续放置固体方块仍能自动激活。
        }
    }

    /**
     * 开始异步构建过程(主线程调用)
     */
    fun startAsyncUpdate(manager: PhysicsChunkManager) {
        // 取消之前的构建任务，并在新协程入口等待其彻底收尾，避免与旧构建在 buildState/physicsBody 上竞态
        val previousJob = buildJob
        previousJob?.cancel()
        buildJob = null
        // 缓存section内所有方块信息
        val snapshot = SectionSnapshot.snapshotFromChunk(physicsLevel.mcLevel, chunk, sectionPos)
        snapshotForBuild = snapshot
        // 流体索引在此同步发布（主线程 volatile 写），与后续刚体构建成功与否无关
        publishFluidIndex()
        captureCollisionHalfMasks()

        // 流体-only / 纯空气快路径：无固体 ⇒ 不需要 4096 格 getCollisionShape + 全量 BlockMerger + 快照克隆。
        // 流水每 tick 都会走 onBlockStateChange → startAsyncUpdate，而固体部分一个格子都没变，
        // 走完整重建流程纯属浪费（见 docs/plan/进行中/地形方块变更热路径优化建议.md §2.3）。
        if (!snapshot.hasSolid) {
            destroyPhysicsBody(preserveActivationIntent = true)
            buildState = BuildState.IDLE
            return
        }

        buildJob = manager.terrainBuilderScope.launch {
            previousJob?.join()
            val wasActive = isActive
            val hadBody = physicsBody != null
            val hasCollisionNow = buildCollisionShapeAsync(this).await()
            if (hasCollisionNow) {
                if (hadBody) {
                    // 重用现有刚体：快照克隆在构建线程完成，shape 与 snapshot 在同一物理步 PRE 内同步发布，
                    // 避免物理线程先读到新 snapshot 而刚体仍持有旧 collisionShape。
                    val nextSnapshot = snapshotForBuild?.copy()
                    val newShape = collisionShape!!
                    val targetBody = physicsBody
                    if (targetBody != null) {
                        physicsLevel.submitImmediateTask(PPhase.PRE) {
                            targetBody.collisionShape = newShape
                            snapshotForCollision = nextSnapshot
                            lastSlipEpoch = Int.MIN_VALUE
                        }
                    }
                    // 兜底：若上一轮懒构建刚建出刚体就被本轮打断、尚未消费 pendingActivation，则在此补齐激活
                    if (!wasActive && pendingActivation) {
                        activate()
                    }
                } else {
                    // 构建新刚体：纯Java部分在构建线程完成（含内部replaceCollisionSnapshot），仅加入世界交给物理线程
                    createPhysicsBody()
                    if (wasActive || pendingActivation) {
                        // 懒构建或空/纯水激活节被放置固体方块触发更新时，继承激活意图并加入物理世界
                        activate()
                    }
                }
            } else {
                // 形状为空需销毁刚体，但保留来自 PhysicsChunk.activeSectionYs 的激活意图
                destroyPhysicsBody(preserveActivationIntent = true)
            }
        }
    }

    /**
     * 创建物理刚体
     */
    private fun createPhysicsBody(): Boolean {
        val shape = collisionShape ?: return false
        replaceCollisionSnapshot(snapshotForBuild)
        physicsBody = PhysicsRigidBody(shape, 0f).apply {
            name = "section_$sectionPos"
            owner = this@PhysicsChunkSection
        }
        // section 中心是绝对世界坐标：|x| 超过 2^24 后 `int + 8f` 已无法精确表示，
        // 因此用 Dp 写入，避免地形整体在大坐标处被 float 量化（决策 D4）
        physicsBody!!.setPhysicsLocationDp(
            Vec3d(
                sectionPos.minBlockX() + 8.0,
                sectionPos.minBlockY() + 8.0,
                sectionPos.minBlockZ() + 8.0
            )
        )
        physicsBody!!.collisionGroup = CollisionGroups.TERRAIN
        physicsBody!!.setCollideWithGroups(CollisionGroups.NONE)
//        physicsBody!!.shouldShowDebugBoxWhenNonColldeWith = true
        return true
    }

    /**
     * 取消正在进行的构建任务
     */
    fun cancelBuild() {
        buildJob?.cancel()
        buildJob = null
        if (buildState == BuildState.BUILDING) {
            buildState = BuildState.IDLE
        }
    }

    /**
     * 检查是否正在构建中
     */
    fun isBuilding(): Boolean = buildState == BuildState.BUILDING

    /**
     * 检查是否已构建完成
     */
    fun isBuilt(): Boolean = buildState == BuildState.BUILT

    /**
     * 将section刚体加入物理世界
     *
     * 懒构建：若刚体尚未构建完成（physicsBody == null），标记待激活并触发异步构建，
     * 构建完成后自动加入物理世界（见 [startAsyncBuild]）。
     */
    fun activate() {
        val bodyToActivate = synchronized(activationLock) {
            if (isActive) return
            val body = physicsBody
            if (body != null) {
                pendingActivation = false
                isActive = true
                body
            } else {
                null
            }
        }
        if (bodyToActivate != null) {
            refreshSlipIfNeeded(physicsLevel.terrainManager.currentWeatherEpoch())
            // 不在调用线程凭 bodyToActivate.isInWorld 早退：可能有在途的 removePhysicsBody 尚未在物理线程执行。
            // 统一提交到物理线程 FIFO 队列并恢复 owner，保证 add/remove 严格按提交顺序生效。
            physicsLevel.submitImmediateTask {
                bodyToActivate.owner = this
                if (!bodyToActivate.isInWorld) {
                    physicsLevel.world.addCollisionObject(bodyToActivate)
                }
            }
            return
        }
        // 尚未构建：先记下待激活意图，再决定是否排队懒构建。
        // 纯空气/纯流体 section 暂不排队无意义的构建作业（海洋每 chunk 约 8 节），但保留 pendingActivation
        // 与 PhysicsChunk.activeSectionYs 一致；后续一旦放置固体方块触发 startAsyncUpdate 即可自动激活。
        pendingActivation = true
        // Dekker 兜底：若构建线程恰在读 physicsBody == null 与此处写 pendingActivation 之间
        // 完成 createPhysicsBody() 并错过 pendingActivation，重读一次即可立刻激活。
        if (physicsBody != null) {
            activate()
            return
        }
        if (snapshotForBuild?.hasSolid == false) return
        if (buildJob?.isActive != true && (buildState == BuildState.IDLE || buildState == BuildState.FAILED)) {
            startAsyncBuild(physicsLevel.terrainManager)
        }
    }

    /**
     * 取消懒构建的待激活标记（section 已不在任何激活范围时调用）。
     * 不影响已开始的构建作业；构建完成后因标记已清除而不会自动加入物理世界。
     */
    fun cancelPendingActivation() {
        pendingActivation = false
    }

    /**
     * 从物理世界移除section刚体
     */
    fun deactivate() {
        val bodyToRemove = synchronized(activationLock) {
            pendingActivation = false
            val body = physicsBody
            if (!isActive || body == null) {
                isActive = false
                return
            }
            isActive = false
            body
        }
        // 不在调用线程凭 bodyToRemove.isInWorld 早退：若上一拍的 addPhysicsBody 仍在队列中，
        // 跳过 remove 会导致 add 执行后在物理世界残留 isActive==false 的僵尸刚体。
        physicsLevel.mcLevel.removePhysicsBody(bodyToRemove)
    }

    /**
     * 获取指定世界位置的方块状态(物理线程调用)
     */
    fun getBlockState(worldPos: BlockPos): BlockState? {
        if (isEmpty() || snapshotForCollision == null || snapshotForCollision?.isEmpty() == true) return null
        return getBlockSnapshot(worldPos)?.state
    }

    /**
     * 获取指定世界位置的方块信息(物理线程调用)
     */
    fun getBlockSnapshot(worldPos: BlockPos): SectionSnapshot.BlockSnapshot? {
        if (isEmpty() || snapshotForCollision == null || snapshotForCollision?.isEmpty() == true) return null
        return snapshotForCollision!!.getBlockSnapshotFromWorld(worldPos)
    }

    /**
     * 根据碰撞点获取方块位置
     */
    fun getBlockPosFromContactPoint(worldContactPoint: Vector3f, normal: Vector3f, distance: Float): BlockPos {
        val pos = worldContactPoint.add(normal.mult(distance))
        return BlockPos(
            floor(pos.x.toDouble()).toInt(),
            floor(pos.y.toDouble()).toInt(),
            floor(pos.z.toDouble()).toInt()
        )
    }

    /**
     * 标记指定位置的方块为已移除(物理线程调用)
     */
    fun markRemoved(worldPos: BlockPos) {
        if (isEmpty() || snapshotForCollision == null || snapshotForCollision?.isEmpty() == true) return
        if (isRemoved(worldPos)) return
        val pos = snapshotForCollision!!.getRelativePos(worldPos)
        val index = SectionSnapshot.getIndexFromRelativePos(pos.x, pos.y, pos.z)
        snapshotForCollision!!.blockSnapshots[index] = null
    }

    /**
     * 判断指定位置的方块是否已被标记移除(物理线程调用)
     */
    fun isRemoved(worldPos: BlockPos): Boolean {
        if (isEmpty() || snapshotForCollision == null || snapshotForCollision?.isEmpty() == true) return true
        return snapshotForCollision!!.getBlockSnapshotFromWorld(worldPos) == null
    }

    /**
     * 清理资源
     */
    fun destroy() {
        cancelBuild()
        pendingActivation = false
        destroyPhysicsBody()
        snapshotForBuild = null
        snapshotForCollision = null
        fluidIndexRef = null
        syncedMainHoles = null
        pendingPhysicsHoles = null
        collisionHalfMasksForBuild = null
        lastSlipEpoch = Int.MIN_VALUE
    }

    // ==================== 微体素空洞伴随状态（独立于 SectionSnapshot） ====================

    /** 物理线程：判断该方块是否存在主线程已同步或本步新挖的微体素损伤。 */
    fun hasVoxelDamage(worldPos: BlockPos): Boolean {
        val localIdx = SectionSnapshot.getIndexFromRelativePos(
            worldPos.x and 15,
            worldPos.y and 15,
            worldPos.z and 15
        )
        return hasVoxelDamageAtIndex(localIdx)
    }

    internal fun hasVoxelDamageAtIndex(blockLocalIndex: Int): Boolean {
        val main = syncedMainHoles
        if (main != null && main.containsKey(blockLocalIndex)) return true
        val pending = pendingPhysicsHoles
        return pending != null && pending.containsKey(blockLocalIndex)
    }

    /** 物理线程：综合 `syncedMainHoles | pendingPhysicsHoles` 判断单个微体素是否已被挖空（零分配）。 */
    internal fun isVoxelHoleBitSet(blockLocalIndex: Int, voxelIndex: Int): Boolean {
        val word = voxelIndex ushr 6
        val bit = 1L shl (voxelIndex and 63)
        val mainMask = syncedMainHoles?.get(blockLocalIndex)
        if (mainMask != null && (mainMask[word] and bit) != 0L) return true
        val pendingMask = pendingPhysicsHoles?.get(blockLocalIndex)
        return pendingMask != null && (pendingMask[word] and bit) != 0L
    }

    internal fun getSyncedMainMask(blockLocalIndex: Int): LongArray? = syncedMainHoles?.get(blockLocalIndex)

    internal fun getPendingPhysicsMask(blockLocalIndex: Int): LongArray? = pendingPhysicsHoles?.get(blockLocalIndex)

    /** 物理线程：将本步预测性挖掘掩码 OR 进 `pendingPhysicsHoles`，返回新增实心微体素数。 */
    internal fun mergePendingPhysicsCarve(
        blockLocalIndex: Int,
        deltaMask: LongArray,
        originalSolid: LongArray
    ): Int {
        val mainMask = syncedMainHoles?.get(blockLocalIndex)
        var pendingMap = pendingPhysicsHoles
        var pendingMask = pendingMap?.get(blockLocalIndex)
        var newlyCarved = 0
        for (w in 0 until VoxelBitMath.WORD_COUNT) {
            val effective = deltaMask[w] and originalSolid[w]
            if (effective == 0L) continue
            val existing = (mainMask?.get(w) ?: 0L) or (pendingMask?.get(w) ?: 0L)
            val added = effective and existing.inv()
            if (added != 0L) {
                if (pendingMap == null) {
                    pendingMap = Int2ObjectOpenHashMap()
                    pendingPhysicsHoles = pendingMap
                }
                if (pendingMask == null) {
                    pendingMask = LongArray(VoxelBitMath.WORD_COUNT)
                    pendingMap.put(blockLocalIndex, pendingMask)
                }
                pendingMask[w] = pendingMask[w] or added
                newlyCarved += java.lang.Long.bitCount(added)
            }
        }
        return newlyCarved
    }

    /** 主线程空闲窗口：替换权威空洞快照并清空上一帧物理预测累积。 */
    internal fun replaceSyncedMainHoles(newMainHoles: Int2ObjectOpenHashMap<LongArray>?) {
        syncedMainHoles = newMainHoles
        pendingPhysicsHoles?.clear()
    }

    private fun destroyPhysicsBody(preserveActivationIntent: Boolean = false) {
        val bodyToRemove = synchronized(activationLock) {
            val keep = preserveActivationIntent && (isActive || pendingActivation)
            pendingActivation = keep
            isActive = false
            collisionShape = null
            val body = physicsBody
            physicsBody = null
            body
        }
        if (bodyToRemove != null) {
            physicsLevel.mcLevel.removePhysicsBody(bodyToRemove)
        }
    }

    /**
     * 检查section是否为空（没有碰撞体积）
     */
    fun isEmpty(): Boolean = collisionShape == null

    /**
     * 判断该 section 是否不包含任何有碰撞体积的方块（纯空气、纯流体或仅无碰撞方块）。
     *
     * 基于构建快照判断：快照由 [startAsyncBuild] / [startAsyncUpdate] 在主线程同步写入，
     * 因此在构建完成前也能可靠区分 "无固体（无支撑需求）" 与 "尚未构建完成"。
     *
     * 判据必须是 `hasSolid` 而不是 `isEmpty()`：纯水 section 有流体通道内容，不再是 EMPTY，
     * 但它永远不会 build（`buildCollisionShape()` 早退），若用 `isEmpty()` 判定会让
     * `isTerrainReady()` 恒为 false ⇒ 载具被判为"地形未就绪"而卡住。
     */
    fun hasNoCollisionBlocks(): Boolean {
        val snapshot = snapshotForBuild ?: return true
        return snapshot.hasSolid != true
    }

    /**
     * 仅刷新 snapshot 中的 slip，不触发 shape 重建和刚体重建
     */
    fun refreshSlipIfNeeded(epoch: Int) {
        if (lastSlipEpoch == epoch) return
        val snapshot = snapshotForCollision
        // 纯流体 section 的 blockSnapshots 是全 null 的共享只读数组，
        // 下面的循环只会空转 4096 次，直接跳过。
        if (snapshot == null || snapshot.isEmpty() || !snapshot.hasSolid) {
            lastSlipEpoch = epoch
            return
        }

        val snapshots = snapshot.blockSnapshots
        for (index in snapshots.indices) {
            val blockSnapshot = snapshots[index] ?: continue
            val relativePos = SectionSnapshot.getRelativePosFromIndex(index)
            val worldPos = snapshot.getWorldPos(relativePos)
            val newSlip = BlockCollisionUtil.getSlip(chunk, blockSnapshot.state, worldPos)
            if (newSlip != blockSnapshot.slip) {
                snapshots[index] = blockSnapshot.withSlip(newSlip)
            }
        }
        lastSlipEpoch = epoch
    }

    private fun replaceCollisionSnapshot(source: SectionSnapshot?) {
        snapshotForCollision = source?.copy()
        lastSlipEpoch = Int.MIN_VALUE
    }
}
