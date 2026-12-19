package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import org.joml.Vector3fc

/** 位置、完整挂点朝向和弯曲参考点都在同一个骨架空间。提交时复制可变参数。 */
class IKTarget @JvmOverloads constructor(
    val position: Vector3fc? = null,
    val rotation: Quaternionfc? = null,
    val positionWeight: Float = 1f,
    val rotationWeight: Float = 1f,
    val pole: Vector3fc? = null
)

enum class IKStrategy { SINGLE, TWO_BONE, CCD }

enum class IKStatus {
    INACTIVE, CONVERGED, NO_DOF, CONFLICT, INVALID_INPUT, UNSUPPORTED_TRANSFORM, STALLED, ITERATION_LIMIT
}

/** 每个绑定复用一个结果，读数有效到下次 beginStep。误差缺省表示该分量未求解。 */
class IKSolveResult internal constructor(val strategy: IKStrategy) {
    var status = IKStatus.INACTIVE
        internal set
    val converged get() = status == IKStatus.CONVERGED
    var iterations = 0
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
        warmStarted = false
        positionError = null
        rotationError = null
        requestedPositionError = null
        requestedRotationError = null
    }
}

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
    internal val solver: IKSolver
    internal val result: IKSolveResult
    internal val previousBend = Vector3f()
    internal var bendStep = Long.MIN_VALUE
    internal var corrections: IKCorrections? = null

    /** 实验性热启动。适合连续跟踪，逐链启用。可在骨架所属线程切换。 */
    var warmStart = false
        set(value) {
            if (!value) corrections = null
            field = value
        }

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
        for (p in path.indices) {
            val n = path[p]
            val joint = skeleton.nodes[n].joint
            sliders += joint.axes.count { it.writable && !it.rotation }
            if (!joint.ball && joint.axes.none { it.writable && it.rotation }) continue
            reference.mount(n).transformPosition(reference.position(n), pivot)
            if (centers.isEmpty() || last.distanceSquared(pivot) > 1e-12f) {
                centers.add(p)
                last.set(pivot)
            }
        }
        if (centers.isNotEmpty() && last.distanceSquared(end) < 1e-12f) centers.removeAt(centers.lastIndex)
        shoulder = centers.getOrNull(0) ?: -1
        elbow = centers.getOrNull(1) ?: -1
        strategy = overrideStrategy ?: when {
            sliders == 0 && centers.size == 2 -> IKStrategy.TWO_BONE
            sliders + centers.size <= 1 -> IKStrategy.SINGLE
            else -> IKStrategy.CCD
        }
        solver = when (strategy) {
            IKStrategy.SINGLE -> SingleJointSolver
            IKStrategy.TWO_BONE -> TwoBoneSolver
            IKStrategy.CCD -> CCDSolver
        }
        result = IKSolveResult(strategy)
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
