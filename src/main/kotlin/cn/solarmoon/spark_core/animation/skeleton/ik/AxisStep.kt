package cn.solarmoon.spark_core.animation.skeleton.ik

import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** 一次坐标更新的工作区。先以绕枢轴的刚性变换试算候选，提交最优值后才更新路径。 */
internal class AxisStep(private val step: IKSolveContext) {
    private val pose = step.pose
    private val pivot = Vector3f()
    private val worldAxis = Vector3f()
    private val localAxis = Vector3f()
    private val from = Vector3f()
    private val to = Vector3f()
    private val v = Vector3f()
    private val w = Vector3f()
    private val q = Quaternionf()
    private val r = Quaternionf()
    private var position = false
    private var rotation = false
    private var current = 0f
    private var reference = 0f
    private var penalty = 0f
    private var ball = -1
    private var bestDelta = 0f
    private var bestCost = 0f

    /**
     * [aim] 只供解析解恢复姿态时使用，此时对齐指定后继枢轴或末端。
     * 常规 CCD 传空值，按实际目标和本步动画偏好评分。
     */
    fun adjust(chain: IKChain, k: Int, aim: Vector3f? = null, child: Int = -1) {
        val i = chain.path[k]
        val joint = step.skeleton.nodes[i].joint
        position = aim != null || step.usePosition
        rotation = aim == null && step.useRotation
        penalty = if (aim == null) step.preference(i) else 0f
        if (joint.ball) {
            if (!step.canRotate(i)) return
            ball = i
            current = 0f
            reference = 0f
            step.pivot(i, pivot)
            if (position) {
                vectors(aim, child)
                if (from.lengthSquared() > EPS * EPS && to.lengthSquared() > EPS * EPS) {
                    from.cross(to, worldAxis)
                    if (worldAxis.lengthSquared() < 1e-12f * from.lengthSquared() * to.lengthSquared()) {
                        if (from.dot(to) < 0f) worldAxis.orthogonalize(from) else worldAxis.zero()
                    }
                    if (worldAxis.lengthSquared() > 0f) updateBall(chain, k)
                }
            }
            if (rotation) {
                orientationDelta()
                worldAxis.set(q.x, q.y, q.z)
                if (worldAxis.lengthSquared() > EPS * EPS) {
                    if (position) vectors(aim, child)
                    updateBall(chain, k)
                }
            }
            return
        }

        ball = -1
        val coords = pose.coordinates(i)
        for (j in joint.axes.indices.reversed()) {
            val axis = joint.axes[j]
            if (!axis.writable) continue
            current = coords[j]
            reference = step.base.coordinates(i)[j]
            if (axis.rotation) {
                if (!step.canRotate(i)) continue
                step.pivot(i, pivot)
                if (position) vectors(aim, child)
                rotationAxis(i, j, worldAxis)
                selectAngle(axis.lower - current, axis.upper - current)
            } else {
                if (!step.canSlide(i) || !position) continue
                pose.mount(i).transformDirection(axis.axis, worldAxis)
                vectors(aim, child)
                // 实际末端平移为 worldAxis * delta，安装坐标系可以带均匀缩放。
                val scale2 = worldAxis.lengthSquared()
                bestDelta = (worldAxis.dot(to.sub(from)) + penalty * (reference - current)) / (scale2 + penalty)
            }
            val chosen = (current + bestDelta).coerceIn(axis.lower, axis.upper)
            if (chosen == current || !chosen.isFinite()) continue
            coords[j] = chosen
            pose.compose(i)
            refresh(chain, k)
        }
    }

    /** 前序只读轴也参与换基，后续轴不会改变本轴方向。 */
    fun rotationAxis(i: Int, j: Int, dest: Vector3f) {
        val axes = step.skeleton.nodes[i].joint.axes
        q.identity()
        for (a in 0 until j) {
            val prior = axes[a]
            if (prior.rotation) q.rotateAxis(pose.coordinates(i)[a], prior.axis)
        }
        q.transform(axes[j].axis, dest)
        pose.mount(i).transformDirection(dest).normalize()
    }

    private fun vectors(aim: Vector3f?, child: Int) {
        if (child == -1) from.set(step.tip) else step.pivot(child, from)
        from.sub(pivot)
        to.set(aim ?: step.goal).sub(pivot)
    }

    private fun orientationDelta() {
        q.set(step.rotation).conjugate().premul(step.orientation)
        if (q.w < 0f) q.set(-q.x, -q.y, -q.z, -q.w)
    }

    private fun updateBall(chain: IKChain, k: Int) {
        worldAxis.normalize()
        pose.mount(ball).getUnnormalizedRotation(q).normalize().conjugate().transform(worldAxis, localAxis)
        selectAngle(-PI_F, PI_F)
        if (bestDelta == 0f) return
        pose.rotation(ball).premul(q.rotationAxis(bestDelta, localAxis)).normalize()
        refresh(chain, k)
    }

    private fun refresh(chain: IKChain, k: Int) {
        for (p in k until chain.size) pose.fk(chain.path[p])
        step.sample(chain)
    }

    /** 包含周期等价角的合法候选，硬限位两端分别评价，避免跨 π 时夹错侧。 */
    private fun selectAngle(lower: Float, upper: Float) {
        val low = max(lower, -2f * PI_F)
        val high = min(upper, 2f * PI_F)
        bestDelta = 0f
        bestCost = cost(0f)
        if (position) {
            v.set(from).fma(-worldAxis.dot(from), worldAxis)
            w.set(to).fma(-worldAxis.dot(to), worldAxis)
            if (v.lengthSquared() > EPS * EPS && w.lengthSquared() > EPS * EPS) {
                val dot = v.dot(w)
                propose(atan2(worldAxis.dot(v.cross(w)), dot), low, high)
            }
        }
        if (rotation) {
            orientationDelta()
            val along = q.x * worldAxis.x + q.y * worldAxis.y + q.z * worldAxis.z
            propose(2f * atan2(along, q.w), low, high)
        }
        // 跨整圈的区间里，端点等价于更近的合法内点。浮点误差不应让轴值跳一圈。
        if (upper - lower < 2f * PI_F) {
            cost(lower)
            cost(upper)
        }
        if (penalty > 0f || position && rotation) {
            // 在解析候选和动画附近寻找折中量。只调慢每轮步长会在多轮后丢失动画偏好。
            if (ball < 0) cost((reference - current).coerceIn(lower, upper))
            var left = max(lower, bestDelta - PI_F)
            var right = min(upper, bestDelta + PI_F)
            // 黄金分割每次保留一个已评分的内点，22 次收缩后 2π 宽区间小于 0.00016 rad。
            val ratio = 0.618034f
            var x = right - ratio * (right - left)
            var y = left + ratio * (right - left)
            var fx = cost(x)
            var fy = cost(y)
            repeat(22) {
                if (fx <= fy) {
                    right = y
                    y = x
                    fy = fx
                    x = right - ratio * (right - left)
                    fx = cost(x)
                } else {
                    left = x
                    x = y
                    fx = fy
                    y = left + ratio * (right - left)
                    fy = cost(y)
                }
            }
        }
    }

    private fun propose(delta: Float, low: Float, high: Float) {
        val turn = 2f * PI_F
        val center = if (penalty > 0f) (reference - current).coerceIn(low, high) else 0f
        var nearest = delta + turn * round((center - delta) / turn)
        if (nearest < low) nearest += turn else if (nearest > high) nearest -= turn
        if (nearest in low..high) cost(nearest)
    }

    private fun cost(delta: Float): Float {
        q.rotationAxis(delta, worldAxis)
        var score = if (position) q.transform(from, v).distanceSquared(to) * step.invLength2 else 0f
        if (rotation) score += sq(angle(q.mul(step.rotation, r), step.orientation) / PI_F)
        if (penalty > 0f) {
            val deviation = if (ball < 0) current + delta - reference else {
                q.rotationAxis(delta, localAxis).mul(pose.rotation(ball), r)
                angle(r, step.base.rotation(ball))
            }
            score += penalty * sq(deviation / PI_F)
        }
        if (score < bestCost || score == bestCost && abs(delta) < abs(bestDelta)) {
            bestCost = score
            bestDelta = delta
        }
        return score
    }
}
