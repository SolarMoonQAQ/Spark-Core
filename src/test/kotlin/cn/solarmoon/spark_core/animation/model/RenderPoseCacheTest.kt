package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.anim.StubAnimatable
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OCube
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.model.origin.OUVUnion
import cn.solarmoon.spark_core.animation.renderer.render
import cn.solarmoon.spark_core.compat.accelerated_rendering.ARCompat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RenderPoseCacheTest {
    private val id = ModelIndex("test", ResourceLocation.fromNamespaceAndPath("spark_core", "render_pose"))
    private val root = OBone("root", null, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), emptyList(), null)
    private val cube = OCube(Vec3.ZERO, Vec3(1.0, 1.0, 1.0), Vec3.ZERO, Vec3.ZERO, 0.0,
        OUVUnion(null, emptyMap()), false, 16, 16)
    private val arm = OBone("arm", "root", Vec3(0.5, 1.5, 0.0), Vec3(0.1, 0.2, -0.3),
        linkedMapOf(), listOf(cube), null)
    private val origin = OModel(16, 16, linkedMapOf("arm" to arm, "root" to root))

    private fun pose(model: OModel = origin): ModelPose {
        OModel.ORIGINS[id] = model
        return ModelInstance(StubAnimatable(), id).pose
    }

    @AfterEach
    fun clearOrigin() { OModel.ORIGINS.remove(id) }

    @Test
    fun childFirstMatchesBothParentChainsAcrossInterpolationAndMirroring() {
        val pose = pose()
        pose.getBonePose("root").localTransform = KeyAnimData(
            Vec3(1.0, 2.0, 3.0), Vec3(-0.1, 0.4, 0.5), Vec3(-2.0, 1.5, 0.5))
        pose.getBonePose("arm").localTransform = KeyAnimData(rotation = Vec3(0.2, 0.0, 0.3))
        for (t in listOf(0f, 0.25f, 0.75f, 1f, 0.25f)) {
            for (bone in listOf(arm, root, arm)) {
                val result = requireNotNull(pose.renderTransform(bone, t))
                assertTrue(bone.applyTransformWithParents(pose, Matrix4f(), t).equals(result.position, 1e-6f))
                assertTrue(bone.applyNormalTransformWithParents(pose, Matrix3f(), t).equals(result.normal, 1e-6f))
            }
        }
    }

    @Test
    fun physicsCommitIsInvisibleUntilPublishAndSameTickCorrectionsInvalidateDescendants() {
        val pose = pose()
        fun x() = requireNotNull(pose.renderTransform(arm, 0.5f)).position.m30()
        val initial = x()
        pose.commit(arrayOf(KeyAnimData(), KeyAnimData(position = Vec3(4.0, 0.0, 0.0))))
        assertEquals(initial, x())
        pose.publish()
        assertEquals(initial + 2f, x(), 1e-6f)
        val copy = pose.copy()
        pose.getBonePose("root").localTransform = KeyAnimData(position = Vec3(8.0, 0.0, 0.0))
        assertEquals(initial + 4f, x(), 1e-6f)
        pose.getBonePose("root").oLocalTransform = KeyAnimData(position = Vec3(2.0, 0.0, 0.0))
        assertEquals(initial + 5f, x(), 1e-6f)
        assertEquals(initial + 2f, requireNotNull(copy.renderTransform(arm, 0.5f)).position.m30(), 1e-6f)
    }

    @Test
    fun visibilityFollowsParentScaleAndRecoversAtSamePartialTick() {
        val pose = pose()
        val parent = pose.getBonePose("root")
        assertNotNull(pose.renderTransform(arm, 1f))
        parent.localTransform = KeyAnimData(scale = Vec3.ZERO)
        assertNull(pose.renderTransform(arm, 1f))
        assertNull(pose.renderTransform(root, 1f))
        parent.localTransform = KeyAnimData(scale = Vec3(1.0, 0.0, 1.0))
        assertNotNull(pose.renderTransform(arm, 1f))
        parent.localTransform = KeyAnimData()
        assertTrue(requireNotNull(pose.renderTransform(arm, 1f)).normal.isFinite)
    }

    @Test
    fun reloadKeepsThePivotBoundToEachPoseEvenAtANewPartialTick() {
        val original = pose()
        val before = Matrix4f(requireNotNull(original.renderTransform(arm, 0f)).position)
        val nextArm = arm.copy(pivot = Vec3(3.0, -0.5, 0.0), cubes = emptyList())
        val replacement = pose(OModel(16, 16, linkedMapOf("arm" to nextArm, "root" to root.copy())))
        assertFalse(before.equals(requireNotNull(replacement.renderTransform(nextArm, 1f)).position, 1e-6f))
        assertTrue(before.equals(requireNotNull(original.renderTransform(arm, 1f)).position, 1e-6f))
    }

    @Test
    fun cyclicParentsAndMissingPoseDoNotDraw() {
        val loop = root.copy(parentName = arm.name)
        val cyclic = pose(OModel(16, 16, linkedMapOf("root" to loop, "arm" to arm.copy(cubes = emptyList()))))
        assertNull(cyclic.renderTransform(loop, 1f))
        val incomplete = pose()
        incomplete.bonePoses.remove("root")
        assertNull(incomplete.renderTransform(arm, 1f))
    }

    @Test
    fun forcedHitboxUsesAllSixFacesAtEachPlacementEvenWithAccelerationAvailable() {
        val pose = pose()
        val stack = PoseStack()
        val buffer = Positions()
        val loaded = ARCompat.IS_LOADED
        try {
            ARCompat.IS_LOADED = false
            arm.render(pose, stack, buffer, 0, 0, -1, 1f)
            assertTrue(buffer.x.isEmpty())
            ARCompat.IS_LOADED = true
            arm.render(pose, stack, buffer, 0, 0, -1, 1f, force = true)
            assertEquals(24, buffer.x.size)
            stack.translate(5f, 0f, 0f)
            arm.render(pose, stack, buffer, 0, 0, -1, 1f, force = true)
            assertEquals(48, buffer.x.size)
            for (i in 0 until 24) assertEquals(buffer.x[i] + 5f, buffer.x[i + 24], 1e-6f)
            cube.renderVertexes(stack, buffer, 0, 0, -1, force = true)
            assertEquals(72, buffer.x.size)
        } finally {
            ARCompat.IS_LOADED = loaded
        }
    }

    private class Positions : VertexConsumer {
        val x = mutableListOf<Float>()
        override fun addVertex(x: Float, y: Float, z: Float) = apply { this.x.add(x) }
        override fun setColor(r: Int, g: Int, b: Int, a: Int) = this
        override fun setUv(u: Float, v: Float) = this
        override fun setUv1(u: Int, v: Int) = this
        override fun setUv2(u: Int, v: Int) = this
        override fun setNormal(x: Float, y: Float, z: Float) = this
    }
}
