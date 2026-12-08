package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.anim.StubAnimatable
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.*
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs

class ModelDecalProjectionTest {
    private val id = ModelIndex("test", resource("surface_decal"))
    private val otherId = ModelIndex("test", resource("surface_decal_other"))
    private val origin = ODecal(resource("decal_a"), 2.0, 2.0, 2.0)
    private val z = Vec3(0.0, 0.0, 1.0)

    @AfterEach
    fun clearOrigins() {
        OModel.ORIGINS.remove(id)
        OModel.ORIGINS.remove(otherId)
    }

    @Test
    fun `triangle with all vertices outside clips to the box and fills the expected UV rectangle`() {
        val model = model(bone("panel", coveringFace()))
        val fragment = project(model, origin.copy(height = 1.0))!!.bones.single().mesh!!
        assertEquals(4, fragment.vertices.size)
        assertEquals(6, fragment.triangleIndices.size)
        assertEquals(setOf(0f to 0f, 0f to 1f, 1f to 0f, 1f to 1f), fragment.vertices.map { it.u to it.v }.toSet())
        for (point in fragment.vertices) {
            assertVector(Vec3((point.u - 0.5) * 2.0, 0.5 - point.v, 0.0), point.positionB)
            assertVector(z, point.normalB)
        }
        assertEquals(2.0, indexedArea(fragment), 1e-12)
    }

    @Test
    fun `front and back box planes clip a tilted face`() {
        val fragment = project(model(bone("panel", coveringFace(zPerX = 0.5))), origin.copy(depth = 0.6))!!
            .bones.single().mesh!!
        val points = fragment.vertices.map { it.positionB }
        assertEquals(-0.6, points.minOf { it.x }, 1e-12)
        assertEquals(0.6, points.maxOf { it.x }, 1e-12)
        assertEquals(-0.3, points.minOf { it.z }, 1e-12)
        assertEquals(0.3, points.maxOf { it.z }, 1e-12)
        for (p in points) {
            assertTrue(abs(p.y) <= 1.0 + 1e-12)
            assertEquals(0.5 * p.x, p.z, 1e-12)
        }
        assertEquals(2.4 * kotlin.math.sqrt(1.25), indexedArea(fragment), 1e-12)
    }

    @Test
    fun `miss point contact edge contact and degenerate inputs leave no binding`() {
        val miss = coveringFace(zOffset = 2.0)
        val point = face(Vec3(1.0, 0.0, 0.0), Vec3(2.0, -1.0, 0.0), Vec3(2.0, 1.0, 0.0))
        val edge = face(Vec3(1.0, -0.5, 0.0), Vec3(2.0, 0.0, 0.0), Vec3(1.0, 0.5, 0.0))
        val degenerate = face(Vec3(-1.0, 0.0, 0.0), Vec3.ZERO, Vec3(1.0, 0.0, 0.0))
        assertNull(project(model(bone("miss", miss), bone("point", point), bone("edge", edge), bone("degenerate", degenerate))))
        // 投影盒是闭区间：落在深度边界上的非零面积表面也能接收贴花。
        val boundary = project(model(bone("boundary", coveringFace(zOffset = 1.0))))!!
        assertEquals(4.0, indexedArea(boundary.bones.single().mesh!!), 1e-12)
    }

    @Test
    fun `clips with the geometric normal and interpolates shading normals before normalization`() {
        val a = Vec3(1.0, 0.0, 0.0)
        val b = Vec3(0.0, 1.0, 0.0)
        val c = z.scale(-1.0)
        val front = face(Vec3.ZERO, Vec3(3.0, 0.0, 0.0), Vec3(0.0, 3.0, 0.0), listOf(a, b, c))
        val back = face(Vec3.ZERO, Vec3(0.0, 3.0, 0.0), Vec3(3.0, 0.0, 0.0))
        val result = project(model(bone("front", front), bone("back", back)), origin.copy(minFacingCos = 1.0))!!
        val bone = result.bones.single()
        assertEquals("front", bone.boneName)
        val fragment = bone.mesh!!
        assertEquals(1.0, indexedArea(fragment), 1e-12)
        for (vertex in fragment.vertices) {
            val wb = vertex.positionB.x / 3.0
            val wc = vertex.positionB.y / 3.0
            assertVector(a.scale(1.0 - wb - wc).add(b.scale(wb)).add(c.scale(wc)).normalize(), vertex.normalB)
            assertEquals(1.0, vertex.normalB.length(), 1e-12)
        }
    }

    @Test
    fun `facing transforms normals with inverse transpose under nonuniform scale`() {
        val model = model(bone("panel", coveringFace(zPerX = 1.0)))
        val headOn = Matrix4d().scale(3.0, 1.0, 0.5).invertAffine()
        val oblique = Matrix4d().scale(0.5, 1.0, 3.0).invertAffine()
        val narrow = origin.copy(depth = 20.0, minFacingCos = 0.95)
        assertNotNull(project(model, narrow, projector = headOn))
        assertNull(project(model, narrow, projector = oblique))
    }

    @Test
    fun `one decal spans moving bones and independent receiver roots without rediscovering surfaces`() {
        val eligible = coveringFace()
        val model = model(bone("hull", eligible), bone("hinge", eligible), bone("excluded", eligible),
            bone("hiddenParent"), bone("hidden", eligible, parent = "hiddenParent"), bone("singular", eligible), bone("far", eligible))
        animate(model, "hiddenParent", scale = Vec3.ZERO)
        animate(model, "singular", scale = Vec3(1.0, 1.0, 0.0))
        animate(model, "far", position = Vec3(20.0, 0.0, 0.0))
        val other = ModelInstance(StubAnimatable(), id)
        val rootB = Matrix4d().translation(0.5, 0.0, -0.25)
        val hit = ModelSurfaceQuery.raycast(model, z, z.scale(-1.0), includedBones = setOf("hinge"))!!
        val projector = ModelDecalProjection.projectorAtHit(hit)
        val result = project(model, projector = projector, excluded = setOf("excluded"))!!
        val second = project(other, projector = Matrix4d(rootB).invertAffine().mul(projector), included = setOf("hull"))!!
        assertEquals(listOf("hinge", "hull"), result.bones.map { it.boneName })
        assertEquals(listOf("hull"), second.bones.map { it.boneName })
        val referenceToProjector = Matrix4d(projector).invertAffine()
        for (vertex in second.bones.single().mesh!!.vertices) {
            val point = transform(referenceToProjector, transform(rootB, vertex.positionB))
            assertEquals(point.x / origin.width + 0.5, vertex.u.toDouble(), 1e-6)
            assertEquals(0.5 - point.y / origin.height, vertex.v.toDouble(), 1e-6)
        }

        val hinge = result.bones[0].mesh!!
        val pointA = hinge.vertices.first().positionB
        val pointB = second.bones.single().mesh!!.vertices.first().positionB
        val beforeB = transform(rootB, pointB)
        val moveA = Vec3(3.0, 2.0, 1.0)
        val moveB = Vec3(-2.0, 0.0, 0.0)
        animate(model, "hinge", position = moveA)
        animate(model, "far")
        val movedRootB = Matrix4d().translation(moveB.x, moveB.y, moveB.z).mul(rootB)
        assertVector(pointA.add(moveA), transform(Matrix4d(model.pose.getBonePose("hinge").getSpaceBoneMatrix()), pointA))
        assertVector(beforeB.add(moveB), transform(movedRootB.mul(Matrix4d(other.pose.getBonePose("hull").getSpaceBoneMatrix())), pointB))
        assertMeshes(result, ModelDecalProjection.rebuild(result, model))
        assertMeshes(second, ModelDecalProjection.rebuild(second, other))
    }

    @Test
    fun `hit projector and stored affine preserve shear and reproduce the mesh after pose changes`() {
        val model = model(bone("parent"), bone("child", coveringFace(), parent = "parent"))
        animate(model, "parent", scale = Vec3(2.0, 0.5, 1.5))
        animate(model, "child", rotation = Vec3(0.3, 0.6, 0.0))
        val root = Matrix4d().translation(7.0, 2.0, 3.0).rotateX(1.4)
        val boneToRef = Matrix4d(root).mul(Matrix4d(model.pose.getBonePose("child").getSpaceBoneMatrix()))
        val center = transform(boneToRef, Vec3.ZERO)
        val normal = boneToRef.transformDirection(Vector3d(1.0, 0.0, 0.0))
            .cross(boneToRef.transformDirection(Vector3d(0.0, 1.0, 0.0))).normalize().asSurfaceVec()
        val hit = ModelSurfaceQuery.raycast(model, root, center.add(normal), center.subtract(normal))!!
        val unrolled = ModelDecalProjection.projectorAtHit(hit)
        val rolled = ModelDecalProjection.projectorAtHit(hit, Math.PI / 2)
        assertVector(center, transform(rolled, Vec3.ZERO))
        assertVector(normal, rolled.transformDirection(Vector3d(0.0, 0.0, 1.0)).asSurfaceVec())
        assertVector(unrolled.transformDirection(Vector3d(0.0, 1.0, 0.0)).asSurfaceVec(),
            rolled.transformDirection(Vector3d(1.0, 0.0, 0.0)).asSurfaceVec())
        assertEquals(1.0, rolled.determinant3x3(), 1e-12)

        val result = project(model, projector = Matrix4d(root).invertAffine().mul(rolled))!!
        val bone = result.bones.single()
        val affine = bone.projectorMatrix()
        assertTrue(abs(Vector3d(affine.m00(), affine.m01(), affine.m02())
            .dot(Vector3d(affine.m10(), affine.m11(), affine.m12()))) > 0.01)
        assertTrue(boneToRef.invertAffine().mul(rolled).equals(affine, 1e-6))
        affine.identity()
        assertFalse(bone.projectorMatrix().equals(affine))
        animate(model, "parent", scale = Vec3.ZERO)
        assertMeshes(result, ModelDecalProjection.rebuild(result, model))
    }

    @Test
    fun `rebuild ignores material UV and accepts the receiver selected by the host`() {
        val original = model(bone("panel", coveringFace()))
        val originalOrigin = original.origin
        val originalTexture = original.textureLocation
        val result = project(original)!!
        val differentDecal = project(original, origin.copy(texture = resource("decal_b")))!!
        assertMeshes(result, differentDecal)
        assertSame(originalOrigin, original.origin)
        assertEquals(originalTexture, original.textureLocation)
        assertTrue(originalOrigin.getBone("panel")!!.mesh!!.polygons.single().vertices.all { it.uv == Vec2.ZERO })

        val reloaded = model(bone("panel", coveringFace(uv = Vec2(0.3f, 0.7f))), textureSize = 128)
        assertNotSame(originalOrigin, reloaded.origin)
        assertMeshes(result, ModelDecalProjection.rebuild(result, reloaded))
        val replacement = model(bone("panel", coveringFace()), index = otherId)
        val rebuilt = ModelDecalProjection.rebuild(result, replacement)
        assertMeshes(result, rebuilt)
        assertSame(result.origin, rebuilt.origin)
    }

    @Test
    fun `rebuild clips changed geometry with the saved box and skips unbound or missing bones`() {
        val original = model(bone("panel", coveringFace()), bone("removed", coveringFace()))
        val result = project(original, projector = Matrix4d().translation(0.5, 0.0, 0.0))!!
        assertEquals(listOf("panel", "removed"), result.bones.map { it.boneName })
        val changed = model(bone("panel", coveringFace(zOffset = 0.25)), bone("other", coveringFace()))
        val rebuilt = ModelDecalProjection.rebuild(result, changed)
        assertEquals(listOf("panel", "removed"), rebuilt.bones.map { it.boneName })
        val (panel, removed) = rebuilt.bones
        assertNull(removed.mesh)
        val originalPanel = result.bones.first().mesh!!
        assertEquals(originalPanel.vertices.map { it.copy(positionB = it.positionB.add(0.0, 0.0, 0.25)) }, panel.mesh!!.vertices)

        val outOfRange = model(bone("panel", coveringFace(zOffset = 2.0)), bone("other", coveringFace()))
        val invisible = ModelDecalProjection.rebuild(rebuilt, outOfRange)
        assertTrue(invisible.bones.all { it.mesh == null })
        val restored = model(bone("panel", coveringFace()), bone("removed", coveringFace()))
        assertMeshes(result, ModelDecalProjection.rebuild(invisible, restored))
    }

    @Test
    fun `project at an earlier hit keeps its local anchor and clips current geometry`() {
        val original = model(bone("panel", coveringFace()))
        val hit = ModelSurfaceQuery.raycast(original, z, z.scale(-1.0))!!
        val changed = model(bone("panel", coveringFace(zOffset = 0.25)))
        val projected = ModelDecalProjection.projectAtHit(origin, changed, hit)!!
        val panel = projected.bones.single()
        assertVector(hit.positionB, transform(panel.projectorMatrix(), Vec3.ZERO))
        for (vertex in panel.mesh!!.vertices) assertEquals(0.25, vertex.positionB.z, 1e-12)
        val missingBone = model(bone("other", coveringFace()))
        assertNull(ModelDecalProjection.projectAtHit(origin, missingBone, hit))
        val wrongId = model(bone("panel", coveringFace()), index = otherId)
        assertNull(ModelDecalProjection.projectAtHit(origin, wrongId, hit))
    }

    @Test
    fun `invalid sizes thresholds and projector transforms fail at the API boundary`() {
        assertThrows(IllegalArgumentException::class.java) { origin.copy(width = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { origin.copy(height = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { origin.copy(depth = Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { origin.copy(minFacingCos = 1.01) }
        val model = model()
        assertThrows(IllegalArgumentException::class.java) { project(model, projector = Matrix4d().scale(1.0, 1.0, 0.0)) }
        assertThrows(IllegalArgumentException::class.java) { project(model, projector = Matrix4d().perspective(1.0, 1.0, 0.1, 10.0)) }
    }

    private fun resource(path: String) = ResourceLocation.fromNamespaceAndPath("spark_core", path)

    private fun model(vararg bones: OBone, index: ModelIndex = id, textureSize: Int = 64): ModelInstance {
        OModel.ORIGINS[index] = OModel(textureSize, textureSize, bones.associateByTo(linkedMapOf()) { it.name })
        return ModelInstance(StubAnimatable(), index)
    }

    private fun bone(name: String, polygon: OMeshPolygon? = null, parent: String? = null) =
        OBone(name, parent, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), emptyList(), polygon?.let { OMesh(true, 64, 64, listOf(it)) })

    private fun coveringFace(zPerX: Double = 0.0, zOffset: Double = 0.0, uv: Vec2 = Vec2.ZERO) = face(
        Vec3(-4.0, -4.0, -4.0 * zPerX + zOffset), Vec3(4.0, -4.0, 4.0 * zPerX + zOffset), Vec3(0.0, 5.0, zOffset), uv = uv
    )

    private fun face(a: Vec3, b: Vec3, c: Vec3, normals: List<Vec3> = listOf(z, z, z), uv: Vec2 = Vec2.ZERO) =
        OMeshPolygon(listOf(a, b, c).zip(normals) { p, n -> OMeshVertex(p, n, uv) })

    private fun project(model: ModelInstance, origin: ODecal = this.origin, projector: Matrix4d = Matrix4d(),
                        excluded: Set<String> = emptySet(), included: Set<String>? = null) =
        ModelDecalProjection.project(origin, model, projector, excludedBones = excluded, includedBones = included)

    private fun animate(model: ModelInstance, bone: String, position: Vec3 = Vec3.ZERO, rotation: Vec3 = Vec3.ZERO,
                        scale: Vec3 = Vec3(1.0, 1.0, 1.0)) {
        model.pose.getBonePose(bone).apply {
            updateInternal(KeyAnimData(position, rotation, scale))
            setChanged()
        }
    }

    private fun transform(matrix: Matrix4dc, v: Vec3) = matrix.transformPosition(Vector3d(v.x, v.y, v.z)).asSurfaceVec()

    private fun indexedArea(fragment: DecalMesh) = fragment.triangleIndices.chunked(3).sumOf { triangle ->
        val (a, b, c) = triangle.map { fragment.vertices[it].positionB }
        val area = b.subtract(a).cross(c.subtract(a)).length() * 0.5
        assertTrue(area.isFinite() && area > 0.0)
        area
    }

    private fun assertMeshes(expected: ModelDecal, actual: ModelDecal) {
        assertEquals(expected.bones.map { it.boneName }, actual.bones.map { it.boneName })
        for ((a, b) in expected.bones.zip(actual.bones)) {
            assertEquals(a.mesh!!.triangleIndices, b.mesh!!.triangleIndices)
            assertEquals(a.mesh.vertices, b.mesh.vertices)
        }
    }

    private fun assertVector(expected: Vec3, actual: Vec3) =
        assertTrue(expected.distanceTo(actual) < 1e-6, "expected $expected but got $actual")
}
