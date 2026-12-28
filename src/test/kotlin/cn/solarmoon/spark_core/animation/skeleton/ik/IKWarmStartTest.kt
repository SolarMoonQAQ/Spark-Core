package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.JointAxis
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance
import cn.solarmoon.spark_core.animation.skeleton.SkeletonNode
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class IKWarmStartTest {
    private fun radians(value: Double) = Math.toRadians(value).toFloat()

    private fun axis(v: Vector3f, min: Double, max: Double, initial: Double = 0.0) =
        JointAxis(v, lower = radians(min), upper = radians(max), reference = radians(initial))

    private val x = Vector3f(1f, 0f, 0f)
    private val y = Vector3f(0f, 1f, 0f)
    private val z = Vector3f(0f, 0f, 1f)
    private val shoulder = JointDefinition.of(
        axis(x, -50.0, 165.0, 22.7444), axis(y, -65.0, 80.0, -28.0649), axis(z, -80.0, 20.0, -2.3454)
    )
    private val elbow = JointDefinition.of(
        axis(x, -3.0, 145.0, 65.0), axis(y, -80.0, 85.0), axis(z, -12.0, 12.0)
    )
    private val arm = Skeleton(listOf(
        SkeletonNode("shoulder", joint = shoulder),
        SkeletonNode("elbow", 0, elbow, Matrix4f().translation(0f, -.25955694f, 0f))
    ))
    private val hand = SkeletonAnchor(1, Matrix4f().translation(0f, -.29659656f, 0f))
    private val input = SkeletonPose(arm)

    /** 由合法的连续关节角产生目标。命中和迭代数均以同一条轨迹的冷启动为对照。 */
    private fun target(k: Int): PoseSample {
        val phi = k * 2 * PI / 128
        input.coordinates(0)[0] = radians(30 + 24 * sin(phi))
        input.coordinates(0)[1] = radians(-24 + 16 * cos(phi))
        input.coordinates(0)[2] = radians(-5 + 15 * sin(2 * phi))
        input.coordinates(1)[0] = radians(70 + 23 * cos(phi))
        input.coordinates(1)[1] = radians(20 * sin(phi))
        input.coordinates(1)[2] = radians(6 * cos(phi))
        input.compose(0)
        input.compose(1)
        val m = input.fk().anchor(hand)
        return PoseSample(m.getTranslation(Vector3f()), m.getNormalizedRotation(Quaternionf()))
    }

    @Test
    fun twoBoneWarmStartReducesIterationsWithoutOverwritingAnimation() {
        val cold = SkeletonInstance(arm)
        val warm = SkeletonInstance(arm)
        val a = cold.bind(hand, strategy = IKStrategy.TWO_BONE)
        val b = warm.bind(hand, strategy = IKStrategy.TWO_BONE).apply { warmStart = true }
        var baseline = 0
        var iterations = 0
        var hits = 0
        repeat(128) { k ->
            val goal = target(k)
            cold.beginStep()
            warm.beginStep()
            cold.submitSample(a, goal)
            warm.submitSample(b, goal)
            cold.solve()
            warm.solve()
            assertFalse(cold.result(a).warmStarted)
            val result = warm.result(b)
            if (result.warmStarted) hits++
            if (k == 0) assertFalse(result.warmStarted)
            assertTrue(result.converged, "sample $k")
            assertTrue(result.iterations <= warm.settings.maxIterations)
            val m = warm.pose.anchor(hand)
            assertTrue(m.getTranslation(Vector3f()).distance(goal.position!!) <= warm.settings.positionTolerance)
            assertTrue(angle(m.getNormalizedRotation(Quaternionf()), goal.rotation!!) <= warm.settings.rotationTolerance)
            for (i in 0..1) {
                assertArrayEquals(cold.basePose.coordinates(i), warm.basePose.coordinates(i))
                assertEquals(cold.basePose.rotation(i), warm.basePose.rotation(i))
                for ((j, axis) in arm.nodes[i].joint.axes.withIndex()) {
                    assertTrue(warm.pose.coordinates(i)[j] in axis.lower..axis.upper)
                }
            }
            baseline += cold.result(a).iterations
            iterations += result.iterations
        }
        assertTrue(hits > 100)
        assertTrue(iterations < baseline * 0.6, "warm $iterations, cold $baseline")
    }

    @Test
    fun inactiveInvalidOrIncompatibleTasksDiscardHistory() {
        val rig = SkeletonInstance(arm)
        val chain = rig.bind(hand).apply { warmStart = true }
        val goal = target(0)
        fun step(t: PoseSample? = goal, weight: Float = 1f): Boolean {
            rig.beginStep()
            rig.ikWeights[0] = weight
            if (t != null) rig.submitSample(chain, t)
            rig.solve()
            return rig.result(chain).warmStarted
        }
        assertFalse(step())
        assertTrue(step())
        assertEquals(0, rig.result(chain).iterations)
        chain.clearHistory()
        assertFalse(step())
        assertTrue(step())
        chain.warmStart = false
        assertFalse(step())
        chain.warmStart = true
        assertFalse(step())
        assertFalse(step(null))
        assertFalse(rig.hasContribution(0))
        assertFalse(step())
        assertTrue(step())
        assertFalse(step(PoseSample(goal.position, goal.rotation, 0f)))
        assertEquals(IKStatus.INACTIVE, rig.result(chain).status)
        assertFalse(step())
        assertFalse(step(PoseSample(Vector3f(Float.NaN, 0f, 0f))))
        assertEquals(IKStatus.INVALID_INPUT, rig.result(chain).status)
        assertFalse(step())
        assertFalse(step(weight = 0f))
        assertFalse(rig.hasContribution(0))
        assertArrayEquals(rig.basePose.coordinates(0), rig.pose.coordinates(0))
        assertFalse(step())
        assertFalse(step(weight = 0.5f))
        assertFalse(step())
        assertFalse(step(PoseSample(goal.position)))
        assertFalse(step())
        assertFalse(step(PoseSample(rotation = goal.rotation)))
        assertFalse(step())
        assertFalse(step(target(64)))
    }

    @Test
    fun ballJointKeepsTheCurrentClipsTwistAndUsesTheCurrentAnchor() {
        val link = Matrix4f().translation(1f, 0f, 0f)
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("upper"),
            SkeletonNode("lower", 0, JointDefinition.BALL, link),
            SkeletonNode("wrist", 1, JointDefinition.BALL, link)
        )))
        val grip = SkeletonAnchor(2, Matrix4f().translation(.2f, 0f, 0f))
        val chain = rig.bind(grip, strategy = IKStrategy.CCD).apply { warmStart = true }
        val position = Vector3f(1f, 1f, 0f)
        val orientation = Quaternionf().rotateZ(.7f)
        rig.beginStep()
        rig.submitPose(chain, position, orientation)
        rig.solve()
        assertTrue(rig.result(chain).converged)
        // 绕挂点轴的基础动画扭转恰好等于目标的变化。叠上同一局部修正即可保持命中。
        repeat(64) { sample ->
            val twist = sample * .015f
            rig.beginStep()
            rig.basePose.rotation(2).rotateX(twist)
            val next = Quaternionf(orientation).rotateX(twist)
            rig.submitPose(chain, position, next)
            rig.solve()
            val result = rig.result(chain)
            assertTrue(result.warmStarted)
            assertTrue(result.converged)
            assertEquals(0, result.iterations)
            assertEquals(Quaternionf().rotateX(twist), rig.basePose.rotation(2))
            val current = rig.pose.anchor(grip)
            assertTrue(current.getTranslation(Vector3f()).distance(position) <= rig.settings.positionTolerance)
            assertTrue(angle(current.getNormalizedRotation(Quaternionf()), next) <= rig.settings.rotationTolerance)
        }
    }

    @Test
    fun currentAnimationSelectsTheBendingSideEvenAfterAnOppositeReach() {
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("a"),
            SkeletonNode("b", 0, JointDefinition.BALL, Matrix4f().translation(1f, 0f, 0f))
        )))
        val grip = SkeletonAnchor(1, Matrix4f().translation(1f, 0f, 0f))
        val task = rig.bind(grip).apply { warmStart = true }
        fun reach(angle: Float): Vector3f {
            rig.beginStep()
            rig.basePose.rotation(0).rotationZ(angle)
            rig.basePose.rotation(1).rotationZ(-2f * angle)
            rig.submitPosition(task, Vector3f(1f, 0f, 0f))
            rig.solve()
            assertTrue(rig.result(task).converged)
            return rig.pose.global(1).getTranslation(Vector3f())
        }
        val initial = reach(.45f)
        val opposite = reach(-.45f)
        assertTrue(initial.distance(opposite) > 1.5f)
        rig.beginStep()
        rig.solve()
        assertTrue(reach(.45f).distance(initial) < 1e-5f)
    }

    @Test
    fun twoBoneBudgetStillAppliesToWarmIterationsAndFailuresDoNotFeedBack() {
        val rig = SkeletonInstance(arm, IKSettings(maxIterations = 8))
        val chain = rig.bind(hand, strategy = IKStrategy.TWO_BONE).apply { warmStart = true }
        var lastFailedWarm = false
        var failures = 0
        repeat(128) { k ->
            rig.beginStep()
            rig.submitSample(chain, target(k))
            rig.solve()
            val result = rig.result(chain)
            assertTrue(result.iterations <= 8)
            if (lastFailedWarm) assertFalse(result.warmStarted)
            lastFailedWarm = result.warmStarted && !result.converged
            if (lastFailedWarm) failures++
        }
        assertTrue(failures > 0)
    }
}
