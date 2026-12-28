package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.PoseSeed
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 关节列是挂点在 B 中的瞬时运动。组内将全部约束行压缩到最多六个独立方向，
 * 下组只能使用前组的零空间。阻尼只参与步长计算，保留方向使用无阻尼正交基。
 */
internal class DampedLeastSquaresSolver(skeleton: Skeleton, path: IntArray) : IKSolver {
    private val capacity = path.sumOf { i ->
        val joint = skeleton.nodes[i].joint
        if (joint.ball) 3 else joint.axes.count { it.writable }
    }
    private val columns = Array(capacity) { DoubleArray(6) }
    private val lower = DoubleArray(capacity)
    private val upper = DoubleArray(capacity)
    private val delta = DoubleArray(capacity)
    private val toBase = DoubleArray(capacity)
    private val factor = DoubleArray(capacity)
    private val row = DoubleArray(capacity)
    private val projected = DoubleArray(capacity)
    private val basis = Array(6) { DoubleArray(capacity) }
    private val fixed = BooleanArray(capacity)
    private val matrix = Array(6) { DoubleArray(6) }
    private val coefficients = DoubleArray(6)
    private val motion = DoubleArray(6)
    private val endpoint = Vector3f()
    private var maxWeight = 0.0
    private var rank = 0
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
        val provisionalWarmStart = warm && !step.accepted && chain.rules.searchByResidual
        val limit = step.iterationLimit
        if (chain.rules.poseSeed == PoseSeed.INITIAL) {
            approachReference(chain, step, retry = false)
            step.restoreBest(chain)
            if (step.reached()) return
        }
        refine(chain, step, 8, provisional = provisionalWarmStart)
        if (!chain.rules.simple) {
            step.restoreBest(chain)
            // 在局部曲率大或活动边界切换处，低组的一阶零空间步可能破坏高组。
            // 回到实际最优候选，先单独恢复未满足的前缀，再逐级开放剩余行。
            var last = -1
            while (!step.reached() && chain.result.iterations < limit) {
                val prefix = chain.geometry.firstMiss
                if (prefix <= last || prefix >= chain.rules.groupCount - 1) break
                last = prefix
                refine(chain, step, limit, maxGroup = prefix)
                step.restoreBest(chain)
            }
            if (chain.rules.poseSeed == PoseSeed.RETRY && !step.reached() && chain.result.iterations < limit) {
                // 回到本步动画，沿相容参考位姿尝试另一条路径。全程共享预算和原任务的最优解。
                step.start(chain)
                approachReference(chain, step, retry = true)
                if (!step.reached()) refine(chain, step, limit, provisional = true)
                step.restoreBest(chain)
            }
            if (chain.rules.hasPoint && !step.reached() && chain.standardSolver === TwoBoneSolver &&
                chain.result.iterations < limit) {
                step.start(chain)
                step.limb.seed(chain)
                step.restoreBest(chain)
                refine(chain, step, limit)
            }
            return
        }
        // 统一出口会恢复本步最佳姿态。预算已用尽时不再尝试其它初值。
        if (chain.result.iterations >= limit || step.reached() || warm && chain.iterationBudget == null) return
        step.restoreBest(chain)
        if (step.reached()) return

        // 受限关节上，初始误差更小的肘点也可能落在死角。两侧各自修正后再比较。
        if (step.usePosition && chain.standardSolver === TwoBoneSolver) {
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

    private fun approachReference(chain: IKChain, step: IKSolveContext, retry: Boolean) {
        // 为原任务留一轮。若参考系不可达，沿当前候选先修复最高优先级的未达标组。
        val remaining = step.iterationLimit - chain.result.iterations
        refine(chain, step, min(6, remaining - 1), seed = true)
        if (step.reached()) return
        val miss = chain.geometry.firstMiss
        if (miss < chain.rules.groupCount - 1) refine(chain, step, 6, maxGroup = miss, provisional = retry)
    }

    private fun refine(chain: IKChain, step: IKSolveContext, rounds: Int, seed: Boolean = false,
                       maxGroup: Int = Int.MAX_VALUE, provisional: Boolean = false) {
        val position = step.settings.positionTolerance * sqrt(step.invLength2)
        val radius2 = 2.0 * if (step.useRotation) min(position, step.settings.rotationTolerance) else position
        var previous = step.consider(chain)
        var offBest = provisional || previous != step.bestScore
        repeat(min(rounds, step.iterationLimit - chain.result.iterations)) {
            val reached = step.reached()
            val damping = 0.015 + 0.1 * min(1.0, sqrt(previous.toDouble()))
            linearize(chain, step)
            if (maxGroup != Int.MAX_VALUE) {
                if (chain.geometry.firstMiss > maxGroup) return
                chain.geometry.truncate(maxGroup)
            }
            if (seed) chain.geometry.seedPose()
            if (!solveBounded(chain, damping*damping, radius2, reached, step.settings.minImprovement)) return
            var largest = 0.0
            for (i in 0 until count) {
                delta[i] *= factor[i]
                largest = maxOf(largest, abs(delta[i]))
            }
            if (!largest.isFinite() || largest < 1e-9) return
            val scale = min(1.0, 0.65 / largest)
            apply(chain, step, scale)
            chain.result.iterations++
            var score = step.consider(chain)
            if (seed && step.reached()) return
            // 试探点刚好修复了指定前缀，即便它暂时没获选，也能从这里接着求剩余各组。
            if (provisional && chain.geometry.firstMiss > maxGroup) return
            if (!seed && !chain.rules.simple && !step.accepted) {
                // 切向的一阶步可能因曲率偏离已满足的高组。允许继续降低总残差，
                // 下一轮用真实姿态重建雅可比。未优于已存结果的试探不会发布或写进历史。
                if (!reached && score < previous && (chain.rules.searchByResidual || maxGroup != Int.MAX_VALUE)) {
                    previous = score
                    offBest = true
                    return@repeat
                }
                // 半步只能从求导时的姿态出发，不能把试探点的增量加到另一个历史最优解上。
                if (offBest) return
                step.restoreBest(chain)
                apply(chain, step, scale * .5)
                score = step.consider(chain)
                if (!step.accepted) {
                    step.restoreBest(chain)
                    return
                }
            }
            offBest = false
            if (chain.rules.simple && !reached && !step.reached() && previous - score <= step.settings.minImprovement) return
            previous = score
        }
    }

    private fun linearize(chain: IKChain, step: IKSolveContext) {
        chain.geometry.evaluate(chain,step,derivatives = true)
        count = 0
        maxWeight = 0.0
        for (i in chain.path) {
            if (!step.canRotate(i) && !step.canSlide(i)) continue
            val weight = sqrt(step.weight(i).toDouble())
            maxWeight = maxOf(maxWeight, weight*weight)
            step.pivot(i, arm).negate().add(step.tip)
            val joint = step.skeleton.nodes[i].joint
            if (joint.ball) {
                q.set(step.pose.rotation(i)).conjugate().premul(step.base.rotation(i))
                rotationVector(toBase, count, 1.0)
                for (j in 0..2) {
                    step.pose.mount(i).getColumn(j, axis).normalize()
                    column(step, true, weight, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
                }
            } else {
                for (j in joint.axes.indices) {
                    val a = joint.axes[j]
                    if (!a.writable || !(if (a.rotation) step.canRotate(i) else step.canSlide(i))) continue
                    if (a.rotation) step.axis.rotationAxis(i, j, axis)
                    else step.pose.mount(i).transformDirection(a.axis, axis)
                    val current = step.pose.coordinates(i)[j]
                    toBase[count] = (step.base.coordinates(i)[j] - current).toDouble()
                    column(step, a.rotation, weight, a.lower - current, a.upper - current)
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

    private fun column(step: IKSolveContext, rotate: Boolean, weight: Double, lo: Float, hi: Float) {
        val c = columns[count]
        val unit = if (rotate) weight else weight / (sqrt(step.invLength2) * PI)
        if (rotate) axis.cross(arm, v) else v.set(axis)
        step.orientation.transformInverse(v)
        if (rotate) step.orientation.transformInverse(axis) else axis.zero()
        c[0] = v.x * unit
        c[1] = v.y * unit
        c[2] = v.z * unit
        c[3] = axis.x * unit
        c[4] = axis.y * unit
        c[5] = axis.z * unit
        factor[count] = unit
        toBase[count] /= unit
        lower[count] = lo / unit
        upper[count] = hi / unit
        fixed[count] = false
        count++
    }

    private fun removeComponent(vector: DoubleArray, unit: DoubleArray): Double {
        var dot = 0.0
        for (k in 0 until count) dot += vector[k] * unit[k]
        for (k in 0 until count) vector[k] -= dot * unit[k]
        return dot
    }

    private fun project(line: IKGeometry.Row, c: DoubleArray): Double {
        val l = line.linear
        val a = line.angular
        return l.x*c[0] + l.y*c[1] + l.z*c[2] + a.x*c[3] + a.y*c[4] + a.z*c[5]
    }

    /** 行在本组正交基上的分量用于累加法方程，相关行也会贡献右端项。 */
    private fun accumulate(line: IKGeometry.Row, start: Int) {
        var rhs = line.rhs.toDouble()
        var norm = 0.0
        for (k in 0 until count) {
            val x = project(line, columns[k])
            rhs -= delta[k]*x
            row[k] = if (fixed[k]) 0.0 else x
            norm += row[k]*row[k]
        }
        for (j in 0 until rank) coefficients[j] = removeComponent(row,basis[j])
        var length2 = 0.0
        for (k in 0 until count) length2 += row[k]*row[k]
        if (rank < 6 && length2 > norm*1e-12) {
            val length = sqrt(length2)
            for (k in 0 until count) basis[rank][k] = row[k]/length
            coefficients[rank++] = length
        }
        for (i in start until rank) {
            solution[i-start] += coefficients[i]*rhs
            for (j in start..i) matrix[i-start][j-start] += coefficients[i]*coefficients[j]
        }
    }

    private fun solveGroups(chain: IKChain, diagonal: Double, radius2: Double) {
        val geometry = chain.geometry
        rank = 0
        var index = 0
        for (k in 0 until count) if (!fixed[k]) delta[k] = 0.0
        while (index < geometry.count && rank < 6) {
            val start = rank
            val group = geometry.rows[index].group
            solution.fill(0.0)
            for (i in 0..5) matrix[i].fill(0.0)
            while (index < geometry.count && geometry.rows[index].group == group) {
                val r = geometry.rows[index++]
                if (r.active) accumulate(r,start)
            }
            if (start == rank) continue
            for (i in 0 until rank-start) {
                // 整条链只有低权重轴时也能履行任务。纯平移的局部模型是精确线性的。
                val damping = if (chain.strategy == IKStrategy.DLS || !chain.rules.simple) diagonal else 1e-10
                // 阻尼跟随关节整体参与度。按投影后的行长衰减会在接近奇异时放大自由扭转。
                matrix[i][i] += damping * maxWeight
            }
            solvePositiveDefinite(rank-start)
            // 接近奇异时低组可能需要很大的零空间转动来消除极小的方向误差。
            // 由高组位置容差约束二阶余项，下一轮按实际 FK 重建可用方向。
            var norm = 0.0
            for (j in start until rank) norm += solution[j-start]*solution[j-start]
            val scale = if (start > 0 && chain.rules.hasPoint && chain.rules.poseSeed != PoseSeed.INITIAL && radius2 > 0 && norm > radius2)
                sqrt(radius2/norm) else 1.0
            for (j in start until rank) {
                for (k in 0 until count) delta[k] += basis[j][k]*solution[j-start]*scale
            }
        }
    }

    /** 只有预测越界才激活区间。径向外界取沿候选方向的支撑平面，中心处也可用。 */
    private fun activate(geometry: IKGeometry): Boolean {
        motion.fill(0.0)
        for (k in 0 until count) for (j in 0..5) motion[j] += columns[k][j]*delta[k]
        for (i in 0 until geometry.count) {
            val r = geometry.rows[i]
            if (r.active) continue
            if (r.radialMask != 0) {
                endpoint.set(r.center)
                for (j in 0..2) if (r.radialMask and (1 shl j) != 0)
                    endpoint.setComponent(j,endpoint[j] + motion[j].toFloat())
                val unit = r.linear.length()
                val len = endpoint.length()
                val change = (len - r.center.length()) * unit
                if (change in r.lo..r.hi) continue
                if (len > EPS) r.linear.set(endpoint).mul(unit/len)
                r.rhs = change.coerceIn(r.lo,r.hi) + r.center.length()*unit - r.center.dot(r.linear)
            } else {
                val x = project(r,motion).toFloat()
                if (x in r.lo..r.hi) continue
                r.rhs = x.coerceIn(r.lo,r.hi)
            }
            r.active = true
            return true
        }
        return false
    }

    private fun solveBounded(chain: IKChain, diagonal: Double, radius2: Double, reached: Boolean, threshold: Float): Boolean {
        // 每轮从空活动集开始，轮内每次至少锁一项，下一轮重新允许朝内运动。
        repeat(count + chain.geometry.count + 1) { pass ->
            if (pass != 0) chain.result.boundaryResolves++
            solveGroups(chain,diagonal,radius2)
            for (k in 0 until count) projected[k] = if (fixed[k]) 0.0 else toBase[k]
            for (j in 0 until rank) removeComponent(projected,basis[j])
            var norm = 0.0
            for (k in 0 until count) norm += projected[k]*projected[k]
            if (pass == 0 && reached && norm <= threshold*PI*PI) return false
            val scale = if (norm > radius2) sqrt(radius2/norm) else 1.0
            var block = -1
            var fraction = 1.0
            for (k in 0 until count) {
                if (fixed[k]) continue
                delta[k] += scale*projected[k]
                val d = delta[k]
                if (d == 0.0) continue
                val f = d.coerceIn(lower[k],upper[k])/d
                if (f < fraction) {
                    block = k
                    fraction = f
                }
            }
            if (block >= 0) {
                delta[block] = delta[block].coerceIn(lower[block],upper[block])
                fixed[block] = true
            } else if (!activate(chain.geometry)) return true
        }
        return false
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
            if (step.canRotate(i) || step.canSlide(i)) {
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
                        if (!a.writable || !(if (a.rotation) step.canRotate(i) else step.canSlide(i))) continue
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
