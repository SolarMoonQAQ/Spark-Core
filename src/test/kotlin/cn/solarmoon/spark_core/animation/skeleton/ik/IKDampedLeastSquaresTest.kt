package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.*
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class IKDampedLeastSquaresTest {
    private val x = Vector3f(1f, 0f, 0f)
    private val y = Vector3f(0f, 1f, 0f)
    private val z = Vector3f(0f, 0f, 1f)
    private fun rad(degrees: Double) = Math.toRadians(degrees).toFloat()
    private fun axis(v: Vector3f, lo: Double, hi: Double, initial: Double = 0.0) =
        JointAxis(v, lower = rad(lo), upper = rad(hi), reference = rad(initial))

    // 与两节受限肩肘台架相同的六轴，保留其余固定节点，计入整份 FK 的成本。
    private val arm = Skeleton(MutableList(24) { i ->
        SkeletonNode("root$i", if (i == 0) -1 else 0, JointDefinition.FIXED)
    }.apply {
        this[1] = SkeletonNode("shoulder", 0, JointDefinition.of(
            axis(x, -50.0, 165.0, 22.7444), axis(y, -65.0, 80.0, -28.0649), axis(z, -80.0, 20.0, -2.3454)
        ))
        this[2] = SkeletonNode("elbow", 1, JointDefinition.of(
            axis(x, -3.0, 145.0, 65.0), axis(y, -80.0, 85.0), axis(z, -12.0, 12.0)
        ), Matrix4f().translation(0f, -.25955694f, 0f))
    })
    private val hand = SkeletonAnchor(2, Matrix4f().translation(0f, -.29659656f, 0f))

    @Test
    fun retractionAfterNearExtensionKeepsTheSameReachableBend() {
        // 等长双杆，两个铰链的角度为 -θ/2 和 θ 时，末端在 (cos(θ/2), 0)。
        // 接近伸直后目标折返，沿用上步修正可以保持正侧，线性外推会越过直线。
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("base", joint = JointDefinition.of(JointAxis(z, reference = -.6f))),
            SkeletonNode("link", 0, JointDefinition.of(JointAxis(z, lower = -.22f, reference = 1.2f)),
                Matrix4f().translation(.5f, 0f, 0f))
        )))
        val end = SkeletonAnchor(1, Matrix4f().translation(.5f, 0f, 0f))
        val chain = rig.bind(end, strategy = IKStrategy.DLS).apply { iterationBudget = rig.settings.maxIterations }
        val bends = floatArrayOf(.70f, .40f, .11f, .18f, .35f)
        for ((index, bend) in bends.withIndex()) {
            rig.beginStep()
            val target = Vector3f(cos(bend / 2), 0f, 0f)
            rig.submitPosition(chain, target)
            rig.solve()
            val result = rig.result(chain)
            val actual = rig.pose.coordinates(1)[0]
            assertTrue(result.converged, "bend=$bend error=${result.positionError}")
            assertEquals(index > 0, result.warmStarted, "bend=$bend")
            assertTrue(actual > 0f, "bend=$bend actual=$actual")
            assertEquals(1.2f, rig.basePose.coordinates(1)[0])
        }
    }

    @Test
    fun aWarmHitRedistributesCorrectionAfterTheAnimationLeavesALimit() {
        // 三根同轴转轴只约束总角度。首轴离开上限后，最小平方修正应由三轴均分。
        val first = JointDefinition.of(JointAxis(z, upper = .2f))
        val free = JointDefinition.of(JointAxis(z))
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("a", joint = first), SkeletonNode("b", 0, free), SkeletonNode("c", 1, free)
        )))
        val tip = SkeletonAnchor(2, Matrix4f().translation(1f, 0f, 0f))
        val chain = rig.bind(tip)
        val target = PoseSample(Vector3f(x).rotateZ(.48f), Quaternionf().rotateZ(.48f))
        fun solve(a: Float, b: Float) {
            rig.beginStep()
            rig.basePose.coordinates(0)[0] = a
            rig.basePose.coordinates(1)[0] = b
            rig.basePose.compose(0)
            rig.basePose.compose(1)
            rig.submitSample(chain, target)
            rig.solve()
            assertTrue(rig.result(chain).converged)
            assertTrue(rig.pose.coordinates(0)[0] <= .2f)
            assertEquals(a, rig.basePose.coordinates(0)[0])
            assertEquals(b, rig.basePose.coordinates(1)[0])
        }
        solve(.18f, 0f)
        assertEquals(.2f, rig.pose.coordinates(0)[0], .001f)
        // 保持总角度。上一帧修正叠加到新动画仍命中，单靠末端误差不会撤回多余扭转。
        repeat(4) {
            solve(0f, .18f)
            assertTrue(rig.result(chain).warmStarted)
        }
        for (i in 0..2) {
            assertEquals(.1f, rig.pose.coordinates(i)[0] - rig.basePose.coordinates(i)[0], .001f)
        }
        solve(.1f, .38f)
        assertEquals(0, rig.result(chain).iterations)
        for (i in 0..2) assertFalse(rig.isChanged(i))
    }

    @Test
    fun ballCorrectionUsesTheShortArcInItsRotatedMount() {
        // 球关节局部 -X 与父铰链 Z 同向。给相同旋转的两个四元数符号应得到相同姿态。
        val mount = Matrix4f().rotateY(rad(90.0))
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("hinge", joint = JointDefinition.of(JointAxis(z, upper = .2f))),
            SkeletonNode("ball", 0, JointDefinition.BALL, mount)
        )))
        val anchor = SkeletonAnchor(1, Matrix4f().translation(0f, 1f, 0f))
        val task = rig.bind(anchor)
        val target = PoseSample(Vector3f(y).rotateZ(.38f), Quaternionf().rotateZ(.38f).rotateY(rad(90.0)))
        repeat(6) { k ->
            rig.beginStep()
            rig.basePose.coordinates(0)[0] = if (k == 0) .18f else 0f
            rig.basePose.compose(0)
            val input = rig.basePose.rotation(1)
            if (k > 0) input.rotationX(-.18f)
            if (k % 2 == 1) input.set(-input.x, -input.y, -input.z, -input.w)
            rig.submitSample(task, target)
            rig.solve()
            assertTrue(rig.result(task).converged)
        }
        assertEquals(.1f, rig.pose.coordinates(0)[0], .001f)
        assertTrue(angle(Quaternionf().rotationX(-.28f), rig.pose.rotation(1)) < .001f)
    }

    private fun trajectory(): Array<PoseSample> {
        val actual = SkeletonPose(arm)
        return Array(128) { k ->
            val t = 2 * PI * k / 128
            actual.coordinates(1)[0] = rad(30 + 24 * sin(t))
            actual.coordinates(1)[1] = rad(-24 + 16 * cos(t))
            actual.coordinates(1)[2] = rad(-5 + 15 * sin(2 * t))
            actual.coordinates(2)[0] = rad(70 + 23 * cos(t))
            actual.coordinates(2)[1] = rad(20 * sin(t))
            actual.coordinates(2)[2] = rad(6 * cos(t))
            actual.compose(1)
            actual.compose(2)
            val m = actual.fk().anchor(hand)
            PoseSample(m.getTranslation(Vector3f()), m.getNormalizedRotation(Quaternionf()))
        }
    }

    @Test
    fun tracksContinuousTargetsWithinEightIterationsWithoutJointFlips() {
        val targets = trajectory()
        for (warm in listOf(false, true)) {
            val rig = SkeletonInstance(arm, IKSettings(maxIterations = 8))
            val task = rig.bind(hand, 1).apply { warmStart = warm; iterationBudget = 8 }
            var reused = 0
            for (positionOnly in listOf(false, true)) {
                val last = SkeletonPose(arm)
                for ((k, target) in targets.withIndex()) {
                    rig.beginStep()
                    rig.submitSample(task, if (positionOnly) PoseSample(target.position) else target)
                    rig.solve()
                    val result = rig.result(task)
                    if (k == 0) assertFalse(result.warmStarted)
                    if (result.warmStarted) reused++
                    assertTrue(result.converged, "warm=$warm positionOnly=$positionOnly sample=$k")
                    assertTrue(result.iterations in 0..8)
                    val m = rig.pose.anchor(hand)
                    assertTrue(m.getTranslation(Vector3f()).distance(target.position!!) <= rig.settings.positionTolerance)
                    if (!positionOnly) {
                        val error = angle(m.getNormalizedRotation(Quaternionf()), target.rotation!!)
                        assertTrue(error <= rig.settings.rotationTolerance)
                    }
                    for (i in 1..2) for ((j, a) in arm.nodes[i].joint.axes.withIndex()) {
                        val value = rig.pose.coordinates(i)[j]
                        assertTrue(value in a.lower..a.upper)
                        assertEquals(a.reference, rig.basePose.coordinates(i)[j])
                        if (k != 0) assertTrue(abs(value - last.coordinates(i)[j]) < rad(20.0))
                    }
                    last.copyFrom(rig.pose)
                }
            }
            if (warm) assertTrue(reused > 200) else assertEquals(0, reused)
        }
    }

    @Test
    fun oneRoundPublishesEachPartialPoseAndContinuesToTheGoal() {
        val rig = SkeletonInstance(arm)
        val task = rig.bind(hand, 1)
        assertEquals(IKStrategy.DLS, task.strategy)
        assertTrue(task.warmStart)
        assertNull(task.iterationBudget)
        assertThrows(IllegalArgumentException::class.java) { task.iterationBudget = 0 }
        task.iterationBudget = 1
        val goal = trajectory()[80]
        var previous = Float.POSITIVE_INFINITY
        repeat(3) { k ->
            rig.beginStep()
            rig.submitSample(task, goal)
            rig.solve()
            val result = rig.result(task)
            assertEquals(1, result.iterationLimit)
            assertEquals(1, result.iterations)
            assertEquals(k > 0, result.warmStarted)
            assertEquals(if (k < 2) IKStatus.ITERATION_LIMIT else IKStatus.CONVERGED, result.status)
            val actual = rig.pose.anchor(hand)
            val error = actual.getTranslation(Vector3f()).distance(goal.position!!)
            assertEquals(error, result.positionError!!, 1e-6f)
            assertTrue(error < previous)
            assertTrue(rig.hasContribution(1))
            assertTrue(rig.isChanged(1))
            previous = error
        }
    }

    @Test
    fun unfinishedCorrectionsTrackMovingInputAndExpireOnDiscontinuity() {
        val targets = trajectory()
        val rig = SkeletonInstance(arm)
        val task = rig.bind(hand, 1).apply { iterationBudget = 1 }
        fun run(k: Int): IKSolveResult {
            rig.beginStep()
            val angle = arm.nodes[1].joint.axes[0].reference + k * .001f
            rig.basePose.coordinates(1)[0] = angle
            rig.basePose.compose(1)
            rig.submitSample(task, targets[k])
            rig.solve()
            assertEquals(angle, rig.basePose.coordinates(1)[0])
            return rig.result(task)
        }

        assertEquals(IKStatus.ITERATION_LIMIT, run(0).status)
        assertTrue(run(1).warmStarted)
        assertTrue(run(2).converged)
        assertFalse(run(64).warmStarted)
        assertEquals(IKStatus.ITERATION_LIMIT, rig.result(task).status)
        task.clearHistory()
        assertFalse(run(64).warmStarted)
        rig.beginStep()
        rig.solve()
        assertFalse(rig.hasContribution(1))
        assertFalse(run(64).warmStarted)
        task.warmStart = false
        assertFalse(run(64).warmStarted)
        task.warmStart = true
        assertFalse(run(64).warmStarted)
        assertTrue(run(64).warmStarted)
        rig.beginStep()
        rig.submitPosition(task, targets[64].position!!)
        rig.solve()
        assertFalse(rig.result(task).warmStarted)
    }

    @Test
    fun automaticBudgetCanBeOverriddenWithinTheSkeletonLimit() {
        val rig = SkeletonInstance(arm, IKSettings(maxIterations = 9))
        val task = rig.bind(hand, 1)
        val far = PoseSample(Vector3f(.5f, -.8f, -.1f), Quaternionf().rotationX(1.2f))
        fun run(): IKSolveResult {
            rig.beginStep()
            rig.submitSample(task, far)
            rig.solve()
            val r = rig.result(task)
            assertFalse(r.converged)
            assertTrue(r.iterations in 0..r.iterationLimit)
            assertTrue(rig.pose.global(2).isFinite)
            return r
        }
        assertEquals(6, run().iterationLimit)
        repeat(8) {
            val r = run()
            assertTrue(r.warmStarted)
            assertEquals(2, r.iterationLimit)
        }
        task.iterationBudget = 12
        assertEquals(9, run().iterationLimit)
        task.iterationBudget = null
        task.clearHistory()
        assertEquals(6, run().iterationLimit)
    }

    @Test
    fun frozenNodesReadOnlyAxesAndRotatedMountsRespectTheCurrentPose() {
        val joint = JointDefinition.of(
            JointAxis(x, writable = false, reference = -.45f),
            JointAxis(y, lower = -.3f, upper = .6f),
            JointAxis(z, lower = -.8f, upper = .3f)
        )
        val skeleton = Skeleton(listOf(
            SkeletonNode("mount", ikWeight = 0f),
            SkeletonNode("tool", 0, joint, Matrix4f().translation(.3f, 0f, 0f).rotateY(.36f), Matrix4f().rotateX(.3f))
        ))
        val point = SkeletonAnchor(1, Matrix4f().translation(.3f, -.2f, .1f).rotateZ(-.6f))
        val rig = SkeletonInstance(skeleton)
        val task = rig.bind(point, strategy = IKStrategy.DLS)
        rig.basePose.root.rotateY(.5f).scale(1.6f)
        rig.basePose.rotation(0).rotateX(.5f)
        val expected = SkeletonPose(skeleton).copyFrom(rig.basePose)
        expected.coordinates(1)[1] = .6f
        expected.coordinates(1)[2] = -.55f
        expected.compose(1)
        val m = expected.fk().anchor(point)
        val r = m.getUnnormalizedRotation(Quaternionf()).normalize()
        rig.submitPose(task, m.getTranslation(Vector3f()), r.set(-r.x, -r.y, -r.z, -r.w))
        rig.solve()
        assertTrue(rig.result(task).converged)
        assertFalse(rig.hasContribution(0))
        assertEquals(48, rig.contributedAxes(1))
        assertEquals(rig.basePose.rotation(0), rig.pose.rotation(0))
        assertEquals(-.45f, rig.pose.coordinates(1)[0])
        assertTrue(rig.pose.coordinates(1)[1] in 0.59f..0.6f)
    }

    @Test
    fun singularStraightChainAndImpossibleGoalsStayWithinTheSharedBudget() {
        val skeleton = Skeleton(listOf(
            SkeletonNode("a"), SkeletonNode("b", 0, JointDefinition.BALL, Matrix4f().translation(1f, 0f, 0f))
        ))
        val point = SkeletonAnchor(1, Matrix4f().translation(1f, 0f, 0f))
        for (limit in listOf(1, 2, 8, 9, 24)) {
            val rig = SkeletonInstance(skeleton, IKSettings(maxIterations = limit))
            val task = rig.bind(point, strategy = IKStrategy.DLS)
            for (d in listOf(1f, 3f, -3f)) {
                rig.beginStep()
                val target = Vector3f(d, 0f, 0f)
                rig.submitPosition(task, target)
                rig.solve()
                val result = rig.result(task)
                assertEquals(d == 1f, result.converged)
                assertTrue(result.iterations in 0..limit)
                val error = rig.pose.anchor(point).getTranslation(Vector3f()).distance(target)
                assertTrue(error.isFinite())
                assertEquals(error, result.positionError!!, 1e-6f)
            }
        }
    }

    @Test
    fun longBallChainTracksAnOffsetGripThroughFullTurn() {
        val link = Matrix4f().translation(1f, 0f, 0f)
        val rig = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("a"), SkeletonNode("b", 0, JointDefinition.BALL, link),
            SkeletonNode("wrist", 1, JointDefinition.BALL, link)
        )))
        val grip = SkeletonAnchor(2, Matrix4f().translation(.2f, 0f, 0f))
        val task = rig.bind(grip)
        assertEquals(IKStrategy.DLS, task.strategy)
        val pos = Vector3f(1f, 1f, 0f)
        for (degree in 0 until 360 step 3) {
            rig.beginStep()
            val rotation = Quaternionf().rotateZ(rad(degree.toDouble()))
            rig.submitPose(task, pos, rotation)
            rig.solve()
            val m = rig.pose.anchor(grip)
            assertTrue(rig.result(task).converged, "degree=$degree")
            assertTrue(m.getTranslation(Vector3f()).distance(pos) <= rig.settings.positionTolerance)
            assertTrue(angle(m.getNormalizedRotation(Quaternionf()), rotation) <= rig.settings.rotationTolerance)
        }
    }

    @Test
    fun hintWeightSliderAndRotationOnlyRespectGeometry() {
        fun compare(skeleton: Skeleton, point: SkeletonAnchor, target: PoseSample, weight: Float = 1f) {
            val rig = SkeletonInstance(skeleton)
            val task = rig.bind(point)
            rig.ikWeights[0] = weight
            rig.submitSample(task, target)
            rig.solve()
            val actual = rig.pose.anchor(point)
            assertTrue(rig.result(task).converged, "status=${rig.result(task).status} error=${rig.result(task).positionError}")
            target.position?.let { assertTrue(actual.getTranslation(Vector3f()).distance(it) <= rig.settings.positionTolerance) }
            target.rotation?.let { assertTrue(angle(actual.getNormalizedRotation(Quaternionf()), it) <= rig.settings.rotationTolerance) }
        }
        val p = Vector3f(.5f, .8f, 0f)
        val link = Matrix4f().translation(1f, 0f, 0f)
        val point = SkeletonAnchor(1, link)
        val balls = Skeleton(listOf(SkeletonNode("a"), SkeletonNode("b", 0, JointDefinition.BALL, link)))
        compare(balls, point, PoseSample(p))
        compare(balls, point, PoseSample(p), .4f)
        compare(balls, point, PoseSample(rotation = Quaternionf().rotateZ(.6f)))
        val slide = JointDefinition.of(JointAxis(x, rotation = false, lower = -.4f, upper = .4f))
        compare(Skeleton(listOf(SkeletonNode("rail", joint = slide), SkeletonNode("b", 0))), point, PoseSample(p))
    }

    /** 单线程微基准。每个样本包含 beginStep、提交和整份骨架求解。耗时只报告，不用作测试断言。 */
    @Tag("performance")
    @Test
    fun measureTracking() {
        val targets = trajectory()
        for (warm in listOf(false, true)) for (strategy in listOf(IKStrategy.TWO_BONE, null)) {
            val rig = SkeletonInstance(arm)
            val task = rig.bind(hand, 1, strategy = strategy).apply { warmStart = warm }
            fun run(k: Int) {
                rig.beginStep()
                rig.submitSample(task, targets[k % targets.size])
                rig.solve()
            }
            val warmup = System.nanoTime()
            do {
                repeat(targets.size) { run(it) }
            } while (System.nanoTime() - warmup < 350_000_000L)
            var hits = 0
            var iterations = 0
            val samples = LongArray(24 * targets.size) { k ->
                val start = System.nanoTime()
                run(k)
                val elapsed = System.nanoTime() - start
                val result = rig.result(task)
                if (result.converged) hits++
                iterations += result.iterations
                elapsed
            }
            samples.sort()
            println("IK ${task.strategy} warm=$warm hits=$hits/${samples.size} " +
                "rounds=${iterations.toDouble() / samples.size} " +
                "p50=${samples[samples.size / 2]}ns p95=${samples[samples.size * 95 / 100]}ns")
        }
    }
}
