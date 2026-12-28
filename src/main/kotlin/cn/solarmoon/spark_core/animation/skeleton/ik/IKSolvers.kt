package cn.solarmoon.spark_core.animation.skeleton.ik

import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

internal object SingleJointSolver : IKSolver {
    override fun solve(chain: IKChain, step: IKSolveContext) {
        // 单轴和单球关节同样使用闭式坐标更新。多轴共枢轴、混合目标再用 CCD 修正。
        if (step.reached()) return
        CCDSolver.sweep(chain, step)
        if (!step.reached()) CCDSolver.solve(chain, step)
    }
}

internal object CCDSolver : IKSolver {
    override fun solve(chain: IKChain, step: IKSolveContext) {
        step.tryWarmStart(chain)
        refine(chain, step, step.iterationLimit)
    }

    fun refine(chain: IKChain, step: IKSolveContext, budget: Int) {
        var previous = step.consider(chain)
        while (chain.result.iterations < budget && !step.reached()) {
            val score = sweep(chain, step)
            if (previous - score <= step.settings.minImprovement) break
            previous = score
        }
    }

    fun sweep(chain: IKChain, step: IKSolveContext): Float {
        chain.result.iterations++
        for (k in chain.path.indices.reversed()) step.axis.adjust(chain, k)
        return step.consider(chain)
    }
}

internal object TwoBoneSolver : IKSolver {
    override fun solve(chain: IKChain, step: IKSolveContext) {
        if (step.usePosition && chain.elbow >= 0) {
            step.limb.seed(chain)
            step.restoreBest(chain)
        }
        if (!step.tryWarmStart(chain) && step.usePosition && chain.elbow >= 0 &&
            !step.reached() && step.iterationLimit > 1) {
            // 受限坐标中，几何上最近的初值也可能卡在限位。保留基础姿态这条搜索路径。
            step.start(chain)
            CCDSolver.refine(chain, step, min(6, step.iterationLimit / 2))
            step.restoreBest(chain)
        }
        CCDSolver.refine(chain, step, step.iterationLimit)
    }
}

/** 解析构造两侧肘点。用当前空间枢轴、真实末端和本步有效目标确定平面。 */
internal class TwoBoneStep(private val step: IKSolveContext) {
    private val shoulder = Vector3f()
    private val initialElbow = Vector3f()
    private val ray = Vector3f()
    private val bend = Vector3f()
    private val goalElbow = Vector3f()
    private val end = Vector3f()
    private val v = Vector3f()
    private val u = Vector3f()
    private val w = Vector3f()
    private val q = Quaternionf()

    private fun project(dir: Vector3f): Boolean {
        dir.fma(-dir.dot(ray), ray)
        if (dir.lengthSquared() < EPS * EPS) return false
        dir.normalize()
        return true
    }

    private fun chooseBend(chain: IKChain, elbow: Int) {
        // 精确位姿决定末段的方向，直接反推目标肘点。只约束位置时沿用本步基础姿态。
        if (step.useRotation && chain.rules.simple) {
            q.set(step.rotation).conjugate().premul(step.orientation)
            q.transform(bend.set(initialElbow).sub(step.tip))
            if (project(bend)) return
        }
        if (project(bend.set(initialElbow).sub(shoulder))) return
        // 直链优先选铰链的弯曲平面。完全自由且共线时用确定的正交方向。
        val axes = step.skeleton.nodes[elbow].joint.axes
        for (j in axes.indices) {
            if (!axes[j].rotation || !axes[j].writable) continue
            step.axis.rotationAxis(elbow, j, bend)
            bend.cross(ray)
            if (project(bend)) return
        }
        bend.orthogonalize(ray)
    }

    /** 每个弯曲分支均从本步动画独立构造。调用方可以在评分前按实际关节约束修正。 */
    inline fun seed(chain: IKChain, evaluate: () -> Unit = { step.consider(chain) }) {
        val root = chain.path[chain.shoulder]
        val elbow = chain.path[chain.elbow]
        step.pivot(root, shoulder)
        step.pivot(elbow, initialElbow)
        val a = shoulder.distance(initialElbow)
        val b = initialElbow.distance(step.tip)
        if (a < EPS || b < EPS || !a.isFinite() || !b.isFinite()) return
        val distance = ray.set(step.goal).sub(shoulder).length()
        if (distance < EPS) {
            ray.set(step.tip).sub(shoulder)
            if (ray.lengthSquared() < EPS * EPS) ray.set(initialElbow).sub(shoulder)
        }
        ray.normalize()
        chooseBend(chain, elbow)
        val d = distance.coerceIn(abs(a - b), a + b)
        val along = if (d < EPS) 0f else (sq(a) - sq(b) + sq(d)) / (2f * d)
        val height = sqrt((sq(a) - sq(along)).coerceAtLeast(0f))
        end.set(shoulder).fma(d, ray)
        val axes = step.skeleton.nodes[elbow].joint.axes
        val hinge = axes.indices.singleOrNull { axes[it].rotation && axes[it].writable }
        val canTwist = step.skeleton.nodes[root].joint.ball && step.canRotate(root) &&
            hinge != null && step.canRotate(elbow)

        for (side in 0..1) {
            if (side == 1 && height < EPS) break
            goalElbow.set(shoulder).fma(along, ray).fma(if (side == 0) height else -height, bend)
            for (twist in 0..(if (canTwist) 2 else 0)) {
                step.start(chain)
                for (k in chain.shoulder until chain.elbow) step.axis.adjust(chain, k, goalElbow, elbow)
                if (twist != 0 && hinge != null) alignHinge(chain, root, elbow, hinge, twist == 2)
                for (k in chain.elbow until chain.size) step.axis.adjust(chain, k, end)
                evaluate()
            }
        }
    }

    /** 只绕上臂扭转肩球关节，让肘铰链的可动平面与解析平面重合。 */
    private fun alignHinge(chain: IKChain, root: Int, elbow: Int, axisIndex: Int, reverse: Boolean) {
        val pose = step.pose
        u.set(goalElbow).sub(shoulder).normalize()
        u.cross(v.set(end).sub(goalElbow), w)
        if (w.lengthSquared() < EPS * EPS) return
        if (reverse) w.negate()
        step.axis.rotationAxis(elbow, axisIndex, v)
        v.fma(-u.dot(v), u)
        if (v.lengthSquared() < EPS * EPS) return
        val dot = v.dot(w)
        val twist = atan2(u.dot(v.cross(w)), dot)
        pose.mount(root).getUnnormalizedRotation(q).normalize().conjugate().transform(u)
        pose.rotation(root).premul(q.rotationAxis(twist, u)).normalize()
        for (k in chain.shoulder until chain.size) pose.fk(chain.path[k])
        step.sample(chain)
    }
}
