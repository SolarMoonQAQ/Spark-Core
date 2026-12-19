package cn.solarmoon.spark_core.animation.skeleton.ik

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

class IKChainTest {
    private val rig = SkeletonInstance(Skeleton(listOf(
        SkeletonNode("mount"),
        SkeletonNode("arm", 0),
        SkeletonNode("tool", 1, JointDefinition.FIXED, Matrix4f().translation(1f, 0f, 0f)),
        SkeletonNode("other", 0),
        SkeletonNode("differentRoot")
    )))
    private val hand = SkeletonAnchor(2)
    private val right = SkeletonAnchor(3, Matrix4f().translation(1f, 0f, 0f))
    private val reach = IKTarget(Vector3f(0f, 1f, 0f))

    @Test
    fun inclusiveAncestorMustBelongToPathAndBindingToHost() {
        val chain = rig.bind(hand, root = 1)
        assertEquals(2, chain.size)
        assertEquals(1, chain.node(0))
        assertEquals(2, chain.node(1))
        assertThrows(IllegalArgumentException::class.java) { rig.bind(hand, root = 3) }
        assertThrows(IllegalArgumentException::class.java) { rig.bind(hand, root = 4) }
        val foreign = SkeletonInstance(rig.skeleton)
        assertThrows(IllegalArgumentException::class.java) { foreign.submit(chain, reach) }
        rig.submit(chain, reach)
        assertTrue(rig.unbind(chain))
        assertFalse(rig.unbind(chain))
        rig.solve()
        assertFalse(rig.hasContribution(1))
        val another = rig.bind(hand)
        rig.clearBindings()
        assertThrows(IllegalArgumentException::class.java) { rig.submit(another, reach) }
    }

    @Test
    fun independentArmsCanShareReadOnlyBaseButNotMoveAnothersRoot() {
        val left = rig.bind(hand, root = 1)
        val second = rig.bind(right, root = 3)
        val whole = rig.bind(right)
        for (first in listOf(true, false)) {
            rig.beginStep()
            if (first) rig.submit(whole, reach)
            rig.submit(left, reach)
            rig.submit(second, reach)
            if (!first) rig.submit(whole, reach)
            rig.solve()
            assertEquals(if (first) IKStatus.CONFLICT else IKStatus.CONVERGED, rig.result(left).status)
            assertEquals(if (first) IKStatus.CONFLICT else IKStatus.CONVERGED, rig.result(second).status)
            assertEquals(if (first) IKStatus.CONVERGED else IKStatus.CONFLICT, rig.result(whole).status)
        }
        rig.beginStep()
        rig.submit(whole, IKTarget(position = reach.position, positionWeight = 0f))
        rig.submit(left, reach)
        rig.solve()
        assertTrue(rig.result(left).converged)
        assertFalse(rig.hasContribution(0))
    }

    @Test
    fun repeatedSubmissionCopiesLastTargetAndMissingSubmissionClearsIt() {
        val chain = rig.bind(hand, 1)
        val requested = Vector3f(1f, 0f, 0f)
        rig.submit(chain, reach)
        rig.submit(chain, IKTarget(requested))
        requested.zero()
        rig.solve()
        assertTrue(rig.result(chain).converged)
        assertTrue(rig.hasContribution(1))
        assertFalse(rig.isChanged(1))
        rig.beginStep()
        rig.submit(chain, reach)
        rig.solve()
        assertTrue(rig.isChanged(1))
        rig.beginStep()
        rig.solve()
        assertEquals(IKStatus.INACTIVE, rig.result(chain).status)
        assertEquals(1f, rig.pose.anchor(hand).m30())
        assertFalse(rig.hasContribution(1))
    }

    @Test
    fun badInputOrUnsupportedScaleDoesNotPoisonOtherArms() {
        val left = rig.bind(hand, 1)
        val second = rig.bind(right, 3)
        for (target in listOf(IKTarget(Vector3f(Float.NaN, 1f, 1f)), IKTarget(rotation = Quaternionf(0f, 0f, 0f, 0f)))) {
            rig.beginStep()
            rig.submit(left, target)
            rig.solve()
            assertEquals(IKStatus.INVALID_INPUT, rig.result(left).status)
            assertFalse(rig.hasContribution(1))
        }
        rig.beginStep()
        rig.basePose.root.m03(.01f)
        rig.submit(left, reach)
        rig.solve()
        assertEquals(IKStatus.UNSUPPORTED_TRANSFORM, rig.result(left).status)
        assertFalse(rig.hasContribution(1))
        for (x in listOf(0f, -1f, 2f)) {
            rig.beginStep()
            rig.basePose.scale(1).x = x
            rig.submit(left, reach)
            rig.submit(second, reach)
            rig.solve()
            assertEquals(IKStatus.UNSUPPORTED_TRANSFORM, rig.result(left).status)
            assertTrue(rig.result(second).converged)
            assertFalse(rig.hasContribution(1))
        }
    }
}
