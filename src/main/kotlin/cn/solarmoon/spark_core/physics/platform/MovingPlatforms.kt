package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.api.physicsLevelOrNull
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.util.PPhase
import cn.solarmoon.spark_core.util.TaskSubmitOffice
import com.jme3.bullet.collision.PhysicsCollisionObject
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage
import io.github.sweetzonzi.voxel_carve.api.VoxelRaySlice
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Predicate

/** 主线程借用的平台实例。区块读取器只允许访问属于该实例的已加载区块。 */
internal class PlatformView(
    val instance: Any,
    val frame: PlatformFrame,
    private val bounds: AABB,
    val chunk: (x: Int, z: Int) -> LevelChunk?
) {
    /**
     * 主线程在平台的存储空间遍历方块。相邻方块共用一次区块归属检查。
     * @param level 平台所属维度
     * @param from 世界起点，单位为格
     * @param to 世界终点，单位为格
     * @param ignore 返回 true 时继续检测
     * @return 该平台的首个碰撞形状命中，未命中返回 null
     */
    fun clip(level: Level, from: Vec3, to: Vec3, ignore: Predicate<BlockState>): PlatformHit? {
        val window = bounds.inflate(1.0)
        val start = frame.toLocal(if (window.distanceToSqr(from) == 0.0) from else window.clip(from, to).orElse(null) ?: return null)
        val end = frame.toLocal(if (window.distanceToSqr(to) == 0.0) to else window.clip(to, from).orElse(null) ?: return null)
        val clipContext = ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, null)
        var x = Int.MIN_VALUE
        var z = Int.MIN_VALUE
        var current: LevelChunk? = null
        return BlockGetter.traverseBlocks<PlatformHit?, PlatformView>(start, end, this, { platform, pos ->
            if (pos.x shr 4 != x || pos.z shr 4 != z) {
                x = pos.x shr 4
                z = pos.z shr 4
                current = MovingPlatforms.guarded { platform.chunk(x, z) }
            }
            val state = current?.getBlockState(pos) ?: return@traverseBlocks null
            if (state.isAir || ignore.test(state)) return@traverseBlocks null
            val shape = try {
                clipContext.getBlockShape(state, level, pos)
            } catch (error: Exception) {
                MovingPlatforms.warn("方块碰撞形状", "$state @ $pos", error)
                return@traverseBlocks null
            } catch (error: LinkageError) {
                MovingPlatforms.warn("方块接口链接", "$state @ $pos", error)
                return@traverseBlocks null
            }
            val hit = level.clipWithInteractionOverride(start, end, pos.immutable(), shape, state) ?: return@traverseBlocks null
            PlatformHit(frame, hit, state)
        }, { null })
    }

    /**
     * 主线程在区块平台的存储空间按 16³ 微体素切片遍历，裁剪线段到平台包围盒并逐格核实区块归属。
     */
    fun walkSlices(level: Level, from: Vec3, to: Vec3, probeRadius: Float, visitor: PlatformSliceVisitor) {
        val margin = 1.0 + probeRadius.coerceAtLeast(0f).toDouble()
        val window = bounds.inflate(margin)
        val clippedStart = if (window.distanceToSqr(from) == 0.0) from else window.clip(from, to).orElse(null) ?: return
        val clippedEnd = if (window.distanceToSqr(to) == 0.0) to else window.clip(to, from).orElse(null) ?: return
        if (clippedStart.distanceToSqr(clippedEnd) <= 1e-12) return
        val offset = from.distanceTo(clippedStart)
        val localStart = frame.toLocal(clippedStart)
        val localEnd = frame.toLocal(clippedEnd)
        var cachedX = Int.MIN_VALUE
        var cachedZ = Int.MIN_VALUE
        var cachedOwned = false
        TerrainVoxelDamage.walkSolidSlices(level, localStart, localEnd, probeRadius) { slice ->
            var owned = false
            val count = slice.entryCount()
            for (i in 0 until count) {
                val bp = slice.blockPos(i)
                val cx = bp.x shr 4
                val cz = bp.z shr 4
                if (cx != cachedX || cz != cachedZ) {
                    cachedX = cx
                    cachedZ = cz
                    cachedOwned = MovingPlatforms.guarded { chunk(cx, cz) } != null
                }
                if (cachedOwned) {
                    owned = true
                    break
                }
            }
            if (!owned) true else visitor.visit(frame, offset, localStart, localEnd, slice)
        }
    }
}

/** 主线程遍历区块平台 16³ 微体素切片的回调接口。 */
fun interface PlatformSliceVisitor {
    /**
     * @param frame 当前区块平台快照（{@code frame.entityId == null}）
     * @param worldDistanceOffset 裁剪起点相对原始射线起点的世界距离（格）
     * @param localStart 裁剪起点在平台局部存储空间的坐标（格）
     * @param localEnd 裁剪终点在平台局部存储空间的坐标（格）
     * @param slice 当前局部微体素切片
     * @return 返回 false 提前终止当前平台的切片遍历
     */
    fun visit(frame: PlatformFrame, worldDistanceOffset: Double, localStart: Vec3, localEnd: Vec3, slice: VoxelRaySlice): Boolean
}

/** 主线程按装置本地坐标冻结方块和碰撞形状。位姿每刻更新，方块表仅在结构失效时重建。 */
internal class ContraptionView(
    var frame: PlatformFrame?,
    val bounds: AABB,
    val states: Map<BlockPos, BlockState>,
    val shapes: Map<BlockPos, VoxelShape>,
    val installed: AtomicBoolean
) {
    /** 主线程在装置局部空间按射线顺序检查碰撞形状，跳过过滤器指定的方块，未命中返回 null。 */
    fun clip(from: Vec3, to: Vec3, ignore: Predicate<BlockState>): PlatformHit? {
        val frame = frame ?: return null
        // 长射线只遍历装置附近的局部方格，保留一格余量供边界面求交。
        val window = bounds.inflate(1.0)
        val start = frame.toLocal(if (window.distanceToSqr(from) == 0.0) from else window.clip(from, to).orElse(null) ?: return null)
        val end = frame.toLocal(if (window.distanceToSqr(to) == 0.0) to else window.clip(to, from).orElse(null) ?: return null)
        return BlockGetter.traverseBlocks<PlatformHit?, ContraptionView>(start, end, this, { view, pos ->
            val shape = view.shapes[pos] ?: return@traverseBlocks null
            val state = view.states.getValue(pos)
            if (ignore.test(state)) return@traverseBlocks null
            val hit = shape.clip(start, end, pos.immutable()) ?: return@traverseBlocks null
            PlatformHit(frame, hit, state)
        }, { null })
    }
}

/** 每个加载器仅在对应物理模组存在时构造其实现。 */
internal interface PlatformSource {
    /**
     * 主线程按快照的稳定标识取得当前实例。
     * @param level 需要查询的维度
     * @param id 由本适配器生成的平台标识
     * @return 已加载平台的视图，卸载或查无此标识时为 null
     */
    fun byId(level: Level, id: String): PlatformView?

    /** 主线程按方块存储区块坐标查宿主，普通区块返回 null。 */
    fun at(level: Level, x: Int, z: Int): PlatformView?

    /** 主线程按世界范围枚举已加载平台。预约要求严格采样，任一候选查询异常均使该轮预约失败。 */
    fun intersecting(level: Level, bounds: AABB, strict: Boolean = false): Iterable<PlatformView>

    /** 主线程在预约缺块时识别船体的有效区块，跳过船厂边界内的空洞。 */
    fun isActiveChunk(view: PlatformView, x: Int, z: Int): Boolean

    /** 主线程判断区块是否为引擎保留的存储空间。 */
    fun isStorage(level: Level, x: Int, z: Int): Boolean

    /** 主线程确认世界水体在平台内是否受到遮挡。仅有明确的密封信息时返回 true。 */
    fun sealed(level: Level, pos: BlockPos): Boolean

    /**
     * 服务端主线程提交一次显式冲量。
     * @param level 目标所在的服务端维度
     * @param target 已按标识核实的当前平台
     * @param linear 世界线冲量，单位为 N·s
     * @param angular 绕当前质心的世界角冲量，单位为 N·m·s
     * @return 已施加或已交给平台物理线程时为 true
     */
    fun applyImpulse(level: ServerLevel, target: PlatformView, linear: Vec3, angular: Vec3): Boolean

    /** 服务端主线程注册该维度的反馈消费者，返回卸载时调用的解绑操作。 */
    fun listen(level: ServerLevel, reactions: PlatformReactions): () -> Unit
}

/** 平台射线命中。[localHit] 的点、面和方块坐标都在平台局部空间，[location] 和 [normal] 在世界空间。 */
class PlatformHit internal constructor(val frame: PlatformFrame, val localHit: BlockHitResult, val state: BlockState) {
    /** 平台局部方块坐标，单位为格。 */
    val localPos: BlockPos get() = localHit.blockPos
    /** 区块平台的存储坐标。实体装置没有对应的世界方块，返回 null。 */
    val storagePos: BlockPos? get() = if (frame.entityId == null) localPos else null
    /** 用于射程、距离与特效的世界命中点，单位为格。 */
    val location: Vec3 = frame.toWorld(localHit.location)
    /** 指向平台外侧的世界单位法线，允许倾斜。 */
    val normal: Vec3 = frame.toWorldDirection(Vec3.atLowerCornerOf(localHit.direction.normal))

    /**
     * 主线程在延迟处理命中前核实方块。核对实体装置快照或已加载区块的归属和方块状态。
     * @param level 将要操作方块的维度
     * @return 该方块当前的平台位姿，跨维度、宿主变化、区块卸载或状态变化时返回 null。
     *         同状态方块重放及方块实体内部数据变化需要调用方自行区分。
     */
    fun resolve(level: Level): PlatformFrame? = frame.readBlock(level, localPos) { current, actual ->
        current.takeIf { actual === state }
    }
}

/** 移动平台查询与施力入口。主线程读取逻辑世界，物理线程查询已挂载的碰撞面。 */
object MovingPlatforms {
    @Volatile
    @get:JvmSynthetic
    internal var source: PlatformSource? = null
        private set

    /** 由装置适配器在初始化时绑定。服务端与客户端的主线程各自只读写本维度的索引。 */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var contraptions: Map<Level, Map<UUID, ContraptionView>>? = null

    /** 加载器主线程在通用初始化阶段绑定已安装的可选模组。 */
    @JvmSynthetic
    internal fun initialize() {
        source = guarded { platformSource() }
    }

    /**
     * 服务端主线程向动态平台施加一次偏心冲量。按当前质心计算力臂，独立于地形采样、接触倍率和接触限幅。
     * @param level 目标所在的服务端维度
     * @param platform 用于定位目标的平台快照，可取自射线命中或支撑查询
     * @param worldPosition 世界作用点，单位为格
     * @param impulse 施加给平台的世界线冲量，单位为 N·s，无需乘步长或换算引擎质量单位
     * @return 引擎已接受或已入队时为 true。异步执行前目标失效可丢弃，调用方不应重复提交。
     *         非主线程、无效输入、静态或不支持受力的平台返回 false。
     */
    @JvmStatic
    fun applyImpulseAt(level: ServerLevel, platform: PlatformFrame, worldPosition: Vec3, impulse: Vec3): Boolean {
        if (!worldPosition.lengthSqr().isFinite()) return false
        return deliverImpulse(level, platform, impulse) { center -> worldPosition.subtract(center).cross(impulse) }
    }

    /**
     * 服务端主线程一次提交世界线冲量和绕当前质心的世界角冲量。两者独立于接触倍率和限幅。
     * @param level 目标所在的服务端维度
     * @param platform 用于定位目标的平台快照
     * @param linearImpulse 世界线冲量，单位为 N·s。传入 [Vec3.ZERO] 可只改变角动量
     * @param angularImpulse 绕质心的世界角冲量，单位为 N·m·s。传入 [Vec3.ZERO] 可只改变线动量
     * @return 已施加或已入队时为 true。两个冲量均为零、任一输入非有限或目标无法受力时返回 false。
     *         线程要求与异步交付语义同 [applyImpulseAt]。
     */
    @JvmStatic
    fun applyImpulse(level: ServerLevel, platform: PlatformFrame, linearImpulse: Vec3, angularImpulse: Vec3): Boolean =
        deliverImpulse(level, platform, linearImpulse) { angularImpulse }

    /**
     * 服务端主线程只改变平台角动量。
     * @param level 目标所在的服务端维度
     * @param platform 用于定位目标的平台快照
     * @param angularImpulse 绕质心的世界角冲量，单位为 N·m·s，无需乘步长
     * @return 同 [applyImpulse]，角冲量为零时返回 false
     */
    @JvmStatic
    fun applyTorqueImpulse(level: ServerLevel, platform: PlatformFrame, angularImpulse: Vec3): Boolean =
        applyImpulse(level, platform, Vec3.ZERO, angularImpulse)

    /**
     * 服务端主线程核实平台身份，按同一份当前位姿计算角冲量并交付两个分量。
     * @param level 目标所在的服务端维度
     * @param platform 标识目标的快照
     * @param linear 世界线冲量，单位为 N·s
     * @param angularAt 根据当前世界质心（格）给出世界角冲量（N·m·s）
     * @return 仅当校验通过且适配器接受本次请求时返回 true
     */
    private inline fun deliverImpulse(
        level: ServerLevel, platform: PlatformFrame, linear: Vec3, angularAt: (center: Vec3) -> Vec3
    ): Boolean {
        if (!level.server.isSameThread) {
            if (shouldWarn("显式冲量线程")) {
                SparkCore.LOGGER.warn("移动平台显式冲量调用线程错误：apply 接口限服务端主线程，物理线程请使用 submitImpulse 系列")
            }
            return false
        }
        if (platform.entityId != null) return false
        val linearSquared = linear.lengthSqr()
        if (!linearSquared.isFinite()) return false
        val adapter = source ?: return false
        return guarded {
            val target = adapter.byId(level, platform.id) ?: return@guarded false
            if (!target.frame.samePlatform(platform)) return@guarded false
            val angular = angularAt(target.frame.worldPivot)
            val angularSquared = angular.lengthSqr()
            angularSquared.isFinite() && (linearSquared > 0.0 || angularSquared > 0.0) &&
                adapter.applyImpulse(level, target, linear, angular)
        } == true
    }

    /**
     * 物理线程或主线程提交偏心冲量。固定作用时刻的世界力臂，主线程核实目标后交付。
     * @param level 目标服务端维度
     * @param platform 产生冲量的子步或命中时刻的平台快照
     * @param worldPosition 与快照同一时刻的世界作用点，单位为格
     * @param impulse 世界线冲量，单位为 N·s
     * @return 仅表示提交成功，最终拒绝条件同 [submitImpulse]
     */
    @JvmStatic
    fun submitImpulseAt(level: ServerLevel, platform: PlatformFrame, worldPosition: Vec3, impulse: Vec3): Boolean {
        if (!worldPosition.lengthSqr().isFinite()) return false
        val arm = worldPosition.subtract(platform.worldPivot)
        return submitImpulse(level, platform, impulse, arm.cross(impulse))
    }

    /**
     * 物理线程或主线程向维度任务队列提交一次显式冲量。调用方无需等待或重试。
     * @param level 目标服务端维度
     * @param platform 产生冲量时的平台快照
     * @param linearImpulse 世界线冲量，单位为 N·s
     * @param angularImpulse 绕快照质心的世界角冲量，单位为 N·m·s
     * @return true 仅表示进入主线程队列。无效输入、装置、缺少适配器或队列关闭返回 false。
     *         执行时目标静态、暂停、离场或身份失效会丢弃该次请求。
     */
    @JvmStatic
    fun submitImpulse(level: ServerLevel, platform: PlatformFrame, linearImpulse: Vec3, angularImpulse: Vec3): Boolean {
        if (platform.entityId != null || source == null) return false
        val linear = linearImpulse.lengthSqr()
        val angular = angularImpulse.lengthSqr()
        if (!linear.isFinite() || !angular.isFinite() || (linear == 0.0 && angular == 0.0)) return false
        val office = level as TaskSubmitOffice
        if (office.isTaskOfficeClosed) return false
        val queued = office.submitImmediateTaskFuture(PPhase.ALL) {
            applyImpulse(level, platform, linearImpulse, angularImpulse)
        }
        return !queued.isCompletedExceptionally
    }

    /**
     * 物理线程或主线程只提交角冲量。
     * @param level 目标服务端维度
     * @param platform 产生冲量时的平台快照
     * @param angularImpulse 绕质心的世界角冲量，单位为 N·m·s
     * @return 同 [submitImpulse]，零向量返回 false
     */
    @JvmStatic
    fun submitTorqueImpulse(level: ServerLevel, platform: PlatformFrame, angularImpulse: Vec3): Boolean =
        submitImpulse(level, platform, Vec3.ZERO, angularImpulse)

    /** 主线程隔离可选模组查询，接口链接故障与本次查询异常独立报告。 */
    @JvmSynthetic
    internal inline fun <T> guarded(action: () -> T): T? = try {
        action()
    } catch (error: LinkageError) {
        warn("平台 API 链接", error.message, error)
        null
    } catch (error: Exception) {
        warn("平台查询", error.message, error)
        null
    }

    private val lastWarnings = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 主线程或平台引擎线程按故障类别限频，每类每十秒至多一次。 */
    private fun shouldWarn(reason: String): Boolean {
        val now = System.nanoTime()
        val last = lastWarnings.putIfAbsent(reason, now)
        return last == null || (now - last >= 10_000_000_000L && lastWarnings.replace(reason, last, now))
    }

    /**
     * 主线程或平台引擎线程按故障类别限频，每类每十秒至多一次。
     * @param reason 固定的故障类别
     * @param detail 本次失败的对象或原因
     * @param error 外部调用抛出的异常，输入校验失败时为空
     */
    @JvmSynthetic
    internal fun warn(reason: String, detail: String?, error: Throwable? = null) {
        if (!shouldWarn(reason)) return
        SparkCore.LOGGER.warn("VS $reason 失败，$detail", error)
    }

    /**
     * 主线程识别外部引擎的存储区，未装载的保留区同样与普通地形隔离。
     * @param level 方块所属维度
     * @param x 区块 X 坐标
     * @param z 区块 Z 坐标
     * @return 属于存储区时为 true，未安装适配器时为 false
     */
    @JvmStatic
    fun isStorage(level: Level, x: Int, z: Int): Boolean = guarded { source?.isStorage(level, x, z) } == true

    /** 主线程检查可选平台适配是否已加载。 */
    @JvmStatic
    fun isAvailable(): Boolean = source != null || contraptions != null

    /**
     * 物理线程从接触事件的一侧直接取得移动接触面。普通地形和非平台实体返回 null。
     * @param body 接触事件中的碰撞体
     * @return 仅在物理线程使用的接触面，跨线程传递其 frame 快照
     */
    @JvmStatic
    fun surfaceOf(body: PhysicsCollisionObject): PlatformSurface? = body.owner as? PlatformSurface

    /**
     * 服务端主线程通知平台刷新方块及邻接形状。完整方块之间的材质变化也需要刷新存储快照。
     * @param level 方块所在的服务端维度
     * @param pos 方块存储坐标，单位为格
     */
    @JvmStatic
    fun invalidate(level: ServerLevel, pos: BlockPos) {
        if (source == null) return
        level.physicsLevelOrNull?.platformTerrain?.invalidate(SectionPos.of(pos))
    }

    /**
     * 服务端主线程在刚体入场前预约已加载平台，保存返回的句柄并逐刻查询。普通地形独立调度。
     * @param level 目标维度
     * @param bounds 固定世界范围，单位为格，每边大于零且至多 256 格
     * @param holdGameTicks 登记后保留的 MC 游戏刻数，必须为正，不申请外部存储区块票
     * @return 本次独立预约。用 isReady 检查就绪，renew 续期，release 提前释放
     * @throws IllegalStateException 调用线程不属于目标服务器
     * @throws IllegalArgumentException 范围或时长无效
     */
    @JvmStatic
    fun prepareTerrain(level: ServerLevel, bounds: AABB, holdGameTicks: Int): PlatformTerrainTicket {
        check(level.server.isSameThread) { "地形预约须在服务端主线程创建" }
        require(holdGameTicks > 0) { "预约游戏刻数必须为正" }
        require(bounds.xsize > 0.0 && bounds.xsize <= 256.0 && bounds.ysize > 0.0 && bounds.ysize <= 256.0 &&
            bounds.zsize > 0.0 && bounds.zsize <= 256.0) { "预约世界包围盒每边须在 (0, 256] 格内" }
        val ticket = PlatformTerrainTicket(level, bounds, holdGameTicks)
        level.physicsLevelOrNull?.platformTerrain?.schedule(ticket)
        return ticket
    }

    /**
     * 物理线程查询最近完成的子步中竖向冲量最大的移动支撑面，可用于计算轮速与地速。
     * @param physics 刚体所在的物理世界
     * @param body 被支撑的动态刚体
     * @return 支撑面快照，离地、仅触碰侧壁或没有平台时返回 null
     */
    @JvmStatic
    fun support(physics: PhysicsLevel, body: PhysicsCollisionObject): PlatformFrame? =
        physics.platformContacts?.support(body)

    /**
     * 主线程按装置实体取当前快照，无需引用装置模组类型。
     * @param entity 当前维度中的实体
     * @return 已加载装置的逻辑位姿，普通实体、结构失效待采样或实体离场时返回 null
     */
    @JvmStatic
    fun frameOf(entity: Entity): PlatformFrame? =
        if (entity.isRemoved) null else contraptions?.get(entity.level())?.get(entity.uuid)?.frame

    /**
     * 主线程按方块存储位置查找区块平台。
     * @param level 所属维度
     * @param anchor 存储空间锚点，单位为格
     * @return 已加载刚性平台的快照，普通世界位置或无效姿态返回 null
     */
    @JvmStatic
    fun frameAt(level: Level, anchor: BlockPos): PlatformFrame? =
        guarded { source?.at(level, anchor.x shr 4, anchor.z shr 4)?.frame }

    /**
     * 主线程将存储空间的位置映射到世界。
     * @param level 所属维度
     * @param point 方块存储空间的位置，单位为格
     * @return 无平台宿主时返回输入点
     */
    @JvmStatic
    fun toWorld(level: Level, point: Vec3): Vec3 =
        frameAt(level, BlockPos.containing(point))?.toWorld(point) ?: point

    /**
     * 物理线程按当前子步的碰撞体世界包围盒筛选平台，每个平台返回一个可跨节查询的接触面。
     * @param physics 当前物理世界
     * @param bounds 世界查询范围，单位为格
     * @param result 先清空再写入的结果列表，高频探测时可按车辆复用
     * @return 传入的列表，未命中时为空。接触面仅限本子步读取，精确顶高用 PlatformSurface.collisionTop
     */
    @JvmStatic
    @JvmOverloads
    fun surfacesIn(physics: PhysicsLevel, bounds: AABB, result: MutableList<PlatformSurface> = ArrayList()): List<PlatformSurface> {
        result.clear()
        physics.platformContacts?.intersecting(bounds, result)
        return result
    }

    /**
     * 主线程枚举区域内的平台，供爆炸、范围搜索等逻辑逐个平台逆变换查询。
     * @param level 所属维度
     * @param bounds 世界包围盒，单位为格
     * @return 与世界查询区域相交的刚性平台快照，未命中返回空列表
     */
    @JvmStatic
    fun intersecting(level: Level, bounds: AABB): List<PlatformFrame> = buildList {
        guarded { source?.intersecting(level, bounds) }?.mapTo(this) { it.frame }
        contraptions?.get(level)?.values?.forEach { if (it.bounds.intersects(bounds)) it.frame?.let(::add) }
    }

    /**
     * 主线程对平台方块的真实碰撞形状做线段检测。调用者可按世界距离与原版地形结果取近。
     * @param level 所属维度
     * @param from 世界起点，单位为格
     * @param to 世界终点，单位为格
     * @param ignore 返回 true 的方块跳过并继续检测
     * @return 最近的平台命中，未命中、非有限或零长度线段返回 null
     */
    @JvmStatic
    @JvmOverloads
    fun clip(level: Level, from: Vec3, to: Vec3, ignore: Predicate<BlockState> = Predicate { false }): PlatformHit? {
        if (!isAvailable()) return null
        val length2 = from.distanceToSqr(to)
        if (!length2.isFinite() || length2 == 0.0) return null
        val bounds = AABB(from, to).inflate(1e-6)
        var nearest: PlatformHit? = null
        var distance = Double.POSITIVE_INFINITY
        /** 主线程用世界距离比较不同局部空间的命中。 */
        fun consider(hit: PlatformHit?) {
            if (hit == null) return
            val d = hit.location.distanceToSqr(from)
            if (d < distance) {
                distance = d
                nearest = hit
            }
        }
        guarded { source?.intersecting(level, bounds) }?.forEach { consider(it.clip(level, from, to, ignore)) }
        contraptions?.get(level)?.values?.forEach {
            if (it.bounds.intersects(bounds)) consider(it.clip(from, to, ignore))
        }
        return nearest
    }

    /**
     * 主线程检查已有世界射线结果前是否有更近的平台。普通方块、实体和 MISS 都可作为终点。
     * @param level 射线所在维度
     * @param from 世界起点，单位为格
     * @param limit 已按下游规则筛选的世界命中，MISS 的位置应是原线段终点
     * @param ignore 返回 true 时跳过该平台方块
     * @return 更近的平台命中。没有平台、被遮挡或距离相同时返回 null，调用方沿用 limit
     */
    @JvmStatic
    @JvmOverloads
    fun clipBefore(level: Level, from: Vec3, limit: HitResult, ignore: Predicate<BlockState> = Predicate { false }): PlatformHit? {
        val hit = clip(level, from, limit.location, ignore) ?: return null
        // 船厂坐标可达数千万格，往返变换的浮点误差不能让共面命中抢占已有结果。
        return hit.takeIf { limit.type == HitResult.Type.MISS || from.distanceTo(it.location) + 1e-7 < from.distanceTo(limit.location) }
    }

    /**
     * 主线程沿世界线段遍历所有相交区块平台（VS2）上的 16³ 实心微体素切片。
     * 自动裁剪线段到各平台包围盒并核实区块归属，不访问实体装置。
     *
     * @param level 所属维度
     * @param from 世界起点，单位为格
     * @param to 世界终点，单位为格
     * @param probeRadius 探测截面半径，单位为格（非负）
     * @param visitor 切片回调
     */
    @JvmStatic
    fun walkStorageSlices(
        level: Level,
        from: Vec3,
        to: Vec3,
        probeRadius: Float,
        visitor: PlatformSliceVisitor
    ) {
        val adapter = source ?: return
        val length2 = from.distanceToSqr(to)
        if (!length2.isFinite() || length2 == 0.0) return
        val pad = 1e-6 + probeRadius.coerceAtLeast(0f).toDouble()
        val bounds = AABB(from, to).inflate(pad)
        guarded { adapter.intersecting(level, bounds) }?.forEach { view ->
            view.walkSlices(level, from, to, probeRadius, visitor)
        }
    }

    /**
     * 主线程仅检测实体装置（如 Create 装置）的碰撞形状，不访问区块平台（VS2）。
     * 与 [walkStorageSlices] 配合使用，避免区块平台与实体装置重复检测或互相遮蔽。
     *
     * @param level 所属维度
     * @param from 世界起点，单位为格
     * @param to 世界终点，单位为格
     * @param ignore 返回 true 的方块跳过并继续检测
     * @return 最近的实体装置命中，未命中时返回 null
     */
    @JvmStatic
    @JvmOverloads
    fun clipContraptions(level: Level, from: Vec3, to: Vec3, ignore: Predicate<BlockState> = Predicate { false }): PlatformHit? {
        val views = contraptions?.get(level) ?: return null
        if (views.isEmpty()) return null
        val length2 = from.distanceToSqr(to)
        if (!length2.isFinite() || length2 == 0.0) return null
        val bounds = AABB(from, to).inflate(1e-6)
        var nearest: PlatformHit? = null
        var distance = Double.POSITIVE_INFINITY
        for (view in views.values) {
            if (!view.bounds.intersects(bounds)) continue
            val hit = view.clip(from, to, ignore) ?: continue
            val d = hit.location.distanceToSqr(from)
            if (d < distance) {
                distance = d
                nearest = hit
            }
        }
        return nearest
    }
}
