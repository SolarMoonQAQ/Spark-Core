package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.*
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Axis.*
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Plane.XZ
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class IKConstraintsTest {
    private val x = Vector3f(1f,0f,0f)
    private val y = Vector3f(0f,1f,0f)
    private val z = Vector3f(0f,0f,1f)
    private val zero = Vector3f()
    private val identity = Quaternionf()
    private val slides = JointDefinition.of(*listOf(x,y,z).map { JointAxis(it,false) }.toTypedArray())
    private val rig = SkeletonInstance(Skeleton(listOf(SkeletonNode("rail", joint = slides), SkeletonNode("tip",0))))
    private val chain = rig.bind(SkeletonAnchor(1))
    private fun run(rules: IKConstraints): IKSolveResult {
        rig.submit(chain,rules,zero,identity)
        rig.solve()
        return rig.result(chain)
    }

    @Test fun aCurvedPathMayLeaveTheFirstToleranceDuringSearchButNeverOnPublication() {
        // 两个长度为 1 的铰接连杆。起点 (1,0) 到 (1,0.5) 的切向一步会暂时破坏 X。
        val angle = (Math.PI / 3).toFloat()
        fun hinge(q: Float) = JointDefinition.of(JointAxis(z, reference = q))
        val arm = SkeletonInstance(Skeleton(listOf(
            SkeletonNode("shoulder", joint = hinge(-angle)),
            SkeletonNode("elbow", 0, hinge(2 * angle), Matrix4f().translation(1f, 0f, 0f))
        )))
        val link = arm.bind(SkeletonAnchor(1, Matrix4f().translation(1f, 0f, 0f)))
        val rules = IKConstraints.builder().lock(X).then().lock(Y).build()
        fun reach(rounds: Int, y: Float): IKSolveResult {
            arm.beginStep()
            link.iterationBudget = rounds
            arm.submit(link, rules, Vector3f(1f, y, 0f), identity)
            arm.solve()
            return arm.result(link)
        }

        val one = reach(1, .5f)
        assertEquals(1, one.iterations)
        assertEquals(1, one.satisfiedPrefix())
        assertTrue(reach(arm.settings.maxIterations, .5f).converged)
        // 不可达时，低优先级的巨大改善也不能换掉 X 已经达标的候选。
        val impossible = reach(arm.settings.maxIterations, 3f)
        assertEquals(1, impossible.satisfiedPrefix())
        assertTrue(impossible.linearViolation(0) <= arm.settings.positionTolerance)
    }

    @Test fun aWarmSearchCanStartOutsideAnAlreadySatisfiedFirstGroup() {
        chain.warmStart = true
        val task = IKConstraints.builder().lock(X).then().lock(Y).build()
        fun move(x: Float, y: Float): IKSolveResult {
            rig.beginStep()
            rig.submit(chain, task, Vector3f(x, y, 0f), identity)
            rig.solve()
            return rig.result(chain)
        }
        assertTrue(move(.012f, 1.2f).converged)
        // 原动画的 X 已在零点。沿用上次修正会使 X 暂时超差，但让 Y 更接近目标。
        val result = move(0f, 1.21f)
        assertTrue(result.warmStarted)
        assertTrue(result.converged)
        assertTrue(result.groupSatisfied(0))
        assertEquals(1.21f, rig.pose.position(0).y, rig.settings.positionTolerance)
    }

    @Test fun freeTwistStaysWithTheInputEvenWhenTheReferenceFrameIsRotated() {
        val grip = IKConstraints.builder().position().then().align(Y, Y).build()
        val original = Quaternionf().rotateY(-.8f)
        rig.beginStep()
        rig.basePose.rotation(1).set(original)
        rig.submit(chain, grip, x, Quaternionf().rotateY(1.4f))
        rig.solve()
        assertTrue(rig.result(chain).converged)
        assertTrue(angle(original, rig.pose.rotation(1)) < 1e-5f)
    }

    @Test fun higherGroupCanDisplaceSatisfiedLowerGroupAndLowerCanUseSlack() {
        rig.beginStep()
        val first = run(IKConstraints.builder().distance(X,1f,1f).then().lock(X).lock(Y).build())
        assertEquals(1,first.satisfiedPrefix())
        assertEquals(1f,first.linearViolation(1),.002f)
        assertFalse(first.converged)
        rig.beginStep()
        val second = run(IKConstraints.builder().distance(XZ,0f,.03f).then().distance(X,.02f,.02f).build())
        assertTrue(second.converged)
        assertEquals(.02f,rig.pose.position(0).x,.001f)
        rig.beginStep()
        assertEquals(1,run(IKConstraints.builder().distance(XZ,0f,.03f).then().distance(X,.1f,.1f).build()).satisfiedPrefix())
        assertEquals(.03f,rig.pose.position(0).x,.001f)
    }

    @Test fun dependentRowsOverSixStillContributeAndOrderDoesNotDecide() {
        for (reverse in listOf(true,false)) {
            rig.beginStep()
            val b = IKConstraints.builder()
            for (i in 0..8) {
                val value = (if (reverse) 8-i else i)*.1f
                b.distance(X,value,value)
            }
            val r = run(b.lock(X).then().distance(Y,.5f,.5f).build())
            assertFalse(r.groupSatisfied(0))
            assertTrue(r.groupSatisfied(1))
            assertEquals(.4f,rig.pose.position(0).x,.001f)
        }
    }

    @Test fun rotatedFrameCylinderDoesNotConsumeVerticalClearance() {
        rig.beginStep()
        val rules = IKConstraints.builder().distance(XZ,0f,.05f).build()
        val ref = Quaternionf().rotateZ(1.57f)
        val p = ref.transform(Vector3f(.048f,.04f,0f))
        rig.submit(chain,rules,p,ref)
        p.zero()
        ref.identity()
        rig.solve()
        assertTrue(rig.result(chain).converged)
        assertFalse(rig.isChanged(0))
        rig.beginStep()
        assertFalse(rig.result(chain).hasMeasurement())
    }

    @Test fun wheelKeepsFreeSpinAndSteering() {
        val wheel = IKConstraints.builder().position().then().angle(X,Y,Math.PI.toFloat()/2).build()
        for (i in 0..16) {
            rig.beginStep()
            rig.basePose.rotation(1).rotationY(i*.4f).rotateX(i*2f)
            assertTrue(run(wheel).converged)
            assertFalse(rig.isChanged(1))
            rig.beginStep()
            rig.basePose.rotation(1).rotationY(i*.4f).rotateZ(.2f).rotateX(i*2f)
            assertTrue(run(wheel).converged)
            assertEquals(0f,rig.pose.rotation(1).transform(Vector3f(x)).y,.009f)
        }
    }

    @Test fun coneTwistWrapAndOffsetSupport() {
        rig.beginStep()
        rig.basePose.rotation(1).rotateY(3.12f)
        assertTrue(run(IKConstraints.builder().twist(Y,3f,-3f).build()).converged)
        assertFalse(rig.isChanged(1))
        rig.beginStep()
        rig.basePose.rotation(1).rotateX(.4f).rotateY(.35f)
        assertTrue(run(IKConstraints.builder().align(Y,Y).then().twist(Y,0f,0f).build()).converged)
        rig.beginStep()
        rig.ikWeights[0] = 0f
        val pt = Vector3f(1f,-.1f,0f)
        val rule = IKConstraints.builder().minProjection(Y,arrayOf(pt),0f,0f).build()
        pt.zero()
        assertTrue(run(rule).converged)
        assertEquals(0f,rig.pose.rotation(1).transform(Vector3f(1f,-.1f,0f)).y,.001f)
    }

    @Test fun invalidTemplateAndExpiredMeasurementsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().build() }
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().then() }
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().lock(X).then().build() }
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().distance(-1f,1f) }
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().angle(zero,y,0f) }
        assertThrows(IllegalArgumentException::class.java) { IKConstraints.builder().minProjection(Y,emptyArray(),0f,0f) }
        val r = run(IKConstraints.builder().position().build())
        assertTrue(r.hasMeasurement())
        rig.submitPosition(chain,x,1.1f)
        rig.solve()
        assertEquals(IKStatus.INVALID_INPUT,r.status)
        assertFalse(r.hasMeasurement())
        assertThrows(IllegalArgumentException::class.java) { r.linearViolation(0) }
        rig.submitPosition(chain,x,.2f)
        rig.solve()
        assertEquals(0f,r.linearViolation(0),.001f)
        assertEquals(.8f,r.requestedLinearViolation(0),.001f)
        rig.submitPosition(chain,x,0f)
        rig.solve()
        assertEquals(0,r.groupCount())
        assertFalse(r.converged)
    }

    @Test fun twistSingularityIsLocalAndDoesNotPoisonFreeDirections() {
        rig.beginStep()
        rig.basePose.rotation(1).set(1f,0f,0f,0f)
        rig.ikWeights[1] = 0f
        val r = run(IKConstraints.builder().twist(Y,0f,0f).then().distance(X,.3f,.3f).build())
        assertFalse(r.groupDefined(0))
        assertEquals(Float.POSITIVE_INFINITY,r.angularViolation(0))
        assertTrue(r.groupSatisfied(1))
        assertEquals(0,r.satisfiedPrefix())
        assertTrue(rig.pose.global(1).isFinite)
    }

    @Test fun undefinedTwistStillAllowsProgressInTheSameGroup() {
        rig.beginStep()
        rig.basePose.rotation(1).set(1f, 0f, 0f, 0f)
        rig.ikWeights[1] = 0f
        val result = run(IKConstraints.builder().twist(Y, 0f, 0f).distance(X, .3f, .3f).build())
        assertFalse(result.groupDefined(0))
        assertFalse(result.converged)
        assertEquals(.3f, rig.pose.global(1).m30(), rig.settings.positionTolerance)
    }

    @Test fun frozenChainReportsActualErrorsAndAlreadySatisfiedContacts() {
        rig.beginStep()
        rig.ikWeights.fill(0f)
        val r = run(IKConstraints.builder().position().build())
        assertTrue(r.converged)
        rig.submitPosition(chain,x)
        rig.solve()
        assertEquals(IKStatus.NO_DOF,r.status)
        assertEquals(1f,r.linearViolation(0))
    }

    @Test fun rotationConeShellAndReversedPriorities() {
        rig.beginStep()
        rig.basePose.rotation(1).rotateZ(.6f)
        val c = run(IKConstraints.builder().angle(X,X,0f,.1f).then().rotation(.05f,.1f).build())
        assertTrue(c.converged)
        assertEquals(.1f,rig.pose.rotation(1).angle(),.009f)
        rig.beginStep()
        val shell = run(IKConstraints.builder().distance(.4f,.5f).build())
        assertTrue(shell.converged)
        assertEquals(.4f,rig.pose.position(0).length(),.001f)
        rig.beginStep()
        val r = run(IKConstraints.builder().lock(X).then().distance(X,1f,1f).build())
        assertEquals(1,r.satisfiedPrefix())
        assertEquals(0f,rig.pose.position(0).x,.001f)
    }

    @Test fun soleAtUniformScaleMeasuresLowestPointOnly() {
        rig.beginStep()
        rig.basePose.root.scale(2f)
        rig.ikWeights[1] = 0f
        val p = arrayOf(Vector3f(-.5f,-.1f,0f), Vector3f(.5f,.1f,0f))
        val rules = IKConstraints.builder().minProjection(Y,p,0f,0f).build()
        assertTrue(run(rules).converged)
        assertEquals(.2f,rig.pose.global(1).m31(),.001f)
        rig.beginStep()
        rig.basePose.rotation(1).rotateZ(-.5f)
        rig.ikWeights[1] = 0f
        assertTrue(run(rules).converged)
        assertEquals(0f,p.minOf { rig.pose.global(1).transformPosition(Vector3f(it)).y },.001f)
    }

    @Test fun tinyPositiveWeightCanBeOnlyAxis() {
        for (w in listOf(0f,1e-10f,1f,0f)) {
            rig.beginStep()
            rig.ikWeights[0] = w
            val r = run(IKConstraints.builder().distance(X,.6f,.6f).build())
            assertEquals(w > 0,r.converged)
            assertEquals(if (w > 0) .6f else 0f, rig.pose.position(0).x,.001f)
        }
    }
}
