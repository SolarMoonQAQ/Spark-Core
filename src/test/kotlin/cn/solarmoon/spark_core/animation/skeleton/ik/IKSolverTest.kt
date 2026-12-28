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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private fun rad(deg: Double) = Math.toRadians(deg).toFloat()
private fun hinge(lo: Double, hi: Double, initial: Double) = JointDefinition.of(
    JointAxis(Vector3f(0f, 0f, 1f), lower = rad(lo), upper = rad(hi), reference = rad(initial))
)

private const val ARM = 0.2595569375f
private const val FOREARM = 0.2965965625f

class IKSolverTest {
    private val planar = Skeleton(
        listOf(
            SkeletonNode("shoulder", joint = hinge(-50.0, 165.0, 22.7444)),
            SkeletonNode("elbow", 0, hinge(-3.0, 145.0, 65.0), Matrix4f().translation(0f, -ARM, 0f))
        )
    )
    private val hand = SkeletonAnchor(1, Matrix4f().translation(0f, -FOREARM, 0f))

    @Test
    fun bothPlanarBranchesAreEvaluatedAndFinalFkMatches() {
        val rig = SkeletonInstance(planar)
        val chain = rig.bind(hand)
        assertEquals(IKStrategy.TWO_BONE, chain.strategy)
        for ((x, y) in listOf(0.31f to -0.20f, -0.18f to 0.21f, 0.10f to -0.40f)) {
            rig.beginStep()
            val target = Vector3f(x, y, 0f)
            rig.submitPosition(chain, target)
            rig.solve()
            val shoulder = rig.pose.coordinates(0)[0]
            val elbow = rig.pose.coordinates(1)[0]
            assertTrue(shoulder in rad(-50.0)..rad(165.0))
            assertTrue(elbow in rad(-3.0)..rad(145.0))
            val actual = Vector3f(
                ARM * sin(shoulder) + FOREARM * sin(shoulder + elbow),
                -ARM * cos(shoulder) - FOREARM * cos(shoulder + elbow), 0f
            )
            assertTrue(rig.result(chain).converged, "target=$target, pose=$actual")
            assertTrue(actual.distance(target) < 1e-3f)
            assertEquals(actual.distance(target), rig.result(chain).positionError!!, 1e-6f)
        }
    }

    @Test
    fun ccdNeverReportsACandidateThatWouldNeedToExceedLimits() {
        val rig = SkeletonInstance(planar)
        val chain = rig.bind(hand, strategy = IKStrategy.CCD)
        val target = Vector3f(0.10f, -0.40f, 0f)
        rig.submitPosition(chain, target)
        rig.solve()
        val result = rig.result(chain)
        val error = rig.pose.anchor(hand).getTranslation(Vector3f()).distance(target)
        assertEquals(error, result.positionError!!, 1e-6f)
        assertEquals(error <= rig.settings.positionTolerance, result.converged)
        assertTrue(rig.pose.coordinates(1)[0] >= rad(-3.0))
        assertTrue(result.iterations <= rig.settings.maxIterations)
    }

    @Test
    fun singleAxisSelectsCorrectPeriodicBranchAndHonorsBound() {
        val rig = SkeletonInstance(Skeleton(listOf(SkeletonNode("joint", joint = hinge(160.0, 200.0, 175.0)))))
        val anchor = SkeletonAnchor(0, Matrix4f().translation(1f, 0f, 0f))
        val chain = rig.bind(anchor)
        assertEquals(IKStrategy.SINGLE, chain.strategy)
        for (angle in listOf(-179.0, -150.0)) {
            rig.beginStep()
            rig.submitPosition(chain, Vector3f(1f, 0f, 0f).rotateZ(rad(angle)))
            rig.solve()
            val expected = if (angle == -179.0) 181.0 else 200.0
            assertEquals(rad(expected), rig.pose.coordinates(0).single(), 1e-5f)
            assertEquals(32, rig.contributedAxes(0))
        }
    }

    @Test
    fun freeAxisCrossesPiWithoutEquivalentFullTurnJumps() {
        val joint = JointDefinition.of(JointAxis(Vector3f(0f, 0f, 1f)))
        val rig = SkeletonInstance(Skeleton(listOf(SkeletonNode("hinge", joint = joint))))
        val chain = rig.bind(SkeletonAnchor(0, Matrix4f().translation(1f, 0f, 0f)))
        for (i in 1..360) {
            rig.beginStep()
            rig.basePose.coordinates(0)[0] = rad(i - 1.0)
            rig.basePose.compose(0)
            val next = rad(i.toDouble())
            rig.submitPosition(chain, Vector3f(1f, 0f, 0f).rotateZ(next))
            rig.solve()
            assertEquals(next, rig.pose.coordinates(0)[0], 1e-5f)
        }
    }

    @Test
    fun twoBoneRecognizesHingeBetweenReadOnlyModelAxes() {
        val hinge = JointDefinition.of(
            JointAxis(Vector3f(0f, 0f, 1f), writable = false),
            JointAxis(Vector3f(0f, 1f, 0f), lower = 0f, upper = rad(165.0)),
            JointAxis(Vector3f(1f, 0f, 0f), writable = false)
        )
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("shoulder"),
            SkeletonNode("elbow", 0, hinge, Matrix4f().translation(1f, 0f, 0f))
        )))
        val chain = rig.bind(SkeletonAnchor(1, Matrix4f().translation(1f, 0f, 0f)))
        rig.submitPosition(chain, Vector3f(1f, 0f, 0f))
        rig.solve()
        assertTrue(rig.result(chain).converged)
        assertTrue(rig.pose.global(1).m32() > .85f)
        assertEquals(16, rig.contributedAxes(1))
    }

    @Test
    fun freeBallAndHingeUseTheAllowedSideThroughStraightAndFoldedTargets() {
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("root"),
            SkeletonNode("hinge", 0, hinge(0.0, 180.0, 0.0), Matrix4f().translation(1f, 0f, 0f))
        )))
        val end = SkeletonAnchor(1, Matrix4f().translation(1f, 0f, 0f))
        val chain = rig.bind(end)
        for (d in listOf(1f, 2f, 1f, 0f, 3f)) {
            rig.beginStep()
            rig.submitPosition(chain, Vector3f(d, 0f, 0f))
            rig.solve()
            val tip = rig.pose.anchor(end).getTranslation(Vector3f())
            assertTrue(tip.isFinite)
            assertEquals(d <= 2f, rig.result(chain).converged, "distance=$d, tip=$tip")
            if (d == 1f) assertTrue(rig.pose.global(1).m31() < -0.85f)
            if (d == 3f) assertEquals(1f, rig.result(chain).positionError!!, 1e-4f)
        }
    }

    @Test
    fun nonCoplanarJointAndOffsetOrientationAreSolvedInInstallationSpace() {
        val axes = JointDefinition.of(
            JointAxis(Vector3f(1f, 0f, 0f), lower = rad(-3.0), upper = rad(145.0)),
            JointAxis(Vector3f(0f, 1f, 0f), lower = rad(-80.0), upper = rad(85.0)),
            JointAxis(Vector3f(0f, 0f, 1f), lower = rad(-12.0), upper = rad(12.0))
        )
        val skeleton = Skeleton(listOf(
            SkeletonNode("elbow", joint = axes, parentFrame = Matrix4f().rotateZ(.4f),
                childFrame = Matrix4f().rotateY(-.25f))
        ))
        val grip = SkeletonAnchor(0, Matrix4f().translation(0f, -.25f, .08f).rotateX(.6f))
        val reference = SkeletonPose(skeleton)
        floatArrayOf(.65f, -.4f, .12f).copyInto(reference.coordinates(0))
        reference.compose(0)
        val desired = reference.fk().anchor(grip)
        val rig = SkeletonInstance(skeleton, IKSettings(maxIterations = 64))
        val chain = rig.bind(grip)
        val position = desired.getTranslation(Vector3f())
        val rotation = desired.getNormalizedRotation(Quaternionf())
        rig.submitPose(chain, position, rotation)
        rig.solve()
        val actual = rig.pose.anchor(grip)
        assertTrue(actual.getTranslation(Vector3f()).distance(position) <= 1e-3f)
        val q = actual.getNormalizedRotation(Quaternionf())
        assertTrue(abs(q.dot(rotation)) > .99999f)
        assertTrue(rig.result(chain).converged)
        for (j in axes.axes.indices) assertTrue(rig.pose.coordinates(0)[j] in axes.axes[j].lower..axes.axes[j].upper)
    }

    @Test
    fun offsetGripMaintainsItsPositionDuringAFullOrientationSweep() {
        val link = Matrix4f().translation(1f, 0f, 0f)
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("shoulder"),
            SkeletonNode("elbow", 0, JointDefinition.BALL, link),
            SkeletonNode("wrist", 1, JointDefinition.BALL, link)
        )))
        val grip = SkeletonAnchor(2, Matrix4f().translation(.2f, 0f, 0f))
        val chain = rig.bind(grip)
        val position = Vector3f(1f, 1f, 0f)
        for (degrees in 1 until 360 step 3) {
            val orientation = Quaternionf().rotateZ(rad(degrees.toDouble()))
            rig.beginStep()
            rig.submitPose(chain, position, orientation)
            rig.solve()
            val actual = rig.pose.anchor(grip)
            assertTrue(rig.result(chain).converged, "angle=$degrees")
            assertTrue(actual.getTranslation(Vector3f()).distance(position) <= rig.settings.positionTolerance)
            val dot = abs(actual.getNormalizedRotation(Quaternionf()).dot(orientation))
            assertTrue(dot >= cos(rig.settings.rotationTolerance * .5f))
        }
    }

    @Test
    fun mixedRailAndHingeRespectUniformScaleAndLimitedBudget() {
        val joint = JointDefinition.of(JointAxis(Vector3f(1f, 0f, 0f), false, -.7f, .7f))
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("rail", joint = joint),
            SkeletonNode("turn", 0, hinge(-90.0, 90.0, 0.0))
        )), IKSettings(maxIterations = 1))
        rig.basePose.root.scale(2f)
        val end = SkeletonAnchor(1, Matrix4f().translation(0f, 1f, 0f))
        val chain = rig.bind(end)
        rig.submitPose(chain, Vector3f(0.6f, 2f, 0f), Quaternionf())
        rig.solve()
        assertEquals(IKStrategy.CCD, chain.strategy)
        // 联立求解在第一步即找到纯滑轨解，原顺序 CCD 会留下转角误差。
        assertEquals(IKStatus.CONVERGED, rig.result(chain).status)
        assertEquals(0f, rig.pose.coordinates(1)[0], 1e-5f)
        assertEquals(1, rig.result(chain).iterations)
        assertEquals(.6f, rig.pose.anchor(end).m30(), 1e-5f)
        assertTrue(rig.pose.coordinates(0)[0] in -.7f..0.7f)
    }
}
