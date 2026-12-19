package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import cn.solarmoon.spark_core.animation.anim.origin.OAnimationSet
import cn.solarmoon.spark_core.animation.model.BonePose
import cn.solarmoon.spark_core.animation.model.ModelController
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OLocator
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.skeleton.JointAxis
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSolveResult
import cn.solarmoon.spark_core.animation.skeleton.ik.IKStatus
import cn.solarmoon.spark_core.animation.skeleton.ik.IKTarget
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class IKPoseModifierTest {
    private val id = ModelIndex("entity", ResourceLocation.fromNamespaceAndPath("spark_core_test", "ik_pose"))
    private val previousModel = OModel.ORIGINS[id]
    private val previousSet = OAnimationSet.ORIGINS[id]
    private var onBone: (BonePose) -> Unit = {}
    private val host = object : IAnimatable<Unit> {
        override val animatable = Unit
        override val animLevel = null
        override val defaultModelIndex = id
        override val variables = mutableMapOf<String, Any>()
        override val animController by lazy { AnimController(this) }
        override val modelController by lazy { ModelController(this) }
        override fun getWorldPositionMatrix(partialTicks: Number) = Matrix4f()
        override fun onBoneUpdate(bonePose: BonePose) = onBone(bonePose)
    }
    private val controller get() = host.animController
    private val model get() = host.modelController.model!!

    private fun modelData(reach: Double = 2.0) = OModel(64, 64, linkedMapOf(
        "upper" to OBone("upper", null, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), emptyList(), null),
        "lower" to OBone("lower", "upper", Vec3(1.0, 0.0, 0.0), Vec3.ZERO,
            linkedMapOf("grip" to OLocator(Vec3(reach, 0.0, 0.0), Vec3.ZERO)), emptyList(), null)
    ))

    @BeforeEach
    fun setup() {
        OModel.ORIGINS[id] = modelData()
    }

    @AfterEach
    fun restore() {
        if (previousModel == null) OModel.ORIGINS.remove(id) else OModel.ORIGINS[id] = previousModel
        if (previousSet == null) OAnimationSet.ORIGINS.remove(id) else OAnimationSet.ORIGINS[id] = previousSet
    }

    private fun play(json: String): AnimInstance {
        val clip = OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(json)).result().orElseThrow()
        return AnimInstance(host, clip).apply {
            inTransitionTime = 0f
            outTransitionTime = 0f
            selfDriving = true
            enter()
        }
    }

    private fun assertGrip(x: Float, y: Float) {
        val point = model.pose.getSpaceLocator("grip")
        assertEquals(x, point.x, 1e-3f)
        assertEquals(y, point.y, 1e-3f)
        assertEquals(0f, point.z, 1e-3f)
    }

    @Test
    fun keyframesAndScalarsDriveFinalLocatorWithoutFeedback() {
        val clip = play("""
            {"animation_length":1,"loop":true,
              "bones":{"upper":{"position":[-4,0,0]},"lower":{"ik_weight":{"0":0,"0.5":1}}},
              "curves":{"plant":{"0":0,"0.5":1}}}
        """)
        var binds = 0
        var submissions = 0
        controller.poseModifier = IKPoseModifier { rig ->
            ++binds
            val grip = rig.bind(rig.skeleton.anchor("grip"))
            IKPoseModifier.Targets { frame ->
                ++submissions
                assertEquals(0.25f, rig.basePose.position(0).x, 1e-6f)
                assertEquals(2.25f, rig.basePose.anchor(grip.effector).m30(), 1e-6f)
                assertEquals(frame.scalars.curve("plant"), rig.ikWeights[1])
                rig.submit(grip, IKTarget(Vector3f(1.25f, 1f, 0f),
                    positionWeight = frame.scalars.curve("plant"), pole = Vector3f(1f, 0f, 0f)))
            }
        }
        controller.physTick()
        controller.tick()
        assertTrue(controller.hasTransformContribution("upper"))
        assertFalse(controller.hasTransformContribution("lower"))
        assertEquals(0, controller.ikContribution("lower"))
        assertGrip(2.25f, 0f)

        clip.time = 0.5f
        controller.physTick()
        assertNotEquals(0, controller.ikContribution("lower"))
        val solved = model.pose.getPhysicsLocalTransform("lower")!!
        assertTrue(solved.rotation.length() > 1.0)
        assertGrip(2.25f, 0f)
        controller.tick()
        assertGrip(1.25f, 1f)
        repeat(20) { controller.physTick() }
        controller.tick()
        assertGrip(1.25f, 1f)
        clip.time = 1f
        controller.physTick()
        controller.tick()
        assertGrip(2.25f, 0f)
        assertEquals(1, binds)
        assertEquals(23, submissions)
    }

    @Test
    fun partialPoseIsPublishedAndRefinedOnTheNextPhysicsSubstep() {
        val goal = IKTarget(Vector3f(1f, 1f, 0f), Quaternionf().rotateZ(1.5707964f))
        lateinit var result: IKSolveResult
        var active = true
        controller.poseModifier = IKPoseModifier { rig ->
            val task = rig.bind(rig.skeleton.anchor("grip")).apply { iterationBudget = 1 }
            result = rig.result(task)
            IKPoseModifier.Targets {
                if (active) rig.submit(task, goal)
            }
        }
        controller.physTick()
        assertEquals(IKStatus.ITERATION_LIMIT, result.status)
        assertNotEquals(Vec3.ZERO, model.pose.getPhysicsLocalTransform("lower")!!.rotation)
        controller.tick()
        val partial = model.pose.getSpaceLocator("grip")
        assertTrue(partial.y > 0f)
        assertTrue(partial.x > 1f)

        controller.physTick()
        assertTrue(result.warmStarted)
        repeat(6) { controller.physTick() }
        assertTrue(result.converged)
        controller.tick()
        assertGrip(1f, 1f)
        active = false
        controller.physTick()
        controller.tick()
        assertGrip(2f, 0f)
    }

    @Test
    fun proceduralOnlyPoseSupportsAxisOverridesAndReleasesWithoutClip() {
        val hinge = JointDefinition.of(JointAxis(Vector3f(0f, 0f, 1f), lower = 0f, upper = 0.4f))
        var enabled = true
        controller.poseModifier = IKPoseModifier(mapOf("lower" to hinge)) { rig ->
            val grip = rig.bind(rig.skeleton.anchor("grip"), rig.skeleton.index("lower"))
            IKPoseModifier.Targets {
                if (enabled) rig.submit(grip, IKTarget(Vector3f(1f, 1f, 0f)))
            }
        }
        controller.physTick()
        assertFalse(controller.isPlayingAnim)
        assertFalse(controller.hasTransformContribution("lower"))
        assertEquals(32, controller.ikContribution("lower"))
        assertEquals(0.4, model.pose.getPhysicsLocalTransform("lower")!!.rotation.z, 1e-5)
        enabled = false
        controller.physTick()
        assertEquals(0, controller.ikContribution("lower"))
        assertEquals(Vec3.ZERO, model.pose.getPhysicsLocalTransform("lower")!!.rotation)
        enabled = true
        controller.physTick()
        controller.poseModifier = null
        controller.advancePose(3)
        assertEquals(Vec3.ZERO, model.pose.getPhysicsLocalTransform("lower")!!.rotation)
        assertEquals(0, controller.ikContribution("lower"))
    }

    @Test
    fun fullRateSamplingDoesNotDoubleAdvanceTimeAndLodDoesNotRetainExitedClip() {
        val clip = play("""{"loop":true,"animation_length":2,"bones":{"upper":{"position":[-16,0,0]}},"curves":{"a":1}}""")
        clip.selfDriving = false
        var calls = 0
        controller.poseModifier = PoseModifier { frame ->
            calls++
            val upper = frame["upper"]!!
            frame["upper"] = upper.copy(position = upper.position.add(2.0, 0.0, 0.0))
        }
        controller.advancePose(3)
        controller.changeSpeed(2, 2f)
        controller.advancePose(3)
        assertEquals(1, calls)
        assertEquals(1, controller.speedChangeTime)
        val time = clip.time
        controller.requireFullPose = true
        controller.advancePose(3)
        assertEquals(2, calls)
        assertEquals(time + 2f * clip.step, clip.time, 1e-6f)
        assertEquals(3.0, model.pose.getPhysicsLocalTransform("upper")!!.position.x)
        controller.requireFullPose = false
        clip.exit()
        controller.advancePose(3)
        assertFalse(controller.scalars.hasCurve("a"))
        assertEquals(2.0, model.pose.getPhysicsLocalTransform("upper")!!.position.x)
        controller.poseModifier = null
        controller.advancePose(3)
        assertEquals(Vec3.ZERO, model.pose.getPhysicsLocalTransform("upper")!!.position)
    }

    @Test
    fun controllerCanSampleScalarsWithoutCreatingAModelRig() {
        // 普通模型容许不同骨骼拥有同名 locator，严格的 IK 绑定会拒绝这种歧义。
        // 仅订阅标量时，不应触发骨架构建。
        val legacy = modelData()
        legacy.bones["upper"] = OBone("upper", null, Vec3.ZERO, Vec3.ZERO,
            linkedMapOf("grip" to OLocator(Vec3.ZERO, Vec3.ZERO)), emptyList(), null, ikWeight = 0.35f)
        OModel.ORIGINS[id] = OModel(64, 64, legacy.bones)
        host.modelController.setModel(id)
        val clip = play("""{"bones":{"upper":{"ik_weight":0.2}},"curves":{"plant":0.75}}""")
        controller.physTick()
        val values = controller.scalars
        assertEquals(0.2f, values.ikWeight("upper"))
        assertEquals(0.2f, controller.ikWeight("upper"))
        assertEquals(0.75f, values.curve("plant"))
        assertFalse(controller.hasTransformContribution("upper"))
        clip.exit()
        controller.physTick()
        assertSame(values, controller.scalars)
        assertFalse(values.hasIkWeight("upper"))
        assertFalse(values.hasCurve("plant"))
        assertEquals(0.35f, controller.ikWeight("upper"))
        assertThrows(IllegalArgumentException::class.java) { model.skeleton }
    }

    @Test
    fun staleResourcesInvalidateTargetsAndRebindOnMainThread() {
        var binds = 0
        var samples = 0
        controller.poseModifier = IKPoseModifier { rig ->
            binds++
            val chain = rig.bind(rig.skeleton.anchor("grip"))
            IKPoseModifier.Targets {
                samples++
                rig.submit(chain, IKTarget(Vector3f(1f, 1f, 0f)))
            }
        }
        val original = model
        original.textureLocation = id.location
        controller.physTick()
        controller.tick()
        assertGrip(1f, 1f)
        OModel.ORIGINS[id] = modelData(2.25)
        controller.physTick()
        assertEquals(1, samples)
        assertEquals(0, controller.ikContribution("upper"))
        assertEquals(Vec3.ZERO, original.pose.getPhysicsLocalTransform("lower")!!.rotation)
        assertFalse(original.skeleton.hasContribution(1))
        controller.tick()
        assertNotSame(original, model)
        assertEquals(id.location, model.textureLocation)
        assertSame(OModel.ORIGINS[id], model.pose.sourceOrigin)
        controller.physTick()
        controller.tick()
        assertEquals(2, binds)
        assertGrip(1f, 1f)
        OAnimationSet.ORIGINS[id] = OAnimationSet(linkedMapOf())
        controller.physTick()
        assertEquals(3, binds)
        host.modelController.setModel(id)
        controller.physTick()
        assertEquals(4, binds)
        assertEquals(4, samples)
    }

    @Test
    fun detachAndModelChangeInSameStepKeepsNewModelsAnimation() {
        play("""{"loop":true,"animation_length":2,"bones":{"upper":{"position":[-16,0,0]}}}""")
        controller.poseModifier = PoseModifier { it["upper"] = KeyAnimData.IDENTITY }
        controller.physTick()
        assertEquals(Vec3.ZERO, model.pose.getPhysicsLocalTransform("upper")!!.position)
        host.modelController.setModel(id)
        controller.poseModifier = null
        controller.advancePose(3)
        assertEquals(1.0, model.pose.getPhysicsLocalTransform("upper")!!.position.x)
    }

    @Test
    fun mainThreadSeesOnlyCompleteFramesWhileModifierIsRunning() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val seen = mutableListOf<Pair<Double, Double>>()
        var counter = 0
        onBone = {
            if (it.name == "upper") seen.add(it.localTransform.position.x to
                model.pose.getBonePose("lower").localTransform.position.x)
        }
        controller.poseModifier = PoseModifier { frame ->
            val i = (++counter).toDouble()
            frame["upper"] = KeyAnimData(position = Vec3(i, 0.0, 0.0))
            if (counter == 2) {
                started.countDown()
                assertTrue(finish.await(5, TimeUnit.SECONDS))
            }
            frame["lower"] = KeyAnimData(position = Vec3(i * 10, 0.0, 0.0))
        }
        controller.physTick()
        val updating = CompletableFuture.runAsync { controller.physTick() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            controller.tick()
            assertEquals(1.0, model.pose.getPhysicsLocalTransform("upper")!!.position.x)
        } finally {
            finish.countDown()
        }
        updating.get(5, TimeUnit.SECONDS)
        controller.tick()
        assertEquals(listOf(1.0 to 10.0, 2.0 to 20.0), seen)
    }

    @Test
    fun copyKeepsListAndMapConsistentAndSharesOnlyFinalTransforms() {
        controller.poseModifier = PoseModifier { frame ->
            frame["upper"] = KeyAnimData(position = Vec3(7.0, 0.0, 0.0))
            frame["lower"] = KeyAnimData(position = Vec3(9.0, 0.0, 0.0))
        }
        controller.physTick()
        controller.tick()
        val pose = model.pose
        val copy = pose.copy()
        assertSame(copy.bonePoseList.first(), copy.getBonePose("upper"))
        assertNotSame(pose.getBonePose("upper"), copy.getBonePose("upper"))
        copy.copyPhysicsAnimationFrom(pose, setOf("lower"))
        copy.publish()
        assertEquals(7.0, copy.getBonePose("upper").getLocalPosition().x)
        assertEquals(Vec3.ZERO, copy.getPhysicsLocalTransform("lower")!!.position)
        assertEquals(9.0, pose.getBonePose("lower").getLocalPosition().x)
        assertEquals(9.0, copy.getBonePose("lower").getLocalPosition(0).x)
    }
}
