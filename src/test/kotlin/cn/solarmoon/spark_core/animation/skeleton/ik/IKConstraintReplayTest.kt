package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.*
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Axis.Y
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Plane.XZ
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 三次转向的两侧独立链，各 460 步。重放只使用根空间的请求和输入轴角。
 * 完整任务的输出角只供独立实例验证可行性，绝不作为搜索初值。
 * 三轴按各自安装帧中的 -Z、-Y、-X 排列。原装配中恒为零的只读平移轴已省去。
 */
class IKConstraintReplayTest {
    private val end = SkeletonAnchor(2, Matrix4f().translation(0f, -.0940625f, 0f))
    private val box = Array(8) { i ->
        Vector3f(if (i and 1 == 0) -.2625f else .2625f, if (i and 2 == 0) 0f else .188125f,
            if (i and 4 == 0) -.525f else .525f)
    }

    private fun skeleton(left: Boolean): Skeleton {
        fun mount(x: Float, y: Float, z: Float) =
            Matrix4f().rotationY(Math.PI.toFloat()).setTranslation(if (left) -x else x, y, z)
        fun joints(yz: Float, lowerX: Float, upperX: Float) = JointDefinition.of(
            JointAxis(Vector3f(0f, 0f, -1f), lower = -yz, upper = yz),
            JointAxis(Vector3f(0f, -1f, 0f), lower = -yz, upper = yz),
            JointAxis(Vector3f(-1f, 0f, 0f), lower = lowerX, upper = upperX)
        )
        return Skeleton(listOf(
            SkeletonNode("a", -1, joints(.7853982f, -1.0471976f, 1.0471976f),
                mount(.33118752f, -.23843753f, -.0546875f), mount(-.24303123f, .15732169f, .84249383f)),
            SkeletonNode("b", 0, joints(.5235988f, -1.3962634f, 1.5707964f),
                mount(.0032812357f, -.4923656f, -.43281847f), mount(-.0021874905f, .23187488f, -.14874998f)),
            SkeletonNode("c", 1, joints(.5235988f, -1.5707964f, 1.5707964f),
                mount(-.005468726f, -.34068125f, -.12849417f), mount(.0054687858f, .1515063f, -.05193168f))
        ))
    }

    private fun task(groups: Int): IKConstraints {
        val b = IKConstraints.builder().minProjection(Y, box, 0f, 0f).then().distance(XZ, 0f, 0f)
        if (groups >= 3) b.then().align(Y, Y)
        if (groups >= 4) b.then().twist(Y, 0f, 0f)
        return b.build()
    }

    private val position = task(2)
    private val aligned = task(3)
    private val complete = task(4)

    private class Sample(columns: List<String>) {
        val clip = columns[0] + columns[1]
        val step = columns[2].toInt()
        val planted = columns[3] == "1"
        val prefix = columns[4].toInt()
        val original = IntArray(3) { columns[5 + it].toInt() }
        private val values = columns.drop(8).map(String::toFloat)
        val point = Vector3f(values[0], values[1], values[2])
        val rotation = Quaternionf(values[3], values[4], values[5], values[6])
        val animation = values.subList(7, 16)
        val witness = values.subList(16, 25)
    }

    private inner class Player(skeleton: Skeleton, warm: Boolean) {
        val instance = SkeletonInstance(skeleton)
        val chain = instance.bind(end, 0).apply {
            iterationBudget = instance.settings.maxIterations
            warmStart = warm
        }

        fun solve(sample: Sample, task: IKConstraints, angles: List<Float>): IKSolveResult {
            instance.beginStep()
            val pose = instance.basePose
            for (i in 0..2) {
                for (k in 0..2) pose.coordinates(i)[k] = angles[3*i + k]
                pose.compose(i)
            }
            instance.submit(chain, task, sample.point, sample.rotation)
            instance.solve()
            return instance.result(chain)
        }
    }

    @Test
    fun relaxingAFeasibleTaskPreservesReachabilityWithAndWithoutHistory() {
        val clips = requireNotNull(javaClass.getResourceAsStream("/ik/turn.csv")).bufferedReader().useLines { lines ->
            lines.drop(1).map { Sample(it.split(',')) }.groupBy { it.clip }
        }
        assertEquals(6, clips.size)
        val originalMisses = IntArray(3)
        val known = IntArray(4)
        val failures = mutableListOf<String>()
        for ((key, samples) in clips) {
            assertEquals(460, samples.size)
            val sk = skeleton(key.endsWith('l'))
            val check = Player(sk, false)
            val tracks = List(4) { listOf(Player(sk, false), Player(sk, true)) }
            for ((i, s) in samples.withIndex()) {
                assertEquals(samples.first().step + i, s.step)
                val tasks = listOf(position, aligned, if (s.planted) aligned else position, complete)
                // 验证每个记录的候选无需迭代就能满足声称的前缀。少于两组没有对应的对照任务。
                if (s.prefix >= 2) {
                    val result = check.solve(s, taskForPrefix(s.prefix), s.witness)
                    assertTrue(result.converged && result.iterations == 0, "invalid witness $key/${s.step}")
                }
                for ((k, task) in tasks.withIndex()) {
                    val feasible = s.prefix >= task.groupCount
                    if (feasible) {
                        known[k]++
                        if (k < 3 && s.original[k] < task.groupCount) originalMisses[k]++
                    }
                    // 即便当前步没有可行性证明也要重放，保证下一步有真实的连续历史。
                    for (player in tracks[k]) {
                        val r = player.solve(s, task, s.animation)
                        assertTrue(r.iterations <= r.iterationLimit)
                        if (feasible && !r.converged) {
                            failures += "$key/${s.step} track=$k warm=${player.chain.warmStart} prefix=${r.satisfiedPrefix()}"
                        }
                    }
                }
            }
        }
        assertArrayEquals(intArrayOf(1006, 88, 249), originalMisses)
        assertArrayEquals(intArrayOf(2685, 2608, 2642, 2598), known)
        assertTrue(failures.isEmpty()) { "${failures.size} misses: ${failures.take(5)}" }
    }

    private fun taskForPrefix(n: Int) = when (n) {
        2 -> position
        3 -> aligned
        4 -> complete
        else -> error("Unexpected prefix $n")
    }
}
