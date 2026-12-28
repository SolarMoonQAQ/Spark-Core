package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import org.joml.Vector3fc

/**
 * 挂点任务。向量和四元数在提交时复制，可在两次提交之间更新同一组对象。
 *
 * @param position 骨架空间的目标位置。null 或零权重关闭位置任务。
 * @param rotation 骨架空间的目标朝向，包含挂点自身的局部旋转。null 或零权重关闭朝向任务。
 * @param positionWeight 基础挂点位置到请求位置的插值比例，提交时限制在 0 到 1。
 * @param rotationWeight 基础挂点朝向到请求朝向的最短弧插值比例，提交时限制在 0 到 1。
 * @param pole 骨架空间的弯曲参考点。显式指定时使用几何或坐标下降路径。
 */
class IKTarget @JvmOverloads constructor(
    val position: Vector3fc? = null,
    val rotation: Quaternionfc? = null,
    val positionWeight: Float = 1f,
    val rotationWeight: Float = 1f,
    val pole: Vector3fc? = null
)

/** 绑定策略。实际求解还取决于当步目标分量、关节权重和可写轴。 */
enum class IKStrategy {
    SINGLE, TWO_BONE, CCD,
    /**
     * 多轴旋转链的阻尼最小二乘。对有位置目标、无 pole 且参与节点均为满权重的任务，
     * 利用冗余自由度局部最小化相对本步基础动画的旋转修正。显式轴按连续弧度计，
     * 自由球关节按最短旋转角计。命中容差的候选优先，预算耗尽时返回已找到的最佳候选。
     *
     * 简单双节定位可直接解析。显式 pole、部分参与权重、可写滑轨和单独的朝向任务
     * 走几何或坐标下降路径。历史修正只提供初值，切换解分支时不保证跨步连续。
     */
    DLS
}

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
    /** 本步是否采用上一个子步的关节修正作为迭代初值。 */
    var warmStarted = false
        internal set
    var positionError: Float? = null
        internal set
    var rotationError: Float? = null
        internal set
    var requestedPositionError: Float? = null
        internal set
    var requestedRotationError: Float? = null
        internal set

    internal fun reset() {
        status = IKStatus.INACTIVE
        iterations = 0
        iterationLimit = 0
        warmStarted = false
        positionError = null
        rotationError = null
        requestedPositionError = null
        requestedRotationError = null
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
    val positionOnly: Boolean,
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
    internal val previousBend = Vector3f()
    internal var bendStep = Long.MIN_VALUE
    internal var corrections: IKCorrections? = null

    /** 瞬移、切换跟踪对象等不连续事件可主动丢弃历史，保留绑定和本步目标。 */
    fun clearHistory() {
        corrections = null
        previousBend.zero()
        bendStep = Long.MIN_VALUE
    }

    internal val targetPosition = Vector3f()
    internal val targetRotation = Quaternionf()
    internal val pole = Vector3f()
    internal var hasPole = false
    internal var positionWeight = 0f
    internal var rotationWeight = 0f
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
        val coupled = multiAxis || rotatingNodes > 2 || rotatingNodes == 2 && hasBall && !positionOnly
        strategy = overrideStrategy ?: if (sliders == 0 && coupled) IKStrategy.DLS else standard
        standardSolver = when (if (strategy == IKStrategy.DLS) standard else strategy) {
            IKStrategy.SINGLE -> SingleJointSolver
            IKStrategy.TWO_BONE -> TwoBoneSolver
            else -> CCDSolver
        }
        solver = if (strategy == IKStrategy.DLS) DampedLeastSquaresSolver(skeleton, path) else standardSolver
        result = IKSolveResult(strategy)
    }

    /**
     * 可在提交前按任务重要性指定每步轮数，仍受 [IKSettings.maxIterations] 约束。
     * null 使用自动预算。DLS 冷启动最多 6 轮，采用历史修正时最多 2 轮。
     */
    var iterationBudget: Int? = null
        set(value) {
            require(value == null || value > 0)
            field = value
        }

    /** DLS 默认开启。可在骨架所属线程切换，关闭会清除跨步修正。 */
    var warmStart = strategy == IKStrategy.DLS
        set(value) {
            if (!value) corrections = null
            field = value
        }

    val size get() = path.size
    fun node(index: Int) = path[index]

    internal fun submit(target: IKTarget) {
        submitted = true
        val q = target.rotation
        valid = target.positionWeight.isFinite() && target.rotationWeight.isFinite() &&
            target.position?.isFinite != false && target.pole?.isFinite != false &&
            (q == null || (q.lengthSquared().isFinite() && q.lengthSquared() > 0f)) &&
            !(positionOnly && q != null && target.rotationWeight > 0f)
        if (!valid) return
        positionWeight = if (target.position == null) 0f else target.positionWeight.coerceIn(0f, 1f)
        rotationWeight = if (q == null) 0f else target.rotationWeight.coerceIn(0f, 1f)
        if (positionWeight > 0) targetPosition.set(target.position)
        if (rotationWeight > 0) targetRotation.set(q).normalize()
        hasPole = target.pole != null
        if (hasPole) pole.set(target.pole)
    }
}
