package cn.solarmoon.spark_core.physics.level

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.SparkCoreConfig
import cn.solarmoon.spark_core.event.PhysicsEntityTickEvent
import cn.solarmoon.spark_core.event.PhysicsLevelTickEvent
import cn.solarmoon.spark_core.event.PhysicsSnapshotReadyEvent
import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.body.*
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms
import cn.solarmoon.spark_core.physics.platform.PlatformContacts
import cn.solarmoon.spark_core.physics.platform.PlatformTerrain
import cn.solarmoon.spark_core.physics.platform.PlatformReactions
import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import cn.solarmoon.spark_core.physics.terrain.FluidSample
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection
import cn.solarmoon.spark_core.physics.terrain.voxel.PhysicsTerrainVoxels
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import cn.solarmoon.spark_core.util.*
import com.jme3.bullet.CollisionSpace
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.PhysicsTickListener
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.joints.New6Dof
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.bullet.util.NativeLibrary
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraftforge.common.MinecraftForge
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

abstract class PhysicsLevel(
    val name: String,
    open val mcLevel: Level,
    open val baseStep: Int = 5,
    /** 单线程模式：物理计算在主线程同步执行，不创建独立协程。调试/兼容性诊断用。 */
    val singleThreadMode: Boolean = false,
) : AutoCloseable, TaskSubmitOffice, PhysicsTickListener {

    companion object {
        /** 主线程tick预算时间（纳秒），MC为20Hz → 50ms，留出一些线程调度和数据同步余量 */
        const val TICK_BUDGET_NS = 45_000_000L

        /** 目标每tick时间（纳秒），MC为20Hz → 50ms，留出一些线程调度和数据同步余量 */
        const val TICK_TARGET_NS = 45_000_000L

        /** 降频阈值：超过预算的比例 */
        const val OVERLOAD_THRESHOLD_RATIO = 0.9  // 90%预算开始降频

        /** 升频阈值：低于预算的比例 */
        const val RECOVER_THRESHOLD_RATIO = 0.5  // 50%预算以下尝试升频

        /** 快速响应系数：负载上升时靠近新值 */
        private const val ATTACK_ALPHA = 0.9

        /** 缓慢恢复系数：负载下降时回落 */
        private const val DECAY_ALPHA = 0.5
    }

    val tps = baseStep * 20

    /** 同步推进时，主线程等本轮结束再继续。物理世界仍由原线程持有。 */
    open val lockstep: Boolean = false

    /** 当前动态步进次数 */
    @Volatile
    var dynamicRepeat = baseStep

    val defaultMinStep: Int = 1

    /** 允许的最小每tick步进次数（可运行时调整） */
    @Volatile
    var minStep: Int = defaultMinStep
        set(value) {
            field = value.coerceAtLeast(1)
            if (dynamicRepeat < field) dynamicRepeat = field
        }

    /** 允许的最大每tick步进次数（可运行时调整） */
    @Volatile
    var maxStep: Int = baseStep
        set(value) {
            field = value.coerceAtLeast(minStep)
            if (dynamicRepeat > field) dynamicRepeat = field
        }

    val defaultMaxStep: Int = baseStep

    /** 平滑步进时间：过去约n跳的平均值 */
    private var smoothedStepTime = TICK_BUDGET_NS.toDouble()

    /** 调整冷却：修改频率后至少等待多少tick才能再次修改 */
    private var adjustmentCooldown = 0

    /** 目标步进时间：完成一轮物理计算的目标用时, 设为0以尽可能快速完成，更新之间不插入休眠 */
    var targetStepTime = 0L

    // 协程配置（restart 时会重建，故为可空 var）
    private var dispatcher: ExecutorCoroutineDispatcher? = null
    private var physicsJob: Job? = null
    private val restartRequested = AtomicBoolean(false)
    @Volatile
    private var runtimeReady = false

    // 状态管理
    private val stateFlow = MutableStateFlow(PhysicsLevelState.IDLE)
    val state = stateFlow.asStateFlow()
    private val crashCount = AtomicInteger(0)
    @Volatile
    override var tickCount: Int = 0

    // 常规异步请求只传 null。同步请求自带完成通知，不能误收前一轮或重启前的信号。
    private val physicsTickChannel = Channel<CompletableFuture<Unit>?>(Channel.CONFLATED)

    // 运行时数据
    private var snapshot: WorldSnapshot? = null

    /** 由维度主线程创建和更新，实时物理线程重启时保留同一实例。 */
    val worldSnapshot: WorldSnapshot
        get() = checkNotNull(snapshot) { "物理快照世界未启动或已关闭" }

    lateinit var world: PhysicsWorld
        private set
    val hostManager = ConcurrentHashMap<PhysicsHost, MutableMap<String, PhysicsCollisionObject>>()
    override val taskState = TaskSubmitState()
    @Volatile
    var lastStepTickTime = 0L
    @Volatile
    var lastPhysicsTickTime = System.nanoTime()
    var overloadWarnCooldown = 0

    /**
     * 因上一轮物理仍在运行而被整段丢弃的 [requestStep] 次数（累计）。
     *
     * <p>被丢弃的那一 tick 不会执行快照同步、[dynamicRepeat] 次步进与地形更新，是一次真实的仿真掉步，
     * 因此单独计数：它既不会被 [tickCount] 反映，也不会体现在 [lastStepTickTime] 上。</p>
     */
    @Volatile
    var skippedRequests = 0L
        private set

    /** 连续被丢弃的请求次数；成功执行一轮后清零。 */
    @Volatile
    var consecutiveSkips = 0
        private set

    var entities = listOf<Entity>()
        private set

    //地形碰撞相关
    lateinit var terrainManager: PhysicsChunkManager
    internal var platformTerrain: PlatformTerrain? = null
        private set
    private var unregisterPlatforms: (() -> Unit)? = null
    @Volatile
    internal var platformContacts: PlatformContacts? = null
    private var roundSteps = 1
    private var roundIndex = 0
    lateinit var blockShapeManager: BlockShapeManager
    /** 物理线程专用地形微体素读写入口（投射物穿透查询与预测性挖掘）。 */
    lateinit var terrainVoxels: PhysicsTerrainVoxels

    // ========== 流体查询便捷转发（物理线程调用，语义见 PhysicsChunkManager） ==========

    /** 采样某点的流体状态；null = 该点无流体。 */
    fun sampleFluid(x: Double, y: Double, z: Double): FluidSample? =
        terrainManager.sampleFluid(x, y, z)

    /** 该点是否浸没在流体中。 */
    fun isSubmerged(x: Double, y: Double, z: Double): Boolean =
        terrainManager.isSubmerged(x, y, z)

    /**
     * 批量流体采样（**推荐路径**，逐点调用请使用它而不是多次 [sampleFluid]）。
     *
     * @param points `[x0,y0,z0, x1,y1,z1, ...]`
     * @param outIds 输出 fluid 全局 id，-1 = 无
     * @param outSy  输出液面世界 Y，无则 `Float.NEGATIVE_INFINITY`
     * @return 命中数量
     */
    fun sampleFluidBatch(points: DoubleArray, outIds: IntArray, outSy: FloatArray): Int =
        terrainManager.sampleFluidBatch(points, outIds, outSy)

    suspend fun CoroutineScope.run() {
        while (isActive) {
            completeRequest(physicsTickChannel.receive()) { stepPhysics() }
        }
    }

    /** 物理线程发生异常时通知等待者，并交由协程异常处理器处理。 */
    private inline fun completeRequest(done: CompletableFuture<Unit>?, action: () -> Unit) {
        try {
            action()
            done?.complete(Unit)
        } catch (error: Throwable) {
            done?.completeExceptionally(error)
            throw error
        }
    }

    /** 只在同步模式等待。物理回调可向主线程排队，但不能反向等待主线程。 */
    private inline fun dispatchPhysics(stage: String, submit: (CompletableFuture<Unit>?) -> Unit) {
        val done = if (lockstep) CompletableFuture<Unit>() else null
        submit(done)
        if (done == null) return
        try {
            done.get(30, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: TimeoutException) {
            throw IllegalStateException("$name $stage 超时，维度 ${mcLevel.dimension().location()}，物理步 $tickCount", error)
        }
    }

    /**
     * 同步执行一轮物理步进（dynamicRepeat 次 world.update()）。
     * 单线程模式下由 requestStep() 直接调用，多线程模式下由 run() 循环内调用。
     */
    private fun stepPhysics() {
        val fixedStep = 1f / tps
        val ticker = System.nanoTime()
        stateFlow.value = PhysicsLevelState.RUNNING
        try {
            runStepRound(fixedStep, ticker)
            crashCount.set(0)
        } catch (error: Throwable) {
            // 在发布 IDLE 之前禁止下一次快照同步，不让主线程读到异常退出的实时世界。
            if (!singleThreadMode) runtimeReady = false
            throw error
        } finally {
            stateFlow.value = PhysicsLevelState.IDLE
        }
    }

    /**
     * 物理线程执行一轮步进，整轮使用相同的子步数，调用方在 finally 中恢复状态。
     * @param fixedStep 单个子步的时长，单位为秒
     * @param ticker 本轮计时起点，单位为纳秒
     */
    private fun runStepRound(fixedStep: Float, ticker: Long) {
        val stepSleepTime = if (targetStepTime > 0) {
            // 仅当设置了目标步进时间才插入休眠（targetStepTime=0 表示尽可能快完成，不休眠）
            ((targetStepTime - smoothedStepTime) / dynamicRepeat).toLong().coerceAtLeast(0L)
        } else {
            0L
        }
        // 动态步进次数
        roundSteps = dynamicRepeat
        repeat(roundSteps) { stepIndex ->
            roundIndex = stepIndex
            tickCount++
            world.update(fixedStep, 0, false, true, false, true)

            // 计算当前步的休眠时间（除了最后一步）
            if (stepSleepTime > 0 && stepIndex < dynamicRepeat - 1) {
                // 单线程模式用 Thread.sleep 替代协程 delay
                Thread.sleep(stepSleepTime / 1_000_000) // 转换为毫秒
            }
            // ===== 动态调节逻辑 =====
            lastPhysicsTickTime = System.nanoTime()
            // 实时更新整轮已用时间（含当前步），供调节逻辑使用，避免滞后一tick
            lastStepTickTime = System.nanoTime() - ticker
            // 扣除当前步之前已插入的休眠时间，得到纯物理计算耗时
            val currentMs = (lastStepTickTime - stepSleepTime * stepIndex).toDouble()
            smoothedStepTime = if (currentMs > smoothedStepTime) {
                // 负载上升：快速跟随 (Attack)
                (ATTACK_ALPHA * currentMs) + (1.0 - ATTACK_ALPHA) * smoothedStepTime
            } else {
                // 负载下降：缓慢回落 (Decay)
                (DECAY_ALPHA * currentMs) + (1.0 - DECAY_ALPHA) * smoothedStepTime
            }
            if (adjustmentCooldown > 0) {
                adjustmentCooldown--
            } else {
                val overloadThreshold = (TICK_BUDGET_NS * OVERLOAD_THRESHOLD_RATIO).toLong()
                val recoveryThreshold = (TICK_BUDGET_NS * RECOVER_THRESHOLD_RATIO).toLong()
                when {
                    smoothedStepTime > overloadThreshold && dynamicRepeat > minStep -> {
                        dynamicRepeat--
                        adjustmentCooldown = 20 // 降频后观察1秒（20tick）再做决定
                        SparkCore.LOGGER.warn(
                            "{} physics overload detected, step reduced to {}",
                            name,
                            dynamicRepeat
                        )
                    }

                    smoothedStepTime < recoveryThreshold && dynamicRepeat < maxStep -> {
                        dynamicRepeat++
                        adjustmentCooldown = 20
                        SparkCore.LOGGER.warn(
                            "{} physics recovered, step increased to {}",
                            name,
                            dynamicRepeat
                        )
                    }
                }
            }
        }
        // 整轮计算完成（lastStepTickTime 已在循环内实时更新，这里保持最终值一致）
    }

    /**
     * 维度主线程每 tick 请求一轮物理更新。单线程模式直接执行，多线程模式交给物理线程，
     * 启用 [lockstep] 时等本轮所有子步和 POST 回调结束再返回。
     *
     * 上一次请求的步进如果还没跑完，本次请求整段作废：快照同步、[dynamicRepeat] 次步进与地形更新
     * 都不执行，只累加 [skippedRequests] / [consecutiveSkips] 并按冷却告警。这是唯一的掉步路径，
     * [PhysicsBodyState.transform] 也因此会比网络 tick 慢一拍——诊断方读这两个计数即可判断，
     * 不必从位姿是否变化反推。
     */
    fun requestStep() {
        if (restartRequested.getAndSet(false)) {
            stopRuntime()
            worldSnapshot.reset()
            startRuntime()
            return
        }
        if (!runtimeReady) return
        // 冷却在两条路径上都衰减：连续掉步期间若只让失败分支衰减，恢复后会把积攒的间隔一次刷完
        if (overloadWarnCooldown > 0) overloadWarnCooldown--
        // 物理线程仍在跑：本轮请求整段丢弃——快照同步、dynamicRepeat 次步进与地形更新都不执行。
        // 这是"真正的过载"，也是唯一会掉步的分支，所以计数与告警都放在这里。
        if (stateFlow.value == PhysicsLevelState.RUNNING) {
            skippedRequests++
            consecutiveSkips++
            if (overloadWarnCooldown <= 0) {
                SparkCore.LOGGER.warn(
                    "{} tick {} overdue: previous round still running {}ms after its last step, " +
                        "this tick's {} steps skipped ({} skipped total, {} in a row, {} rigid bodies, {} chunks loaded)",
                    name,
                    tickCount,
                    (System.nanoTime() - lastPhysicsTickTime) / 1_000_000,
                    dynamicRepeat,
                    skippedRequests,
                    consecutiveSkips,
                    world.countRigidBodies(),
                    mcLevel.chunkSource.loadedChunksCount
                )
                overloadWarnCooldown = 100
            }
            return
        }
        if (!runtimeReady) return // 物理线程可能刚在上面的状态检查前异常退出。
        consecutiveSkips = 0
        // 上一轮跑完了但很慢：与降频判据用同一把尺子（smoothedStepTime 对 TICK_BUDGET_NS），
        // 而不是另一套硬编码阈值，否则告警会比降频晚一档、且随单轮抖动
        if (smoothedStepTime >= TICK_BUDGET_NS * OVERLOAD_THRESHOLD_RATIO && overloadWarnCooldown <= 0) {
            SparkCore.LOGGER.warn(
                "{} tick {} slow: {}ms smoothed, speed {}%, rigid body in world: {} with {}, while {} chunks loaded.",
                name,
                tickCount,
                (smoothedStepTime / 1_000_000).toInt(),
                dynamicRepeat * 100 / baseStep,
                world.countRigidBodies(),
                terrainManager.getStats(),
                mcLevel.chunkSource.loadedChunksCount
            )
            overloadWarnCooldown = 100
        }
        // 保存当前tick的实体列表
        entities = requestEntities()
        // 先排空上一物理步投射物提交的微体素挖掘，使后续主线程爆炸/光束立刻看到最新弹孔
        val serverLevel = mcLevel as? ServerLevel
        if (serverLevel != null) {
            VoxelCarveCollector.drainPending(serverLevel)
        }
        // 收集所有需要激活地形的刚体的包围盒
        val buildBoxes = mutableListOf<AABB>()
        val activationBoxes = mutableListOf<AABB>()
        val platformBoxes = platformTerrain?.let { mutableListOf<AABB>() }
        val movingTerrainEnabled = platformBoxes != null && world.isOverlapFilterEnabled

        // 遍历所有碰撞对象，更新其状态
        world.forEachCollisionObject {
            it.triggerEvent(PhysicsBodyEvent.Tick)
            val state = it.bodyState
            state.update()
            // 收集所有需要激活地形的刚体的包围盒
            val owner = it.owner
            val controlsMotion = movingTerrainEnabled && owner !is PhysicsChunkSection && PlatformTerrain.accepts(it)
            if (owner is RigidBodyEntity && owner.body === it) owner.movingTerrainControlled = controlsMotion
            if (!it.isStatic && owner !is PhysicsChunkSection) {
                // 仅与地形碰撞组的刚体才驱动地形构建/激活（载具、物理实体等）
                // 玩家默认刚体不碰撞地形（见 CollisionFuncApplier），也不应驱动物理地形加载
                if (it.collideWithGroups and CollisionGroups.TERRAIN != 0)
                    if (owner is RigidBodyEntity && !owner.isActive) {
                        // 休眠刚体也必须保留承托它的移动甲板，直至甲板离开或卸载。
                        if (controlsMotion) platformBoxes?.add(state.absoluteAabb())
                    } else {
                        // 双精度绝对包围盒：float 的 cachedBoundingBox 在大坐标处会把盒子量化到格栅上，
                        // 导致远处地形不激活/掉出世界（决策 D4、D9）
                        var aabb = state.absoluteAabb()
                        if (it is PhysicsRigidBody) {
                            val delta = it.getLinearVelocity(null).toVec3().scale(1.5 / tps)
                            if (delta.length() < 5f)
                                aabb = aabb.expandTowards(delta)
                        }
                        buildBoxes.add(aabb)
                        activationBoxes.add(aabb)
                        if (controlsMotion) platformBoxes?.add(aabb)
                    }
            }
        }

        // 实体与骨骼跟随在 Tick 中定位。查询世界和单体缓存必须采到同一份位姿。
        worldSnapshot.syncStructure()
        worldSnapshot.syncTransform()
        worldSnapshot.update(1f / tps, 0, false, false, false, false)
        MinecraftForge.EVENT_BUS.post(PhysicsSnapshotReadyEvent(this, tickCount.toLong()))

        // 订阅者提交的地形请求在唤醒物理线程前消费。
        terrainManager.processPendingBuildRequests() // ★ API 预约请求先消费（确保物理线程 IDLE 时构建）
        terrainManager.updateWeatherSlipIfNeeded()
        // 推送本 tick 所有脏块的微体素空洞快照到物理地形
        if (serverLevel != null) {
            terrainManager.syncVoxelDamageToPhysics(serverLevel)
        }
        terrainManager.updateDirtySections()
        platformContacts?.wetness?.sample(mcLevel)
        if (platformBoxes != null) platformTerrain?.collect(platformBoxes)
        terrainManager.updateBuild(buildBoxes)
        terrainManager.updateActivation(activationBoxes)
        // 清理过期的预约调度（投射物区块加载释放）
        terrainManager.updateScheduledChunks()

        if (singleThreadMode) {
            // ★ 单线程模式：直接同步执行 stepPhysics，跳过协程路径
            stepPhysics()
        } else {
            // 发请求前即视为占用，避免下一 tick 在工作线程尚未取走请求时再次同步快照。
            stateFlow.value = PhysicsLevelState.RUNNING
            dispatchPhysics("步进") { physicsTickChannel.trySend(it).getOrThrow() }
        }
    }

    /**
     * 在 Minecraft 维度主线程创建快照并启动物理系统。
     *
     * @param onInitialized 实时世界初始化后的回调；多线程模式在物理线程执行，首次快照刷新前完成
     */
    fun start(onInitialized: (() -> Unit)? = null) {
        check(snapshot == null) { "物理系统已经启动" }
        // 构造 Bullet 空间会改写当前线程的默认空间；快照只应通过显式引用查询。
        val previousSpace = CollisionSpace.getCollisionSpace()
        snapshot = try {
            WorldSnapshot()
        } finally {
            CollisionSpace.setLocalThreadPhysicsSpace(previousSpace)
        }
        crashCount.set(0)
        startRuntime(onInitialized)
    }

    /**
     * 主线程绑定平台引擎并启动物理世界。
     * @param onInitialized 世界初始化完成时在物理线程执行的回调，可为空
     */
    private fun startRuntime(onInitialized: (() -> Unit)? = null) {
        val level = mcLevel as? ServerLevel
        val source = MovingPlatforms.source
        if (level != null && source != null) {
            // 显式冲量与地形采样独立，按维度绑定 VS 物理回调。
            val reactions = PlatformReactions(SparkCoreConfig.PLATFORM_CONTACT_IMPULSE_SCALE.get())
            reactions.applySafely { unregisterPlatforms = source.listen(level, reactions) }
            if (SparkCoreConfig.PLATFORM_COLLISIONS_ENABLED.get()) {
                platformTerrain = PlatformTerrain(this, level, source, reactions.takeIf { it.contactScale > 0.0 })
            }
        }
        PhysicsRigidBody.logger2.setLevel(java.util.logging.Level.WARNING) // 防止创建log刷屏
        New6Dof.logger2.setLevel(java.util.logging.Level.WARNING)
        SparkCore.LOGGER.info(
            "启动物理线程：{}，线程数：{}/{}, threadSafe:{}, Debug:{}, doublePrecision:{}, singleThread:{}, lockstep:{}",
            name,
            Runtime.getRuntime().availableProcessors(),
            NativeLibrary.countThreads(),
            NativeLibrary.isThreadSafe(),
            NativeLibrary.isDebug(),
            NativeLibrary.isDoublePrecision(),
            singleThreadMode,
            lockstep
        )

        fun initialize() {
            world = PhysicsWorld(this@PhysicsLevel)
            terrainManager = PhysicsChunkManager(this@PhysicsLevel)
            blockShapeManager = BlockShapeManager(this@PhysicsLevel)
            terrainVoxels = PhysicsTerrainVoxels(this@PhysicsLevel)
            onInitialized?.invoke()
            runtimeReady = true
        }

        if (singleThreadMode) {
            initialize()
        } else {
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, name).apply {
                    isDaemon = true
                }
            }.asCoroutineDispatcher()
            dispatcher = executor
            val scope = CoroutineScope(executor + CoroutineName(name) + CoroutineExceptionHandler(::handleException))
            dispatchPhysics("初始化") { ready ->
                physicsJob = scope.launch {
                    completeRequest(ready) { initialize() }
                    run()
                }
            }
        }
    }

    /**
     * 在 Minecraft 维度主线程关闭物理系统，并清理快照空间。
     */
    override fun close() {
        closeTaskOffice("PhysicsLevel '$name' closed")
        val closingSnapshot = snapshot ?: return
        stopRuntime()
        restartRequested.set(false)
        closingSnapshot.destroy()
        snapshot = null
    }

    /** 主线程等待物理线程退出，解除平台监听并释放本轮物理世界资源。 */
    private fun stopRuntime() {
        // 先等最后一个 native 步进返回，再移除刚体和地形；不能只取消协程后立即清理。
        physicsJob?.let { job -> runBlocking { job.cancelAndJoin() } }
        physicsJob = null
        dispatcher?.close()
        dispatcher = null
        runtimeReady = false
        physicsTickChannel.tryReceive() // 丢弃旧循环未消费的请求，不能给新世界多跑一步。
        stateFlow.value = PhysicsLevelState.IDLE

        MovingPlatforms.guarded { unregisterPlatforms?.invoke() }
        unregisterPlatforms = null
        platformTerrain?.stop()
        platformTerrain = null
        platformContacts = null
        if (::terrainManager.isInitialized) terrainManager.destroy()
        if (::blockShapeManager.isInitialized) blockShapeManager.clear()
        if (::world.isInitialized) world.destroy()
        hostManager.clear()
    }

    /**
     * 请求在下一个 Minecraft 维度 tick 重启实时物理线程，保留快照空间。
     * 可从物理线程调用；单线程模式不支持重启。
     */
    fun restart() {
        if (singleThreadMode) {
            SparkCore.LOGGER.warn(
                "{} 单线程模式下不支持自动重启，跳过 restart()",
                name
            )
            return
        }
        restartRequested.set(true)
    }

    /**
     * 物理线程在接触求解前同步运动地形并分发预步事件。
     * @param space 当前实时空间
     * @param timeStep 子步时长，单位为秒
     */
    override fun prePhysicsTick(space: PhysicsSpace, timeStep: Float) {
        platformTerrain?.beforeStep(roundIndex, roundSteps)
        world.needsSolvedEvents = false
        world.forEachCollisionObject { pco ->
            pco.isColliding = false
            pco.triggerEvent(PhysicsBodyEvent.PhysicsTick.Pre())
            if (!world.needsSolvedEvents && pco.hasSolvedListeners) world.needsSolvedEvents = true
        }
        MinecraftForge.EVENT_BUS.post(PhysicsLevelTickEvent.Pre(this))
        processTasks(PPhase.ALL)
        processTasks(PPhase.PRE)

        entities.forEach {
            MinecraftForge.EVENT_BUS.post(PhysicsEntityTickEvent(it))
        }
    }

    /**
     * 物理线程先读取本步平台接触，再向刚体分发求解结果。
     * @param space 当前实时空间
     * @param timeStep 子步时长，单位为秒
     */
    override fun physicsTick(space: PhysicsSpace, timeStep: Float) {
        val feedback = platformTerrain?.reactions
        world.readSolvedContacts(platformContacts, feedback)
        if (roundIndex == roundSteps - 1) feedback?.publish()
        world.forEachCollisionObject { pco ->
            pco.triggerEvent(PhysicsBodyEvent.PhysicsTick.Post())
        }
        MinecraftForge.EVENT_BUS.post(PhysicsLevelTickEvent.Post(this))
        processTasks(PPhase.ALL)
        processTasks(PPhase.POST)
    }

    /**
     * 物理循环异常时停止同步，通知主线程决定是否重启。
     */
    protected fun handleException(@Suppress("UNUSED_PARAMETER") context: CoroutineContext, exception: Throwable) {
        runtimeReady = false
        SparkCore.LOGGER.error("物理线程崩溃！尝试重启...", exception)
        if (crashCount.incrementAndGet() < 3) {
            restart()
        } else {
            SparkCore.LOGGER.error("物理线程连续崩溃，停止恢复！")
        }
    }

    abstract fun requestEntities(): List<Entity>

}
