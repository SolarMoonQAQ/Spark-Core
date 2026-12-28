package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Quaternionf
import org.joml.Vector3f

/** 只保存当前路径的局部修正量。按本步原始动画重建初值，再由共用路径做限位投影和 FK。 */
internal class IKCorrections(chain: IKChain, skeleton: Skeleton) {
    private val mask = IntArray(chain.size)
    private val rotations = Array(chain.size) { k ->
        if (skeleton.nodes[chain.node(k)].joint.ball) Quaternionf() else null
    }
    private val offsets = Array(chain.size) { k ->
        val count = skeleton.nodes[chain.node(k)].joint.axes.size
        if (count > 0) FloatArray(count * 2) else null
    }
    var canPredict = false
        private set
    var unfinished = false
        private set
    private val goal = Vector3f()
    private val orientation = Quaternionf()
    private var previous = Long.MIN_VALUE
    private var position = false
    private var rotation = false

    fun invalidate() {
        previous = Long.MIN_VALUE
        canPredict = false
        unfinished = false
    }

    fun record(step: IKSolveContext, chain: IKChain, active: IntArray, number: Long) {
        previous = number
        canPredict = false
        val predict = chain.result.warmStarted && !unfinished
        unfinished = step.useDls && !chain.result.converged
        if (unfinished) {
            goal.set(step.goal)
            if (step.useRotation) orientation.set(step.orientation)
        }
        position = step.usePosition
        rotation = step.useRotation
        for (k in chain.path.indices) {
            val i = chain.path[k]
            mask[k] = active[i]
            if (mask[k] == 0) continue
            // 自由球关节保存 Q解 · inverse(Q动画)，在下一步从左侧叠加。
            rotations[k]?.let { q ->
                q.set(step.base.rotation(i)).conjugate().premul(step.pose.rotation(i)).normalize()
            }
            val delta = offsets[k] ?: continue
            val current = step.pose.coordinates(i)
            val base = step.base.coordinates(i)
            // 前半段为本步修正，后半段按连续两步的差值外推。只有连续跟踪时才试用外推值。
            for (j in current.indices) {
                val v = current[j] - base[j]
                delta[j + current.size] = v + (v - delta[j])
                delta[j] = v
            }
            if (predict && !unfinished) canPredict = true
        }
    }

    fun matches(step: IKSolveContext, chain: IKChain, active: IntArray, number: Long): Boolean {
        if (previous + 1 != number || position != step.usePosition || rotation != step.useRotation) return false
        if (unfinished) {
            if (!step.useDls) return false
            var change = goal.distanceSquared(step.goal) * step.invLength2
            if (rotation) change += sq(angle(orientation, step.orientation) / PI_F)
            if (change > sq(0.05f)) return false
        }
        for (k in chain.path.indices) {
            if (mask[k] != active[chain.path[k]]) return false
        }
        return true
    }

    fun apply(pose: SkeletonPose, k: Int, i: Int, predict: Boolean) {
        rotations[k]?.let { pose.rotation(i).premul(it).normalize() }
        val delta = offsets[k] ?: return
        val coordinates = pose.coordinates(i)
        val start = if (predict) coordinates.size else 0
        for (j in coordinates.indices) coordinates[j] += delta[start + j]
    }
}
