package cn.solarmoon.spark_core.animation.skeleton

import org.joml.Matrix4f
import org.joml.Vector3d
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.cos
import kotlin.math.sin

class SkeletonFkTest {
    @Test
    fun planarArmReferenceSolutionsRespectLimitsAndReproduceTargets() {
        val a = (31.71208 - 25.77935) * 0.7 / 16
        val b = (25.77935 - 19) * 0.7 / 16
        fun hinge(lo: Double, hi: Double) = JointDefinition.of(
            JointAxis(Vector3f(0f, 0f, 1f), true, Math.toRadians(lo).toFloat(), Math.toRadians(hi).toFloat())
        )
        val arm = Skeleton(listOf(
            SkeletonNode("shoulder", -1, hinge(-50.0, 165.0)),
            SkeletonNode("elbow", 0, hinge(-3.0, 145.0), Matrix4f().translation(0f, -a.toFloat(), 0f))
        ), mapOf("grip" to SkeletonAnchor(1, Matrix4f().translation(0f, -b.toFloat(), 0f))))
        val pose = SkeletonPose(arm)
        fun check(x: Double, y: Double, shoulder: Double, elbow: Double) {
            val p = Math.toRadians(shoulder)
            val q = Math.toRadians(elbow)
            assertEquals(x, a * sin(p) + b * sin(p + q), 1e-6)
            assertEquals(y, -a * cos(p) - b * cos(p + q), 1e-6)
            for ((i, value) in listOf(p, q).withIndex()) {
                val axis = arm.nodes[i].joint.axes.single()
                assertTrue(value.toFloat() in axis.lower..axis.upper)
                pose.coordinates(i)[0] = value.toFloat()
                pose.compose(i)
            }
            val hand = pose.fk().anchor(arm.anchor("grip"))
            assertEquals(x, hand.m30().toDouble(), 1e-6)
            assertEquals(y, hand.m31().toDouble(), 1e-6)
        }
        check(0.31, -0.20, 4.26390, 97.17828)
        check(-0.18, 0.21, 153.51427, 120.80062)
        check(0.10, -0.40, -31.69585, 84.53605)
    }

    @Test
    fun unorderedForestKeepsInputIndicesAndReadsOnlyTheAffectedParent() {
        val frame = Matrix4f().translation(0f, 5f, 0f)
        val input = mutableListOf(
            SkeletonNode("child", 2, parentFrame = frame),
            SkeletonNode("separate"),
            SkeletonNode("base"),
            SkeletonNode("atPivot", 2)
        )
        val anchors = linkedMapOf("atPivot" to SkeletonAnchor(0, frame))
        val skeleton = Skeleton(input, anchors)
        input.clear()
        anchors.clear()
        frame.identity()
        val pose = SkeletonPose(skeleton)
        pose.root.translation(2f, 0f, 0f)
        pose.position(2).set(3f, 0f, 0f)
        pose.fk()
        assertEquals(2, skeleton.index("base"))
        assertEquals(Vector3f(5f, 5f, 0f), pose.global(0).getTranslation(Vector3f()))
        assertEquals(Vector3f(2f, 0f, 0f), pose.global(1).getTranslation(Vector3f()))
        assertEquals(Vector3f(5f, 0f, 0f), pose.anchor(skeleton.pivot("atPivot")).getTranslation(Vector3f()))
        assertEquals(Vector3f(5f, 10f, 0f), pose.anchor(skeleton.anchor("atPivot")).getTranslation(Vector3f()))
        pose.position(0).y = 1f
        pose.fk(0)
        assertEquals(6f, pose.global(0).m31())
        assertEquals(0f, pose.reset().global(0).m30())
        assertEquals(0, SkeletonPose(Skeleton(emptyList())).fk().skeleton.size)
    }

    @Test
    fun forwardThenReverseWithDifferentFramesAndFullInverseRestoresRoot() {
        val a = Matrix4f().translation(0.6f, 0.1f, -0.4f).rotateY(0.7f)
        val b = Matrix4f().translation(0.3f, -1.2f, 0f).rotateZ(-0.4f)
        val q = Matrix4f().translation(-1.1f, 0.2f, -0.6f).rotateX(0.9f).rotateY(0.4f)
        val pose = SkeletonPose(Skeleton(listOf(
            SkeletonNode("forward", -1, parentFrame = a, childFrame = b),
            SkeletonNode("reverse", 0, parentFrame = b, childFrame = a)
        )))
        val offset = Vector3d(28_000_000.2, 40.3, 11_000_000.4)
            .sub(28_000_000.0, 40.0, 11_000_000.0)
        pose.root.translation(offset.get(Vector3f())).rotateY(0.2f)
        assertEquals(0.2f, pose.root.m30(), 1e-6f)
        for (i in 0..1) {
            val m = if (i == 0) q else Matrix4f(q).invertAffine()
            m.getTranslation(pose.position(i))
            m.getNormalizedRotation(pose.rotation(i))
        }
        pose.fk()
        assertTrue(pose.global(0).equals(Matrix4f(pose.root).mul(a).mul(q).mul(Matrix4f(b).invertAffine()), 1e-5f))
        assertTrue(pose.global(1).equals(pose.root, 1e-5f))
    }

    @Test
    fun orderedAxesPreserveReferenceValuesAndPoseCopiesHaveIndependentStorage() {
        val z = Vector3f(0f, 0f, 2f)
        val joint = JointDefinition.of(
            JointAxis(z, reference = 0.2f),
            JointAxis(Vector3f(1f, 0f, 0f), false, 0.5f, 0.5f),
            JointAxis(Vector3f(0f, 1f, 0f), reference = -0.4f)
        )
        z.zero()
        val skeleton = Skeleton(listOf(SkeletonNode("joint", joint = joint)))
        val first = SkeletonPose(skeleton)
        val second = SkeletonPose(skeleton).copyFrom(first)
        first.coordinates(0)[0] = 0.4f
        first.compose(0)
        first.fk()
        val initial = Matrix4f().translation(0.5f, 0f, 0f).rotateZ(0.2f).rotateY(-0.4f)
        assertFalse(joint.axes[1].writable)
        assertEquals(0.2f, second.coordinates(0)[0])
        assertTrue(second.global(0).equals(initial, 1e-6f))
        assertFalse(first.global(0).equals(second.global(0), 1e-6f))
        assertTrue(first.reset().global(0).equals(initial, 1e-6f))
    }

    @Test
    fun invalidDefinitionsFailBeforeTraversal() {
        fun rejects(block: () -> Unit) { assertThrows(IllegalArgumentException::class.java) { block() } }
        rejects { Skeleton(listOf(SkeletonNode("x", 3))) }
        rejects { Skeleton(listOf(SkeletonNode("x", 1), SkeletonNode("y", 0))) }
        rejects { Skeleton(listOf(SkeletonNode("x"), SkeletonNode("x"))) }
        rejects { Skeleton(emptyList(), mapOf("end" to SkeletonAnchor(0))) }
        rejects { SkeletonNode("x", childFrame = Matrix4f().scale(0f)) }
        rejects { SkeletonNode("x", parentFrame = Matrix4f().translation(Float.NaN, 0f, 0f)) }
        rejects { SkeletonAnchor(0, Matrix4f().scale(-1f)) }
        rejects { JointAxis(Vector3f()) }
        rejects { JointAxis(Vector3f(1f), lower = 1f, upper = -1f) }
    }
}
