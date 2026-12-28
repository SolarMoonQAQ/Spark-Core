package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import org.joml.Vector3fc

/** 链的默认求解策略。复合约束统一使用分组 DLS。 */
enum class IKStrategy { SINGLE, TWO_BONE, CCD, DLS }

enum class IKStatus {
    INACTIVE, CONVERGED, NO_DOF, CONFLICT, INVALID_INPUT, UNSUPPORTED_TRANSFORM, STALLED, ITERATION_LIMIT
}

/**
 * 每个绑定复用一个结果，读数有效到下次 beginStep。位置误差用骨架长度单位，角度误差用弧度。
 * [positionError] 和 [rotationError] 相对插值后的有效目标，[requestedPositionError] 和
 * [requestedRotationError] 相对原始请求。未测量的分量为 null。
 * @property strategy 绑定时选择的策略，包含该策略内部的回退路径。
 */
class IKSolveResult internal constructor(val strategy: IKStrategy) {
    var status = IKStatus.INACTIVE
        internal set
    val converged get() = status == IKStatus.CONVERGED
    var iterations = 0
        internal set
    /** 本步实际采用的迭代上限。未执行时为零。 */
    var iterationLimit = 0
        internal set
    /**
     * 本步是否从上一子步的局部修正继续迭代。该起点可以暂时违反高优先级约束，
     * 最终输出仍从所有候选中按原约束优先级选取。
     */
    var warmStarted = false
        internal set
    var fkEvaluations = 0
        internal set
    var boundaryResolves = 0
        internal set
    private var count = 0
    private var prefix = 0
    private var linear = FloatArray(1)
    private var angular = FloatArray(1)
    private var requestedLinear = FloatArray(1)
    private var requestedAngular = FloatArray(1)
    private var hits = BooleanArray(1)
    private var hasLinear = false
    private var hasAngular = false

    fun groupCount() = count
    fun satisfiedPrefix() = prefix
    fun hasMeasurement() = count > 0
    private fun index(i: Int): Int {
        require(i in 0 until count) { "No measurement for group $i" }
        return i
    }
    fun groupDefined(i: Int) = angular[index(i)].isFinite()
    fun groupSatisfied(i: Int) = hits[index(i)]
    fun linearViolation(i: Int) = linear[index(i)]
    fun angularViolation(i: Int) = angular[index(i)]
    fun requestedLinearViolation(i: Int) = requestedLinear[index(i)]
    fun requestedAngularViolation(i: Int) = requestedAngular[index(i)]
    val positionError get() = if (hasLinear) linear[0] else null
    val rotationError get() = if (hasAngular) angular[0] else null
    val requestedPositionError get() = if (hasLinear) requestedLinear[0] else null
    val requestedRotationError get() = if (hasAngular) requestedAngular[0] else null

    internal fun reserve(n: Int) {
        if (n <= linear.size) return
        linear = linear.copyOf(n)
        angular = angular.copyOf(n)
        requestedLinear = requestedLinear.copyOf(n)
        requestedAngular = requestedAngular.copyOf(n)
        hits = hits.copyOf(n)
    }

    internal fun record(g: Int, l: Float, a: Float, rawL: Float, rawA: Float, hit: Boolean, rules: IKConstraints) {
        linear[g] = l
        angular[g] = a
        requestedLinear[g] = rawL
        requestedAngular[g] = rawA
        hits[g] = hit
        count = g + 1
        if (hit && prefix == g) prefix++
        hasLinear = rules.simple && rules.position
        hasAngular = rules.simple && rules.orientation
    }

    internal fun reset() {
        status = IKStatus.INACTIVE
        iterations = 0
        iterationLimit = 0
        warmStarted = false
        count = 0
        prefix = 0
        fkEvaluations = 0
        boundaryResolves = 0
        hasLinear = false
        hasAngular = false
    }
}

/**
 * 骨架实例的数值求解设置。DLS 在有效目标的两项容差内优先保留基础动画。
 *
 * @param positionTolerance 挂点位置容差，单位与骨架坐标相同。
 * @param rotationTolerance 挂点朝向最短弧容差，单位为弧度。
 * @param maxIterations 单个任务每步的迭代上限，逐链预算见 [IKChain.iterationBudget]。
 * @param minImprovement 判断迭代停滞的无量纲平方误差改善阈值。
 */
class IKSettings @JvmOverloads constructor(
    val positionTolerance: Float = 1e-3f,
    val rotationTolerance: Float = Math.toRadians(0.5).toFloat(),
    val maxIterations: Int = 24,
    val minImprovement: Float = 1e-9f
) {
    init {
        require(positionTolerance.isFinite() && positionTolerance >= 0f)
        require(rotationTolerance.isFinite() && rotationTolerance >= 0f)
        require(maxIterations > 0)
        require(minImprovement.isFinite() && minImprovement >= 0f)
    }
}

/** 按绑定时的静态路径选择策略。每次求解仍使用本步枢轴和挂点，不缓存骨长。 */
class IKChain internal constructor(
    skeleton: Skeleton,
    val effector: SkeletonAnchor,
    root: Int,
    overrideStrategy: IKStrategy?
) {
    /** 含根之外的只读祖先，用于检测两项任务间的间接依赖。 */
    internal val ancestry: IntArray
    internal val path: IntArray
    internal val shoulder: Int
    internal val elbow: Int
    val strategy: IKStrategy
    internal val standardSolver: IKSolver
    internal val analyticPosition: Boolean
    internal val solver: IKSolver
    internal val result: IKSolveResult
    internal val corrections: IKCorrections

    /** 瞬移、切换跟踪对象等不连续事件可主动丢弃历史，保留绑定和本步目标。 */
    fun clearHistory() {
        corrections.invalidate()
    }

    internal val targetPosition = Vector3f()
    internal val targetRotation = Quaternionf()
    internal var influence = 0f
    internal var rules = IKConstraints.POSITION
    internal val geometry = IKGeometry()
    internal var submitted = false
    internal var valid = false

    init {
        require(effector.node in skeleton.nodes.indices) { "Unknown effector node ${effector.node}" }
        val parents = ArrayList<Int>()
        var i = effector.node
        while (i != -1) {
            parents.add(i)
            i = skeleton.nodes[i].parent
        }
        parents.reverse()
        ancestry = parents.toIntArray()
        val first = if (root == -1) 0 else parents.indexOf(root)
        require(first >= 0) { "Root $root must be an ancestor of ${effector.node}" }
        path = ancestry.copyOfRange(first, ancestry.size)

        // 同枢轴的辅助骨保留自由度。末端原地扭转不增加用于点定位的段数。
        val reference = SkeletonPose(skeleton)
        reference.fk()
        val end = reference.global(effector.node).transformPosition(effector.local.getTranslation(Vector3f()))
        val pivot = Vector3f()
        val last = Vector3f()
        val centers = ArrayList<Int>()
        var sliders = 0
        var rotatingNodes = 0
        var multiAxis = false
        var hasBall = false
        for (p in path.indices) {
            val n = path[p]
            val joint = skeleton.nodes[n].joint
            sliders += joint.axes.count { it.writable && !it.rotation }
            val rotations = joint.axes.count { it.writable && it.rotation }
            if (!joint.ball && rotations == 0) continue
            rotatingNodes++
            if (joint.ball) hasBall = true
            if (rotations > 1) multiAxis = true
            reference.mount(n).transformPosition(reference.position(n), pivot)
            if (centers.isEmpty() || last.distanceSquared(pivot) > 1e-12f) {
                centers.add(p)
                last.set(pivot)
            }
        }
        if (centers.isNotEmpty() && last.distanceSquared(end) < 1e-12f) centers.removeAt(centers.lastIndex)
        shoulder = centers.getOrNull(0) ?: -1
        elbow = centers.getOrNull(1) ?: -1
        val standard = when {
            sliders == 0 && centers.size == 2 -> IKStrategy.TWO_BONE
            sliders + centers.size <= 1 -> IKStrategy.SINGLE
            else -> IKStrategy.CCD
        }
        // 单铰链、单球关节、双铰链和滑轨保留原路径。简单双节球关节只追位置时也可直接解析。
        analyticPosition = overrideStrategy == null && standard == IKStrategy.TWO_BONE &&
            rotatingNodes == 2 && !multiAxis
        val coupled = multiAxis || rotatingNodes > 2 || rotatingNodes == 2 && hasBall
        strategy = overrideStrategy ?: if (sliders == 0 && coupled) IKStrategy.DLS else standard
        standardSolver = when (if (strategy == IKStrategy.DLS) standard else strategy) {
            IKStrategy.SINGLE -> SingleJointSolver
            IKStrategy.TWO_BONE -> TwoBoneSolver
            else -> CCDSolver
        }
        solver = DampedLeastSquaresSolver(skeleton, path)
        result = IKSolveResult(strategy)
        corrections = IKCorrections(this, skeleton)
    }

    /**
     * 可在提交前按任务重要性指定每步轮数，仍受 [IKSettings.maxIterations] 约束。
     * null 使用自动预算。简单 DLS 冷启动最多 6 轮，采用历史修正时最多 2 轮。
     * 复合约束和多初值共用实例的 maxIterations，求解实际达标后可提前停止。
     */
    var iterationBudget: Int? = null
        set(value) {
            require(value == null || value > 0)
            field = value
        }

    /**
     * 允许把上一步的局部关节修正叠加到本步动画，作为迭代初值。DLS 默认开启。
     * 修正不随时间外推，求解仍以本步动画为姿态参考。连续目标下，DLS 用尽预算时
     * 得到的有效进展也可在下一步继续。切换跟踪对象或瞬移时可调用 [clearHistory]。
     * 在骨架所属线程切换，关闭会清除历史。
     */
    var warmStart = strategy == IKStrategy.DLS
        set(value) {
            if (!value) corrections.invalidate()
            field = value
        }

    val size get() = path.size
    fun node(index: Int) = path[index]

    /** 可在绑定阶段预留所用模板的工作区，避免首次提交时扩容。 */
    fun reserve(rules: IKConstraints) {
        result.reserve(rules.groupCount)
        geometry.reserve(rules)
    }

    internal fun submit(template: IKConstraints, p: Vector3fc?, q: Quaternionfc?, weight: Float) {
        submitted = true
        valid = weight in 0f..1f && p?.isFinite != false &&
            (q == null || q.lengthSquared().isFinite() && q.lengthSquared() > 0f)
        if (!valid) return
        if (rules !== template) {
            clearHistory()
            rules = template
        }
        reserve(template)
        influence = weight
        if (p == null) targetPosition.zero() else targetPosition.set(p)
        if (q == null) targetRotation.identity() else targetRotation.set(q).normalize()
    }
}
