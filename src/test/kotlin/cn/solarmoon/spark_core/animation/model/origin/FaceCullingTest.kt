package cn.solarmoon.spark_core.animation.model.origin

import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FaceCullingTest {
    private fun cube(x: Double, mirror: Boolean, depth: Double = 1.0) = OCube(
        Vec3(x, x, x), Vec3(1.0, 1.0, depth), Vec3.ZERO, Vec3.ZERO, 0.0,
        OUVUnion(Vec2.ZERO, null), mirror, 16, 16
    )

    @Test
    fun untexturedHitboxStillHasFiniteCoordinatesForForcedRendering() {
        val hitbox = cube(0.0, false).copy(uvUnion = OUVUnion(null, emptyMap()))
        for (face in hitbox.polygonSet) {
            assertFalse(face.hasUv)
            assertTrue(face.vertexes.all { it.u == 0f && it.v == 0f })
        }
    }

    @Test
    fun boundsAndNormalsFollowGeometryEvenWhenMirrored() {
        val original = cube(0.0, false)
        val mirrored = cube(-10.0, true)
        for ((a, b) in original.polygonSet.zip(mirrored.polygonSet)) {
            assertEquals(a.size, b.size, 1e-6f)
            val outward = Vector3f(b.center).add(9.5f, 9.5f, 9.5f)
            assertTrue(outward.dot(b.normal) > 0f, b.direction.name)
            b.normal.negate()
            assertTrue(outward.dot(b.normal) > 0f)
        }
    }

    private val faces = FaceCulling()
    private val ortho = Matrix4f().ortho(-1f, 1f, -1f, 1f, 0.01f, 100f)
    private val perspective = Matrix4f().perspective(1f, 1f, 0.01f, 100f)

    @Test
    fun thinPlanesUseWindingForBothCameraTypes() {
        val flat = cube(0.0, false, 0.0)
        for (projection in listOf(ortho, perspective)) {
            for (angle in listOf(-0.785f, 0.785f)) {
                faces.setup(projection, Matrix4f().translation(0f, 0f, -3f), 800, 800, true)
                fun project(model: Matrix4f) = faces.projectCube(flat.vertices.corners.map {
                    model.transformPosition(it.x, it.y, it.z, Vector3f())
                }.toTypedArray())
                assertTrue(project(Matrix4f().rotateY(angle)))
                assertTrue(faces.rejectQuad(flat.polygonSet[2]))
                assertFalse(faces.rejectQuad(flat.polygonSet[3]))
                assertTrue(project(Matrix4f().rotateY(angle).scale(-1f, 1f, 1f)))
                assertFalse(faces.rejectQuad(flat.polygonSet[2]))
                assertTrue(faces.rejectQuad(flat.polygonSet[3]))
            }
        }
    }

    @Test
    fun meshUsesWindingAndPreservesDoubleSidedAndClippedTriangles() {
        val a = Vec3(0.0, 0.0, -1.0)
        val b = Vec3(1.0, 0.0, -1.0)
        val c = Vec3(0.0, 1.0, -1.0)
        for (singleSided in listOf(false, true)) {
            faces.setup(perspective, Matrix4f(), 400, 400, singleSided)
            faces.transform(Matrix4f())
            assertFalse(faces.rejectTriangle(a, b, c))
            assertEquals(singleSided, faces.rejectTriangle(a, c, b))
            assertFalse(faces.rejectTriangle(a, c, Vec3(1.0, 0.0, 0.1)))
        }
    }

    @Test
    fun onlyRejectSubpixelFacesThatMissEverySample() {
        faces.setup(ortho, Matrix4f(), 100, 100, true)
        faces.transform(Matrix4f().translation(0f, 0f, -1f))
        fun tiny(x: Double) = faces.rejectTriangle(
            Vec3(x, x, 0.0), Vec3(x + 0.006, x, 0.0), Vec3(x, x + 0.006, 0.0)
        )
        assertTrue(tiny(0.001))
        assertFalse(tiny(0.008))
        assertFalse(tiny(-0.012))
        assertFalse(faces.rejectTriangle(Vec3(-0.9, 0.01, 0.0), Vec3.ZERO, Vec3(0.9, 0.01, 0.0)))
    }
}
