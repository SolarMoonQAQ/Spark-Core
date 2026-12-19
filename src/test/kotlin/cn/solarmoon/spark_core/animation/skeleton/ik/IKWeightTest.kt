package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.JointAxis
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance
import cn.solarmoon.spark_core.animation.skeleton.SkeletonNode
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class IKWeightTest {
    private val rail = JointDefinition.of(JointAxis(Vector3f(1f, 0f, 0f), false, -1f, 1f))

    @Test
    fun redundantSlidersRedistributeWithoutErodingPreference() {
        val skeleton = Skeleton(listOf(
            SkeletonNode("base", joint = rail),
            SkeletonNode("tip", 0, rail, Matrix4f().translation(0f, 1f, 0f))
        ))
        for (budget in listOf(24, 96)) {
            val rig = SkeletonInstance(skeleton, IKSettings(maxIterations = budget))
            val chain = rig.bind(skeleton.pivot("tip"))
            for (weight in listOf(1f, .1f, 0f)) {
                rig.beginStep()
                rig.ikWeights[1] = weight
                rig.submit(chain, IKTarget(Vector3f(.8f, 1f, 0f)))
                rig.solve()
                assertEquals(.8f, rig.pose.global(1).m30(), 1e-5f)
                assertEquals(.8f * weight, rig.pose.coordinates(1)[0], 1e-5f)
                assertEquals(weight > 0f, rig.hasContribution(1))
            }
        }
    }

    @Test
    fun effectivePositionSeparatedFromRawGoalAndReleaseHasNoDrift() {
        val rig = SkeletonInstance(Skeleton(listOf(SkeletonNode("rail", joint = rail))))
        val chain = rig.bind(SkeletonAnchor(0))
        for (weight in listOf(.5f, .5f, 1f, 0f)) {
            rig.beginStep()
            rig.basePose.coordinates(0)[0] = -.5f
            rig.basePose.compose(0)
            rig.submit(chain, IKTarget(Vector3f(.5f, 0f, 0f), positionWeight = weight))
            rig.solve()
            assertEquals(weight - .5f, rig.pose.coordinates(0)[0], 1e-5f)
            assertEquals(weight > 0f, rig.hasContribution(0))
            if (weight > 0f) {
                assertEquals(0f, rig.result(chain).positionError!!, 1e-6f)
                assertEquals(1f - weight, rig.result(chain).requestedPositionError!!, 1e-6f)
            }
        }
    }

    @Test
    fun frozenRelativeTransformFollowsMovingParentAndHasNoLocalContribution() {
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("shoulder"), SkeletonNode("tool", 0, ikWeight = 0f)
        )))
        val chain = rig.bind(SkeletonAnchor(1))
        rig.basePose.rotation(1).rotateZ(.3f)
        rig.submit(chain, IKTarget(rotation = Quaternionf().rotateZ(1.3f), rotationWeight = .5f))
        rig.solve()
        assertTrue(rig.result(chain).converged)
        assertFalse(rig.hasContribution(1))
        assertEquals(rig.basePose.rotation(1), rig.pose.rotation(1))
        assertTrue(rig.hasContribution(0))
        assertEquals(.5f, rig.pose.rotation(0).angle(), 1e-5f)
        rig.beginStep()
        rig.ikWeights[0] = 0f
        rig.submit(chain, IKTarget(rotation = Quaternionf().rotateX(.6f)))
        rig.solve()
        assertEquals(IKStatus.NO_DOF, rig.result(chain).status)
    }

    @Test
    fun illegalFrozenInputIsNeverSilentlyClamped() {
        val rig = SkeletonInstance(Skeleton(listOf(SkeletonNode("rail", joint = rail))))
        val chain = rig.bind(SkeletonAnchor(0))
        rig.ikWeights[0] = 0f
        rig.basePose.coordinates(0)[0] = 2f
        rig.basePose.compose(0)
        rig.submit(chain, IKTarget(Vector3f()))
        rig.solve()
        assertEquals(IKStatus.INVALID_INPUT, rig.result(chain).status)
        assertEquals(2f, rig.pose.coordinates(0)[0])
        assertFalse(rig.hasContribution(0))
    }
}
