package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 以末端位置和旋转向量为残差的阻尼最小二乘。每个绑定独占工作区。
 * 主任务用 Jᵀ (J Jᵀ + λ² I)⁻¹ e 同时更新可动轴，线性系统最多六阶。
 * 再沿 J 的零空间撤回对本步基础姿态的多余修正。线性化只生成候选，实际 FK 决定是否保留。
 */
internal class DampedLeastSquaresSolver(skeleton: Skeleton, path: IntArray) : IKSolver {
    private val capacity = path.sumOf { i ->
        val joint = skeleton.nodes[i].joint
        if (joint.ball) 3 else joint.axes.count { it.writable && it.rotation }
    }
    private val columns = Array(capacity) { DoubleArray(6) }
    private val lower = DoubleArray(capacity)
    private val upper = DoubleArray(capacity)
    private val delta = DoubleArray(capacity)
    private val toBase = DoubleArray(capacity)
    private val projected = DoubleArray(capacity)
    private val basis = Array(6) { DoubleArray(capacity) }
    private val fixed = BooleanArray(capacity)
    private val matrix = Array(6) { DoubleArray(6) }
    private val error = DoubleArray(6)
    private val solution = DoubleArray(6)
    private val arm = Vector3f()
    private val axis = Vector3f()
    private val v = Vector3f()
    private val q = Quaternionf()
    private var count = 0

    override fun solve(chain: IKChain, step: IKSolveContext) {
        if (!step.useDls) {
            chain.standardSolver.solve(chain, step)
            return
        }
        if (step.reached()) return
        val warm = step.tryWarmStart(chain)
        // 热启动可能已命中挂点，但仍带着本步不需要的关节修正。
        val limit = step.iterationLimit
        refine(chain, step, 8)
        // 统一出口会恢复本步最佳姿态。预算已用尽时不再尝试其它初值。
        if (chain.result.iterations >= limit || step.reached() || warm && chain.iterationBudget == null) return
        step.restoreBest(chain)
        if (step.reached()) return

        // 受限关节上，初始误差更小的肘点也可能落在死角。两侧各自修正后再比较。
        if (chain.standardSolver === TwoBoneSolver) {
            step.start(chain)
            step.limb.seed(chain) {
                refine(chain, step, 6)
                if (step.reached() || chain.result.iterations >= limit) return
            }
            step.restoreBest(chain)
            if (step.reached() || chain.result.iterations >= limit) return
        }

        // 直链、反向目标或卡在限位时，从原动画做一次 CCD 换个初值。所有尝试共享预算。
        step.start(chain)
        CCDSolver.sweep(chain, step)
        refine(chain, step, 6)
        step.restoreBest(chain)
        if (!step.reached() && chain.result.iterations < limit) {
            refine(chain, step, limit)
            step.restoreBest(chain)
            CCDSolver.refine(chain, step, limit)
        }
    }

    private fun refine(chain: IKChain, step: IKSolveContext, rounds: Int) {
        val size = if (step.useRotation) 6 else 3
        // 零空间只抵消一阶位移。按单位长度小角度余项 θ²/2 和现有末端容差估算
        // 单轮投影的信赖域。它不限制主任务的角度，也不依赖帧间隔或上一帧姿态。
        val position = step.settings.positionTolerance * sqrt(step.invLength2)
        val radius2 = 2.0 * if (step.useRotation) min(position, step.settings.rotationTolerance) else position
        var previous = step.consider(chain)
        repeat(min(rounds, step.iterationLimit - chain.result.iterations)) {
            val reached = step.reached()
            // 误差越大，越保守地使用局部线性化。每次按同一比例缩短所有轴的增量。
            val damping = 0.015 + 0.1 * min(1.0, sqrt(previous.toDouble()))
            linearize(chain, step)
            if (!solveBounded(size, damping * damping, radius2, reached, step.settings.minImprovement)) return
            var largest = 0.0
            for (i in 0 until count) largest = maxOf(largest, abs(delta[i]))
            if (!largest.isFinite() || largest == 0.0) return
            apply(chain, step, min(1.0, 0.65 / largest))
            chain.result.iterations++
            val score = step.consider(chain)
            if (!reached && !step.reached() && previous - score <= step.settings.minImprovement) return
            previous = score
        }
    }

    private fun linearize(chain: IKChain, step: IKSolveContext) {
        val invLength = sqrt(step.invLength2)
        v.set(step.goal).sub(step.tip).mul(invLength)
        error[0] = v.x.toDouble()
        error[1] = v.y.toDouble()
        error[2] = v.z.toDouble()
        if (step.useRotation) {
            q.set(step.rotation).conjugate().premul(step.orientation)
            rotationVector(error, 3, PI)
        }
        count = 0
        for (i in chain.path) {
            if (!step.canRotate(i)) continue
            step.pivot(i, arm).negate().add(step.tip)
            val joint = step.skeleton.nodes[i].joint
            if (joint.ball) {
                // 三列对应安装帧内左乘的小旋转，和下方回写顺序一致。
                q.set(step.pose.rotation(i)).conjugate().premul(step.base.rotation(i))
                rotationVector(toBase, count, 1.0)
                for (j in 0..2) {
                    step.pose.mount(i).getColumn(j, axis).normalize()
                    column(invLength, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
                }
            } else {
                for (j in joint.axes.indices) {
                    val a = joint.axes[j]
                    if (!a.writable || !a.rotation) continue
                    step.axis.rotationAxis(i, j, axis)
                    val current = step.pose.coordinates(i)[j]
                    toBase[count] = (step.base.coordinates(i)[j] - current).toDouble()
                    column(invLength, a.lower - current, a.upper - current)
                }
            }
        }
    }

    /** q 的最短弧旋转向量。末端误差按 π 归一，关节回正量保留弧度。 */
    private fun rotationVector(dest: DoubleArray, start: Int, unit: Double) {
        val len = sqrt(sq(q.x) + sq(q.y) + sq(q.z))
        val factor = if (len > EPS) 2f * atan2(len, abs(q.w)) / len else 2f
        val scale = if (q.w < 0f) -factor / unit else factor / unit
        dest[start] = q.x * scale
        dest[start + 1] = q.y * scale
        dest[start + 2] = q.z * scale
    }

    private fun column(invLength: Float, lo: Float, hi: Float) {
        val c = columns[count]
        axis.cross(arm, v).mul(invLength)
        c[0] = v.x.toDouble()
        c[1] = v.y.toDouble()
        c[2] = v.z.toDouble()
        c[3] = axis.x / PI
        c[4] = axis.y / PI
        c[5] = axis.z / PI
        lower[count] = lo.toDouble()
        upper[count] = hi.toDouble()
        fixed[count] = false
        count++
    }

    /**
     * 任务增量属于 J 的行空间。将“当前姿态到动画”的向量去掉行空间分量，剩下的增量
     * 在一阶近似下不移动挂点，并沿平方距离下降最快的方向回正。投影独立于阻尼，避免回正拉偏目标。
     * 对至多六行做改进 Gram-Schmidt 正交化，无需构造自由度数平方大小的投影矩阵。
     * 返回未截短的投影长度平方，以 π² 归一，与候选的动画偏差同量纲。
     */
    private fun projectToBase(size: Int, radius2: Double): Double {
        var norm2 = 0.0
        for (k in 0 until count) {
            projected[k] = if (fixed[k]) 0.0 else toBase[k]
            norm2 += projected[k] * projected[k]
        }
        if (norm2 == 0.0 || radius2 == 0.0) {
            projected.fill(0.0, 0, count)
            return 0.0
        }
        var rank = 0
        for (i in 0 until size) {
            val row = basis[rank]
            for (k in 0 until count) row[k] = if (fixed[k]) 0.0 else columns[k][i]
            for (j in 0 until rank) removeComponent(row, basis[j])
            var length2 = 0.0
            for (k in 0 until count) length2 += row[k] * row[k]
            if (length2 <= EPS * EPS) continue
            val inv = 1.0 / sqrt(length2)
            for (k in 0 until count) row[k] *= inv
            rank++
            removeComponent(projected, row)
        }
        norm2 = 0.0
        for (k in 0 until count) norm2 += projected[k] * projected[k]
        if (norm2 > radius2) {
            val scale = sqrt(radius2 / norm2)
            for (k in 0 until count) projected[k] *= scale
        }
        return norm2 / (PI * PI)
    }

    private fun removeComponent(vector: DoubleArray, unit: DoubleArray) {
        var dot = 0.0
        for (k in 0 until count) dot += vector[k] * unit[k]
        for (k in 0 until count) vector[k] -= dot * unit[k]
    }

    /** 每固定一个越界轴，主任务和回正都在剩余轴上重新求解。首轮已达标且无需回正时返回 false。 */
    private fun solveBounded(size: Int, diagonal: Double, radius2: Double, reached: Boolean, threshold: Float): Boolean {
        repeat(6) { pass ->
            val improvement = projectToBase(size, radius2)
            if (pass == 0 && reached && improvement <= threshold) return false
            for (i in 0 until size) {
                matrix[i].fill(0.0, 0, i)
                matrix[i][i] = diagonal
                solution[i] = error[i]
            }
            for (k in 0 until count) {
                if (fixed[k]) continue
                val c = columns[k]
                for (i in 0 until size) {
                    val row = matrix[i]
                    for (j in 0..i) row[j] += c[i] * c[j]
                }
            }
            solvePositiveDefinite(size)
            var block = -1
            var excess = 0.0
            for (k in 0 until count) {
                if (fixed[k]) continue
                val c = columns[k]
                var d = projected[k]
                for (i in 0 until size) d += c[i] * solution[i]
                delta[k] = d.coerceIn(lower[k], upper[k])
                val diff = abs(d - delta[k])
                if (diff > excess) {
                    block = k
                    excess = diff
                }
            }
            if (block == -1) return true
            fixed[block] = true
            for (i in 0 until size) error[i] -= columns[block][i] * delta[block]
        }
        return true
    }

    /** 阻尼使矩阵正定。只用下三角做对称消元和回代。 */
    private fun solvePositiveDefinite(size: Int) {
        for (i in 0 until size) {
            val inv = 1.0 / matrix[i][i]
            for (j in i + 1 until size) {
                val factor = matrix[j][i] * inv
                for (k in i + 1..j) matrix[j][k] -= factor * matrix[k][i]
                solution[j] -= factor * solution[i]
            }
        }
        for (i in size - 1 downTo 0) {
            for (j in i + 1 until size) solution[i] -= matrix[j][i] * solution[j]
            solution[i] /= matrix[i][i]
        }
    }

    private fun apply(chain: IKChain, step: IKSolveContext, scale: Double) {
        val pose = step.pose
        var k = 0
        for (i in chain.path) {
            if (step.canRotate(i)) {
                val joint = step.skeleton.nodes[i].joint
                if (joint.ball) {
                    v.set(delta[k], delta[k + 1], delta[k + 2]).mul(scale.toFloat())
                    k += 3
                    val angle = v.length()
                    if (angle > 0f) pose.rotation(i).premul(q.rotationAxis(angle, v)).normalize()
                } else {
                    val coordinates = pose.coordinates(i)
                    for (j in joint.axes.indices) {
                        val a = joint.axes[j]
                        if (!a.writable || !a.rotation) continue
                        val change = (delta[k++] * scale).toFloat()
                        coordinates[j] = (coordinates[j] + change).coerceIn(a.lower, a.upper)
                    }
                    pose.compose(i)
                }
            }
            pose.fk(i)
        }
        step.sample(chain)
    }
}
