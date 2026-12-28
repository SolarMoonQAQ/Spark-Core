package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.sqrt

internal fun interface IKSolver {
    fun solve(chain: IKChain, step: IKSolveContext)
}

internal const val EPS = 1e-6f
internal const val PI_F = 3.1415927f
internal fun sq(v: Float) = v * v

/** 两单位四元数的最短角。用弦长在接近零误差时保留精度。 */
internal fun angle(a: Quaternionfc, b: Quaternionfc): Float {
    val dot = a.x() * b.x() + a.y() * b.y() + a.z() * b.z() + a.w() * b.w()
    val sign = if (dot < 0f) -1f else 1f
    val chord2 = sq(a.x() - sign * b.x()) + sq(a.y() - sign * b.y()) +
        sq(a.z() - sign * b.z()) + sq(a.w() - sign * b.w())
    return 4f * asin((sqrt(chord2) * 0.5f).coerceAtMost(1f))
}

/** 实例内各任务串行复用工作区。候选始终以应用限位后的实际挂点评分。 */
internal class IKSolveContext(
    val base: SkeletonPose,
    val pose: SkeletonPose,
    private val weights: FloatArray,
    val settings: IKSettings
) {
    val skeleton = base.skeleton
    val contributions = IntArray(skeleton.size)
    private val referenced = BooleanArray(skeleton.size)
    private val active = IntArray(skeleton.size)
    private val participation = FloatArray(skeleton.size)
    private val best = SkeletonPose(skeleton)
    private val anchor = Matrix4f()
    private val v = Vector3f()
    private val u = Vector3f()
    private val w = Vector3f()

    val goal = Vector3f()
    val orientation = Quaternionf()
    val tip = Vector3f()
    val rotation = Quaternionf()
    private lateinit var task: IKChain
    var anchorScale = 1f
        private set
    var accepted = false
        private set
    var usePosition = false
        private set
    var useRotation = false
        private set
    var invLength2 = 1f
        private set
    var bestScore = Float.POSITIVE_INFINITY
        private set
    private var bestDeviation = Float.POSITIVE_INFINITY
    private var bestReached = false
    val axis = AxisStep(this)
    val limb = TwoBoneStep(this)

    private var stepNumber = 0L
    private var canWarmStart = false
    var useDls = false
        private set
    var iterationLimit = 0
        private set

    fun nextStep() {
        stepNumber++
        reset()
    }

    fun reset() {
        contributions.fill(0)
        referenced.fill(false)
    }

    fun solve(chain: IKChain) {
        val result = chain.result
        result.reset()
        if (!chain.valid) {
            result.status = IKStatus.INVALID_INPUT
            return
        }
        task = chain
        usePosition = chain.influence > 0f && chain.rules.position
        useRotation = chain.influence > 0f && chain.rules.orientation
        if (!usePosition && !useRotation) return
        val issue = prepare(chain)
        if (issue != null) {
            result.status = issue
            if (issue == IKStatus.NO_DOF) {
                measure(chain)
                if (reached()) result.status = IKStatus.CONVERGED
            }
            return
        }
        bestScore = Float.POSITIVE_INFINITY
        bestDeviation = Float.POSITIVE_INFINITY
        bestReached = false
        val budget = chain.iterationBudget ?: if (useDls && chain.rules.simple) 6 else settings.maxIterations
        iterationLimit = minOf(budget, settings.maxIterations)
        start(chain)
        val initialScore = consider(chain)
        chain.solver.solve(chain, this)
        if (!bestScore.isFinite()) {
            restore(chain, base)
            result.status = IKStatus.INVALID_INPUT
            return
        }
        restore(chain, best)
        result.iterationLimit = iterationLimit
        measure(chain)
        result.status = when {
            reached() -> IKStatus.CONVERGED
            result.iterations >= iterationLimit -> IKStatus.ITERATION_LIMIT
            else -> IKStatus.STALLED
        }
        // DLS 到达预算后，即使这一步只有一轮，也允许继续改进已有解。
        // 旧 CCD 仍只允许续用一次未达标的冷启动候选，防止漂移。
        val save = if (useDls) {
            bestScore < initialScore && (result.warmStarted || result.iterations > 1 || !result.converged)
        } else {
            (result.converged || !result.warmStarted) && (result.iterations > 1 || result.warmStarted)
        }
        if (canWarmStart && save) {
            chain.corrections.record(this, chain, active, stepNumber)
        }
        for (i in chain.ancestry) referenced[i] = true
        for (i in chain.path) contributions[i] = active[i]
    }

    /** 检查参考根的正均匀缩放和正交性。局部安装帧的刚性在构建骨架时验证。 */
    private fun uniformRoot(): Boolean {
        val root = base.root
        if (!root.isFinite || root.m03() != 0f || root.m13() != 0f || root.m23() != 0f || root.m33() != 1f) return false
        root.getColumn(0, v)
        root.getColumn(1, u)
        root.getColumn(2, w)
        val n = v.lengthSquared()
        val e = 1e-5f * n
        return root.determinant3x3() > 0 && n > 0f &&
            abs(n - u.lengthSquared()) < e && abs(n - w.lengthSquared()) < e &&
            abs(v.dot(u)) < e && abs(v.dot(w)) < e && abs(w.dot(u)) < e
    }

    private fun prepare(chain: IKChain): IKStatus? {
        if (!uniformRoot()) return IKStatus.UNSUPPORTED_TRANSFORM
        for (i in chain.ancestry) {
            if (contributions[i] != 0) return IKStatus.CONFLICT
            val scale = base.scale(i)
            if (!scale.isFinite || scale.x <= 0f || abs(scale.y - scale.x) > EPS * scale.x ||
                abs(scale.z - scale.x) > EPS * scale.x) return IKStatus.UNSUPPORTED_TRANSFORM
            if (!base.global(i).isFinite || abs(base.rotation(i).lengthSquared() - 1) > 1e-4f)
                return IKStatus.INVALID_INPUT
        }
        sample(chain)
        if (!tip.isFinite || !rotation.isFinite) return IKStatus.INVALID_INPUT
        goal.set(chain.targetPosition)
        orientation.set(chain.targetRotation)
        if (chain.influence < 1f) {
            if (usePosition) goal.set(tip).lerp(chain.targetPosition, chain.influence)
            if (useRotation) orientation.set(rotation).slerp(chain.targetRotation, chain.influence).normalize()
        }
        canWarmStart = chain.warmStart
        useDls = !chain.rules.simple || chain.strategy == IKStrategy.DLS &&
            (useRotation || !chain.analyticPosition)
        // 末端自身的原地旋转只参与朝向。保留有下游杠杆的同枢轴扭转关节。
        var length = 0f
        var writableNodes = 0
        u.set(tip)
        for (k in chain.path.indices.reversed()) {
            val i = chain.path[k]
            if (!weights[i].isFinite()) return IKStatus.INVALID_INPUT
            val weight = weights[i].coerceIn(0f, 1f)
            participation[i] = weight
            pivot(i, v)
            length += v.distance(u)
            u.set(v)
            val joint = skeleton.nodes[i].joint
            val rotate = useRotation || length > EPS
            var mask = if (joint.ball && rotate && weight > 0f) 56 else 0
            for (j in joint.axes.indices) {
                val axis = joint.axes[j]
                val value = base.coordinates(i)[j]
                if (!value.isFinite()) return IKStatus.INVALID_INPUT
                if (weight > 0f && axis.writable && (if (axis.rotation) rotate else usePosition)) {
                    val direction = axis.axis
                    val bits = (if (direction.x() != 0f) 1 else 0) or
                        (if (direction.y() != 0f) 2 else 0) or (if (direction.z() != 0f) 4 else 0)
                    mask = mask or if (axis.rotation) (bits shl 3) else bits
                } else if (value !in axis.lower..axis.upper) return IKStatus.INVALID_INPUT
            }
            active[i] = mask
            if (mask != 0) {
                if (referenced[i]) return IKStatus.CONFLICT
                if (weight < 1f) canWarmStart = false
                if (weight < 1f || canSlide(i) && chain.size > 1) useDls = true
                writableNodes++
            }
        }
        length += chain.rules.lever * anchorScale
        invLength2 = 1f / sq(if (length > EPS) length else 1f)
        if (chain.strategy == IKStrategy.DLS && !useDls) canWarmStart = false
        if (writableNodes == 1 && chain.rules.simple && !usePosition && chain.path.any {
                canRotate(it) && skeleton.nodes[it].joint.ball
            }) useDls = false
        return if (writableNodes > 0) null else IKStatus.NO_DOF
    }

    /** 只在解析解仍需迭代时试用旧修正。未通过本步评分时恢复原来的最佳候选。 */
    fun tryWarmStart(chain: IKChain): Boolean {
        val corrections = chain.corrections
        if (!canWarmStart || reached() || !corrections.matches(this, chain, active, stepNumber)) return false
        start(chain, corrections)
        val before = bestScore
        // 上一步预算不足时可能还远离目标。只要目标连续且实际 FK 优于本步初值，
        // 就可以从这份局部修正继续。未收敛的修正不外推。
        val residual = taskError()
        if (corrections.unfinished) {
            if (residual < before) consider(chain)
        } else if (residual <= sq(0.1f)) {
            // 常规热启动要求误差范数小于 5%，且至少比本步已有候选减半。
            val threshold = minOf(before * sq(0.5f), sq(0.05f))
            if (residual < threshold) consider(chain)
            if (corrections.canPredict && !reached()) {
                start(chain, corrections, true)
                if (taskError() < minOf(residual, threshold)) consider(chain)
            }
        }
        restoreBest(chain)
        chain.result.warmStarted = bestScore < before
        if (chain.result.warmStarted && useDls && chain.rules.simple && chain.iterationBudget == null) {
            iterationLimit = minOf(iterationLimit, 2)
        }
        return chain.result.warmStarted
    }

    fun start(chain: IKChain, corrections: IKCorrections? = null, predict: Boolean = false) {
        for (k in chain.path.indices) {
            val i = chain.path[k]
            copyLocal(base, pose, i)
            if (active[i] != 0) {
                corrections?.apply(pose, k, i, predict)
                val axes = skeleton.nodes[i].joint.axes
                val coordinates = pose.coordinates(i)
                for (j in axes.indices) {
                    val axis = axes[j]
                    coordinates[j] = coordinates[j].coerceIn(axis.lower, axis.upper)
                }
                pose.compose(i)
            }
            pose.fk(i)
        }
        sample(chain)
    }

    private fun copyLocal(from: SkeletonPose, to: SkeletonPose, i: Int) {
        to.position(i).set(from.position(i))
        to.rotation(i).set(from.rotation(i))
        from.coordinates(i).copyInto(to.coordinates(i))
    }

    fun restoreBest(chain: IKChain) = restore(chain, best)

    private fun restore(chain: IKChain, from: SkeletonPose) {
        for (i in chain.path) {
            copyLocal(from, pose, i)
            pose.fk(i)
        }
        sample(chain)
    }

    fun sample(chain: IKChain) {
        chain.result.fkEvaluations++
        pose.anchor(chain.effector, anchor)
        anchorScale = anchor.getColumn(0, v).length()
        anchor.getTranslation(tip)
        anchor.getUnnormalizedRotation(rotation).normalize()
    }

    fun pivot(i: Int, dest: Vector3f): Vector3f = pose.mount(i).transformPosition(pose.position(i), dest)
    fun canRotate(i: Int) = active[i] and 56 != 0
    fun canSlide(i: Int) = active[i] and 7 != 0
    fun weight(i: Int) = participation[i]

    fun reached(): Boolean {
        if (!task.rules.simple) {
            task.geometry.evaluate(task, this)
            return task.geometry.satisfied
        }
        return (!usePosition || tip.distanceSquared(goal) <= sq(settings.positionTolerance)) &&
            (!useRotation || angle(rotation, orientation) <= settings.rotationTolerance)
    }

    private fun measure(chain: IKChain) {
        chain.geometry.evaluate(chain, this, publish = true)
    }

    private fun deviation(i: Int): Float {
        val joint = skeleton.nodes[i].joint
        if (joint.ball) return sq(angle(base.rotation(i), pose.rotation(i)) / PI_F)
        var d = 0f
        for (j in joint.axes.indices) {
            val delta = pose.coordinates(i)[j] - base.coordinates(i)[j]
            d += if (joint.axes[j].rotation) sq(delta / PI_F) else sq(delta) * invLength2
        }
        return d
    }

    private fun taskError(): Float {
        if (!task.rules.simple) return task.geometry.evaluate(task, this)
        var score = if (usePosition) tip.distanceSquared(goal) * invLength2 else 0f
        if (useRotation) score += sq(angle(rotation, orientation) / PI_F)
        return score
    }

    /** 返回当前候选的任务代价。DLS 在达标候选之间优先保留更接近本步动画的姿态。 */
    fun consider(chain: IKChain): Float {
        val score = taskError()
        accepted = false
        if (!score.isFinite()) return Float.POSITIVE_INFINITY
        var deviation = 0f
        for (i in chain.path) {
            if (active[i] != 0) deviation += deviation(i) / max(weight(i), java.lang.Float.MIN_NORMAL)
        }
        val hit = if (chain.rules.simple) reached() else chain.geometry.satisfied
        val order = if (!chain.rules.simple) chain.geometry.compare(chain.rules.groupCount, !bestScore.isFinite())
            else when {
                hit != bestReached -> if (hit) -1 else 1
                hit || abs(score - bestScore) < 1e-11f -> 0
                score < bestScore -> -1
                else -> 1
            }
        accepted = when {
            order != 0 -> order < 0
            else -> deviation < bestDeviation
        }
        if (accepted) {
            bestReached = hit
            bestScore = score
            bestDeviation = deviation
            for (i in chain.path) copyLocal(pose, best, i)
        }
        return score
    }
}
