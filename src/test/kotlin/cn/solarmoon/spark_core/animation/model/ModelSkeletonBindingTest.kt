package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.anim.StubAnimatable
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OLocator
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.skeleton.JointAxis
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.PI

class ModelSkeletonBindingTest {
    private val id = ModelIndex("test", ResourceLocation.fromNamespaceAndPath("spark_core", "skeleton_binding"))
    private val parent = OBone("base", null, Vec3(-1.0, 0.25, 0.1), Vec3(0.15, -0.2, 0.3), linkedMapOf(), emptyList(), null)
    private val child = OBone(
        "arm", "base", Vec3(0.5, 1.5, 0.1), Vec3(0.3, -0.15, -0.45),
        linkedMapOf("grip" to OLocator(Vec3(0.6, 0.9, 0.3), Vec3(0.2, 0.3, 0.45))),
        emptyList(), null, ikWeight = 0.35f
    )
    private val origin = OModel(16, 16, linkedMapOf(child.name to child, parent.name to parent))
    private val samples = mapOf(
        parent.name to KeyAnimData(Vec3(0.2, -0.3, 0.4), Vec3(0.2, -0.3, 0.1), Vec3(1.5, 0.6, 0.5)),
        child.name to KeyAnimData(Vec3(0.5, 0.3, 0.1), Vec3(-0.25, 0.35, -0.2))
    )

    @AfterEach
    fun clearOrigin() { OModel.ORIGINS.remove(id) }

    private fun instance(): ModelInstance {
        OModel.ORIGINS[id] = origin
        return ModelInstance(StubAnimatable(), id)
    }

    @Test
    fun publishedModelPivotAndLocatorAreTheReferenceForPhysicalFk() {
        val model = instance()
        for ((name, sample) in samples) model.pose.getBonePose(name).updateInternal(sample)
        val pose = SkeletonPose(origin.skeleton)
        model.skeletonBinding.readBasePose(pose, model.pose::getPhysicsLocalTransform)
        pose.fk()
        val locator = pose.anchor(origin.skeleton.anchor("grip"))

        // 手算的父子枢轴、初始角加增量和挂点偏移，独立于模型与骨架的实现。
        val pivot = Matrix4f().translation(-0.8f, -0.05f, 0.5f)
            .rotateZYX(0.4f, -0.5f, 0.35f).scale(1.5f, 0.6f, 0.5f)
            .translate(2f, 1.55f, 0.1f).rotateZYX(-0.65f, 0.2f, 0.05f)
        val expected = Matrix4f(pivot).translate(0.1f, -0.6f, 0.2f).rotateZYX(0.45f, 0.3f, 0.2f)
        assertTrue(locator.equals(expected, 1e-5f))
        assertFalse(locator.equals(model.pose.getSpaceBoneLocatorMatrix("grip"), 1e-5f))
        for (bone in model.pose.bonePoseList) bone.setChanged()
        assertTrue(pivot.equals(model.pose.getBonePose("arm").getSpaceBonePivotMatrix(), 1e-5f))
        assertTrue(locator.equals(model.pose.getSpaceBoneLocatorMatrix("grip"), 1e-5f))
        assertEquals(0.35f, origin.skeleton.nodes[origin.skeleton.index("arm")].ikWeight)
    }

    @Test
    fun sharedGeometryHasSeparateRuntimePosesAndNoWritesForUnmodifiedAnimation() {
        val a = instance()
        val b = instance()
        assertSame(a.skeletonBinding, b.skeletonBinding)
        assertSame(origin.skeleton, a.skeleton.skeleton)
        assertNotSame(a.skeleton, b.skeleton)
        val base = a.skeleton.basePose
        val solved = a.skeleton.pose
        a.skeletonBinding.readBasePose(base, samples::get)
        solved.copyFrom(base)
        a.skeletonBinding.writeChanges(base, solved, samples::get) { _, _ -> error("Unexpected write") }
        solved.rotation(0).mul(-1f)
        a.skeletonBinding.writeChanges(base, solved, samples::get) { _, _ -> error("Quaternion sign changed only") }
        solved.position(0).x = 5f
        assertEquals(0f, b.skeleton.pose.position(0).x)
        assertEquals(0.5f, base.position(0).x)
        val changed = linkedMapOf<String, KeyAnimData>()
        a.skeletonBinding.writeChanges(base, solved, samples::get) { name, value -> changed[name] = value }
        assertEquals(setOf("arm"), changed.keys)
        assertEquals(Vec3(5.0, 0.3, 0.1), changed.getValue("arm").position)
        assertSame(samples.getValue("arm").rotation, changed.getValue("arm").rotation)
        assertSame(samples.getValue("arm").scale, changed.getValue("arm").scale)

        OModel.ORIGINS[id] = OModel(8, 8, linkedMapOf())
        assertSame(origin.skeleton, a.skeletonBinding.skeleton)
        assertNotSame(a.skeletonBinding.skeleton, a.origin.skeleton)
    }

    @Test
    fun closestEulerBranchRoundTripsBeyondPitchLimitsAndAtBothSingularities() {
        val binding = origin.skeletonBinding
        val base = SkeletonPose(binding.skeleton)
        val solved = SkeletonPose(binding.skeleton)
        val reread = SkeletonPose(binding.skeleton)
        for (pitch in listOf(-PI / 2, PI / 2, -2.1, 1.9, 0.2)) {
            val original = KeyAnimData(rotation = Vec3(2.0, pitch + 0.1, PI + 0.4).subtract(child.rotation))
            binding.readBasePose(base) { if (it == child.name) original else null }
            solved.copyFrom(base)
            solved.rotation(0).rotationZYX((PI + 0.5).toFloat(), pitch.toFloat(), 2.1f)
            val output = mutableMapOf(child.name to original)
            binding.writeChanges(base, solved, output::get) { name, value -> output[name] = value }
            assertTrue(output.getValue(child.name).rotation.distanceTo(original.rotation) < 0.3)
            binding.readBasePose(reread, output::get)
            assertTrue(solved.fk().global(0).equals(reread.fk().global(0), 1e-5f), "pitch $pitch")
        }
    }

    @Test
    fun explicitAxisOverrideKeepsOtherModelChannelsReadOnly() {
        val hinge = JointDefinition.of(JointAxis(Vector3f(-1f, 0f, 0f), lower = -1f, upper = 1f))
        val binding = ModelSkeletonBinding(origin, mapOf("base" to JointDefinition.FIXED, "arm" to hinge))
        val base = SkeletonPose(binding.skeleton)
        binding.readBasePose(base, samples::get)
        val solved = SkeletonPose(binding.skeleton).copyFrom(base)
        val axes = binding.skeleton.nodes[0].joint.axes
        assertEquals(1, axes.count { it.writable })
        assertFalse(binding.skeleton.nodes[1].joint.writable)
        val index = axes.indexOfFirst { it.writable }
        assertEquals(-0.05f, solved.coordinates(0)[index], 1e-6f)
        solved.compose(0)
        assertTrue(base.fk().global(0).equals(solved.fk().global(0), 1e-5f))
        solved.coordinates(0)[index] = -0.8f
        solved.compose(0)
        val output = samples.toMutableMap()
        binding.writeChanges(base, solved, samples::get) { name, data -> output[name] = data }
        val r = output.getValue("arm").rotation
        assertEquals(0.5, r.x, 1e-6)
        assertEquals(0.35, r.y)
        assertEquals(-0.2, r.z)
        binding.readBasePose(base, output::get)
        assertTrue(base.fk().global(0).equals(solved.fk().global(0), 1e-5f))
    }

    @Test
    fun slideOverridesPreserveUnwrittenComponentsAndRejectMisalignedAxes() {
        val sliders = JointDefinition.of(
            JointAxis(Vector3f(1f, 0f, 0f), rotation = false),
            JointAxis(Vector3f(0f, 0f, -1f), rotation = false)
        )
        val binding = ModelSkeletonBinding(origin, mapOf("arm" to sliders))
        val base = SkeletonPose(binding.skeleton)
        binding.readBasePose(base, samples::get)
        val solved = SkeletonPose(binding.skeleton).copyFrom(base)
        val z = binding.skeleton.nodes[0].joint.axes.indexOfFirst { it.axis.z() < 0f }
        solved.coordinates(0)[z] = 0.5f
        solved.compose(0)
        val output = samples.toMutableMap()
        binding.writeChanges(base, solved, samples::get) { name, data -> output[name] = data }
        assertEquals(Vec3(0.5, 0.3, -0.5), output.getValue("arm").position)
        assertSame(samples.getValue("arm").rotation, output.getValue("arm").rotation)
        val tilted = JointDefinition.of(JointAxis(Vector3f(1f, 0.0001f, 0f)))
        assertThrows(IllegalArgumentException::class.java) { ModelSkeletonBinding(origin, mapOf("arm" to tilted)) }
    }
}
