package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.animation.renderer.emit
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.core.Direction
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BakedBoneGeometryTest {
    private val cube = OCube(Vec3(-1.0, 0.0, -0.5), Vec3(1.0, 0.75, 0.5),
        Vec3(0.25, -0.5, 0.125), Vec3(0.25, 0.3, -0.6), 0.01, OUVUnion(Vec2.ZERO, null), true, 64, 64)
    private fun bone(cubes: List<OCube>, mesh: OMesh? = null) =
        OBone("body", null, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), cubes, mesh)
    private val pose = Matrix4f().translation(2f, -1f, -6f).rotateY(0.8f).scale(1.5f, 0.6f, -1f)
    private val normal = Matrix3f(pose).invert().transpose()

    private class Capture : VertexConsumer {
        val vertices = mutableListOf<FloatArray>()
        val colors = mutableListOf<Int>()
        val lights = mutableListOf<Int>()
        val overlays = mutableListOf<Int>()
        override fun addVertex(
            x: Float, y: Float, z: Float, color: Int, u: Float, v: Float,
            overlay: Int, light: Int, normalX: Float, normalY: Float, normalZ: Float
        ) {
            vertices.add(floatArrayOf(x, y, z, u, v, normalX, normalY, normalZ))
            colors.add(color)
            lights.add(light)
            overlays.add(overlay)
        }
        override fun addVertex(x: Float, y: Float, z: Float) = error("packed vertices expected")
        override fun setColor(r: Int, g: Int, b: Int, a: Int) = this
        override fun setUv(u: Float, v: Float) = this
        override fun setUv1(u: Int, v: Int) = this
        override fun setUv2(u: Int, v: Int) = this
        override fun setNormal(x: Float, y: Float, z: Float) = this
    }

    @Test
    fun mirroredCubeSharesEightPointsAndRetainsFaceOrderAndUvs() {
        val bone = bone(listOf(cube))
        val geometry = bone.bakedGeometry
        assertSame(geometry, bone.bakedGeometry)
        assertEquals(8, geometry.positionCount)
        assertEquals(6, geometry.normalCount)
        assertEquals(24, geometry.vertexCount)
        val baked = Capture()
        bone.emit(pose, normal, baked, 4, 5, 6, false, null)
        val direct = Capture()
        val stack = PoseStack()
        stack.last().pose().set(pose)
        stack.last().normal().set(normal)
        cube.renderVertexes(stack, direct, 4, 5, 6, false, true)
        val model = Matrix4f(pose).mul(cube.buildLocalTransformMatrix())
        val directions = Matrix3f(normal).mul(cube.buildLocalNormalMatrix())
        var index = 0
        for (face in cube.polygonSet) {
            val n = directions.transform(face.normal).normalize()
            for (v in face.vertexes) {
                val p = model.transformPosition(v.x, v.y, v.z, Vector3f())
                val expected = floatArrayOf(p.x, p.y, p.z, v.u, v.v, n.x, n.y, n.z)
                assertArrayEquals(expected, direct.vertices[index], 1e-6f)
                assertArrayEquals(expected, baked.vertices[index++], 2e-6f)
            }
        }
    }

    @Test
    fun poseAndDrawParametersStayDynamicAndReloadUsesNewBone() {
        val bone = bone(listOf(cube))
        val out = Capture()
        val offset = Matrix4f().translation(5f, 0f, 0f)
        bone.emit(Matrix4f(), Matrix3f(), out, 1, 2, 3, false, null)
        bone.emit(offset, Matrix3f(), out, 4, 5, 6, false, null)
        for (i in 0 until 24) {
            assertEquals(out.vertices[i][0] + 5f, out.vertices[i + 24][0], 1e-6f)
            assertEquals(4, out.lights[i + 24])
            assertEquals(5, out.overlays[i + 24])
            assertEquals(6, out.colors[i + 24])
        }
        val replacement = bone.copy(cubes = listOf(cube.copy(uvUnion = OUVUnion(null, emptyMap()))))
        assertNotSame(bone.bakedGeometry, replacement.bakedGeometry)
        assertEquals(0, replacement.bakedGeometry.vertexCount)
        assertEquals(24, bone.bakedGeometry.vertexCount)
        replacement.emit(pose, normal, out, 4, 5, 6, true, null)
        assertEquals(72, out.vertices.size)
    }

    @Test
    fun partialCubeAndMeshRetainSeamsHardEdgesAndTrianglePadding() {
        val uv = OUVUnion(null, mapOf(Direction.EAST to OUVUnion.FaceUV(Vec2.ZERO, Vec2(8f, 12f))))
        val panel = cube.copy(uvUnion = uv)
        fun vertex(x: Double, y: Double, u: Float, n: Vec3 = Vec3(0.0, 0.0, 1.0)) =
            OMeshVertex(Vec3(x, y, 0.0), n, Vec2(u, y.toFloat()))
        val a = vertex(0.0, 0.0, 0f)
        val b = vertex(1.0, 0.0, 1f)
        val c = vertex(1.0, 1.0, 1f)
        val d = vertex(0.0, 1.0, 0f)
        val seam = vertex(0.0, 0.0, 0.8f, Vec3(1.0, 0.0, 0.0))
        val mesh = OMesh(true, 16, 16, listOf(OMeshPolygon(listOf(a, b, c, d)), OMeshPolygon(listOf(seam, c, d))))
        val bone = bone(listOf(panel), mesh)
        assertEquals(8, bone.bakedGeometry.positionCount)
        val expected = Capture()
        panel.emit(pose, normal, expected, 1, 2, 3, false, null)
        mesh.emit(pose, normal, expected, 1, 2, 3, null)
        val actual = Capture()
        bone.emit(pose, normal, actual, 1, 2, 3, false, null)
        assertEquals(16, actual.vertices.size)
        for (i in expected.vertices.indices) assertArrayEquals(expected.vertices[i], actual.vertices[i], 2e-6f)
        assertArrayEquals(actual.vertices[6], actual.vertices[7])
        assertEquals(0.8f, actual.vertices[12][3])
    }

    @Test
    fun eachDrawProjectsAgainAndSingularNormalsStayFinite() {
        val bone = bone(listOf(cube.copy(rotation = Vec3.ZERO)))
        val cull = FaceCulling()
        cull.setup(Matrix4f().ortho(-2f, 2f, -2f, 2f, 0.1f, 100f), Matrix4f(), 512, 512, true)
        val out = Capture()
        bone.emit(Matrix4f().translation(0f, 0f, -2f), Matrix3f().zero(), out, 0, 0, -1, false, cull)
        assertTrue(out.vertices.size in 4..20)
        assertTrue(out.vertices.all { v -> v.all { it.isFinite() } })
        val count = out.vertices.size
        bone.emit(Matrix4f().translation(0f, 0f, -2f).scale(0.0001f), normal, out, 0, 0, -1, false, cull)
        assertEquals(count, out.vertices.size)
        bone.emit(pose, normal, out, 0, 0, -1, false, null)
        assertEquals(count + 24, out.vertices.size)
    }
}
