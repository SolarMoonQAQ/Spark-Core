package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.anim.StubAnimatable
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.*
import cn.solarmoon.spark_core.pack.diagnostic.PackContentException
import cn.solarmoon.spark_core.pack.graph.SparkPackMetaInfo
import cn.solarmoon.spark_core.pack.graph.SparkPackage
import cn.solarmoon.spark_core.pack.modules.ModelModule
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4f
import org.joml.Vector3d
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ModelSurfaceQueryTest {
    private val id = ModelIndex("test", ResourceLocation.fromNamespaceAndPath("spark_core", "surface_query"))

    @AfterEach
    fun clearOrigin() { OModel.ORIGINS.remove(id) }

    @Test
    fun `returns nearest included visible surface and excludes exact names only`() {
        val model = model(
            bone("box", cubes = listOf(cube(origin = Vec3(-1.0, -1.0, 0.0), size = Vec3(3.0, 3.0, 2.0)))),
            bone("panel", parent = "box", cubes = listOf(cube()))
        )
        val from = Vec3(0.25, 0.75, 3.0)
        val to = Vec3(0.25, 0.75, -1.0)
        val view = view(model)
        assertEquals("box", ray(view, from, to)!!.boneName)
        val hit = ray(view, from, to, excluded = setOf("box"))!!
        assertEquals(id, hit.modelIndex)
        assertEquals("panel", hit.boneName)
        assertVector(Vec3(0.25, 0.75, 1.0), hit.positionB)
        assertVector(Vec3(0.0, 0.0, 1.0), hit.geometricNormalB)
        assertEquals(0.5, hit.segmentFraction, 1e-12)
        assertEquals(1.0, hit.barycentric.x + hit.barycentric.y + hit.barycentric.z, 1e-12)
        assertNull(ray(view, Vec3(1.5, 0.5, 3.0), Vec3(1.5, 0.5, -1.0), excluded = setOf("box")))
        assertNull(ray(view(model, included = setOf("box")), from, to, excluded = setOf("box")))
    }

    @Test
    fun `cube uses converted pivot rotation inflate and skips untextured faces`() {
        val cube = cube(inflate = 0.125, pivot = Vec3(1.0, 1.0, 0.0), rotation = Vec3(0.0, 0.8, 0.2),
            uv = faceUv(Direction.SOUTH))
        val view = view(model(bone("panel", cubes = listOf(cube))))
        val transform = Matrix4d(cube.buildLocalTransformMatrix())
        val hit = ray(view, move(transform, Vec3(0.3, 0.8, 3.0)), move(transform, Vec3(0.3, 0.8, -1.0)))!!
        assertVector(move(transform, Vec3(0.3, 0.8, 1.125)), hit.positionB)
        assertEquals((3.0 - 1.125) / 4.0, hit.segmentFraction, 1e-6)
        assertNull(ray(view, move(transform, Vec3(0.3, 0.8, -1.0)), move(transform, Vec3(0.3, 0.8, 3.0))))
    }

    @Test
    fun `raycast and decal projection skip zero UV faces but keep faces at texture origin`() {
        val uv = OUVUnion(null, mapOf(
            Direction.SOUTH to OUVUnion.FaceUV(Vec2.ZERO, Vec2(16f, 16f)),
            Direction.NORTH to OUVUnion.FaceUV(Vec2.ZERO, Vec2.ZERO)
        ))
        val model = model(bone("panel", cubes = listOf(cube(uv = uv))))
        val front = Vec3(0.25, 0.75, 2.0)
        val back = Vec3(0.25, 0.75, -1.0)
        val hit = ModelSurfaceQuery.raycast(model, front, back)!!
        assertVector(Vec3(0.25, 0.75, 1.0), hit.positionB)
        assertNull(ModelSurfaceQuery.raycast(model, back, front))

        val decal = ODecal(id.location, 0.5, 0.5, 0.5)
        assertNotNull(ModelDecalProjection.project(decal, model, Matrix4d().translation(0.5, 0.5, 1.0)))
        val reverseProjector = Matrix4d().translation(0.5, 0.5, 0.0).rotateY(Math.PI)
        assertNull(ModelDecalProjection.project(decal, model, reverseProjector))
    }

    @Test
    fun `negative span hits near faces while flat spans keep both sides`() {
        val size = Vec3(1.0, 1.0, -0.252)
        val negative = view(model(bone("panel", cubes = listOf(cube(size = size)))))
        val centre = size.scale(0.5)
        for (direction in Direction.values()) {
            val normal = Vec3(direction.stepX.toDouble(), direction.stepY.toDouble(), direction.stepZ.toDouble())
            val halfExtent = (kotlin.math.abs(size.x * normal.x) + kotlin.math.abs(size.y * normal.y) +
                kotlin.math.abs(size.z * normal.z)) * 0.5
            val hit = ray(negative, centre.add(normal.scale(2.0)), centre.subtract(normal.scale(2.0)))!!
            assertVector(centre.add(normal.scale(halfExtent)), hit.positionB)
            assertVector(normal, hit.geometricNormalB)
        }
        val flat = view(model(bone("panel", cubes = listOf(cube(size = Vec3(1.0, 1.0, 0.0))))))
        for (sign in listOf(1.0, -1.0)) {
            val hit = ray(flat, Vec3(0.3, 0.8, sign), Vec3(0.3, 0.8, -sign))!!
            assertVector(Vec3(0.0, 0.0, sign), hit.geometricNormalB)
            assertEquals(0.5, hit.segmentFraction, 1e-12)
        }
    }

    @Test
    fun `mesh uses independent ordered fans and interpolates shading normals`() {
        val triangle = meshFace(0.0, 0.0, 2.0, 0.0, 0.0, 2.0)
        val quad = meshFace(4.0, 0.0, 6.0, 0.0, 6.0, 2.0, 4.0, 2.0)
        val pentagon = meshFace(8.0, 0.0, 10.0, 0.0, 11.0, 1.0, 9.5, 2.0, 8.0, 1.0)
        val origin = model(bone("panel", mesh = OMesh(true, 64, 64, listOf(triangle, quad, pentagon))))
        val view = view(origin)
        val triangles = origin.origin.surfaceGeometry.bones.single().triangles
        assertEquals(listOf(1, 2, 3), triangles.groupBy { it.faceIndex }.values.map { it.size })
        for ((x, faceIndex) in listOf(0.5 to 0, 5.0 to 1, 9.5 to 2)) {
            val hit = ray(view, Vec3(x, 0.5, 1.0), Vec3(x, 0.5, -1.0))!!
            assertEquals(SurfacePrimitiveKind.MESH, hit.primitiveId.kind)
            assertEquals(faceIndex, hit.primitiveId.faceIndex)
            assertVector(Vec3(0.0, 0.0, 1.0), hit.geometricNormalB)
            assertTrue(hit.shadingNormalB.y > 0.0)
        }
        assertNull(ray(view, Vec3(3.0, 0.5, 1.0), Vec3(3.0, 0.5, -1.0)))
        assertFalse(meshFace(0.0, 0.0, 2.0, 0.0, 0.9, 0.5, 2.0, 2.0, 0.0, 2.0).supportsConvexFan())
    }

    @Test
    fun `interpolated parent chain keeps the same hit under reflected nonuniform transforms`() {
        val model = model(bone("parent"), bone("panel", "parent", listOf(cube())))
        val parent = model.pose.getBonePose("parent")
        parent.oLocalTransform = KeyAnimData(scale = Vec3(-1.0, -2.0, -1.0))
        parent.localTransform = KeyAnimData(Vec3(2.0, 1.0, -1.0), Vec3(0.0, 0.7, 0.4), Vec3(-2.0, -1.0, -4.0))
        model.pose.getBonePose("panel").localTransform = KeyAnimData(rotation = Vec3(0.2, 0.1, -0.4))
        val partialTick = 0.6f
        val root = Matrix4d().translation(4.0, -3.0, 7.0).rotateY(0.4).scale(2.0, 1.0, 0.75)
        val bToR = Matrix4d(root).mul(Matrix4d(model.origin.bones.getValue("panel")
            .applyTransformWithParents(model.pose, Matrix4f(), partialTick)))
        val fromB = Vec3(0.25, 0.75, 3.0)
        val toB = Vec3(0.25, 0.75, -1.0)
        val hit = ModelSurfaceQuery.raycast(model, root, move(bToR, fromB), move(bToR, toB), partialTick)!!
        assertEquals(0.5, hit.segmentFraction, 1e-6)
        assertVector(Vec3(0.25, 0.75, 1.0), hit.positionB)
        assertVector(Vec3(0.0, 0.0, 1.0), hit.geometricNormalB)
    }

    @Test
    fun `hidden singular stale and empty receivers are skipped without throwing`() {
        val model = model(bone("parent"), bone("panel", "parent", listOf(cube())))
        val from = Vec3(0.25, 0.75, 3.0)
        val to = Vec3(0.25, 0.75, -1.0)
        val parent = model.pose.getBonePose("parent")
        fun checkSkip(reason: ModelSurfaceContext.SkipReason) {
            val context = ModelSurfaceContext(model, 1f)
            assertNull(ModelSurfaceQuery.raycastInContext(context, from, to, emptySet(), null))
            assertEquals(mapOf("panel" to reason), context.diagnostics())
        }
        parent.localTransform = KeyAnimData(scale = Vec3.ZERO)
        checkSkip(ModelSurfaceContext.SkipReason.HIDDEN_OR_MISSING_POSE)
        parent.localTransform = KeyAnimData(scale = Vec3(1.0, 0.0, 1.0))
        checkSkip(ModelSurfaceContext.SkipReason.NON_INVERTIBLE)
        model(bone("panel", cubes = listOf(cube())))
        checkSkip(ModelSurfaceContext.SkipReason.STALE_POSE)
        assertNull(ray(view(model()), from, to))
    }

    @Test
    fun `independent calls use their own roots and preserve comparable fractions far from world origin`() {
        val model = model(bone("panel", cubes = listOf(cube())))
        val from = Vec3(0.125, 0.75, 3.0)
        val to = Vec3(0.125, 0.75, -1.0)
        val near = ray(view(model), from, to)!!
        val offset = Vec3(20_000_000.0, 0.0, -25_000_000.0)
        val worldRoot = Matrix4d().translation(offset.x, offset.y, offset.z)
        val a = Matrix4d(worldRoot).translate(4.0, 0.0, 0.0)
        assertNull(ModelSurfaceQuery.raycast(model, a, from.add(offset), to.add(offset)))
        val far = ModelSurfaceQuery.raycast(model, worldRoot, from.add(offset), to.add(offset))!!
        val nearer = ModelSurfaceQuery.raycast(model, Matrix4d(worldRoot).translate(0.0, 0.0, 0.5), from.add(offset), to.add(offset))!!
        assertTrue(nearer.segmentFraction < far.segmentFraction)
        assertEquals(near.primitiveId, far.primitiveId)
        assertEquals(near.segmentFraction, far.segmentFraction, 1e-9)
        assertVector(near.positionB, far.positionB)
        assertVector(near.positionR.add(offset), far.positionR)
    }

    @Test
    fun `segment endpoints and shared edges are inclusive with stable tie order`() {
        val model = model(bone("z", cubes = listOf(cube())), bone("a", cubes = listOf(cube())))
        val edge = Vec3(0.5, 0.5, 1.0)
        val outside = Vec3(0.5, 0.5, 2.0)
        val inside = Vec3(0.5, 0.5, 0.5)
        val forward = ModelSurfaceQuery.raycast(model, outside, edge)!!
        assertEquals("a", forward.boneName)
        assertEquals(0, forward.primitiveId.triangleIndex)
        assertEquals(1.0, forward.segmentFraction, 1e-12)
        assertEquals(0.0, ModelSurfaceQuery.raycast(model, edge, inside)!!.segmentFraction, 1e-12)
        assertNull(ModelSurfaceQuery.raycast(model, inside, edge))
        assertNull(ModelSurfaceQuery.raycast(model, edge, edge))
        assertNull(ModelSurfaceQuery.raycast(model, Vec3(0.1, 0.5, 1.0 + 1e-10), Vec3(0.9, 0.5, 1.0 - 1e-10)))
    }

    @Test
    fun `static surface data is cached per model resource`() {
        val original = model(bone("a", cubes = listOf(cube())), bone("b")).origin
        val surface = original.surfaceGeometry
        val replacement = model(bone("b"), bone("a", cubes = listOf(cube()))).origin
        assertSame(surface, original.surfaceGeometry)
        assertNotSame(surface, replacement.surfaceGeometry)
        assertEquals("a", replacement.surfaceGeometry.bones.single().bone.name)
    }

    @Test
    fun `model resource accepts signed spans and reports nonconvex mesh face coordinates`() {
        val pack = SparkPackage(SparkPackMetaInfo(id.location, "1.0", Component.empty(), Component.empty(),
            Component.empty(), emptyList()), mutableMapOf())
        fun read(boneJson: String) {
            val content = """{"minecraft:geometry":[{"description":{"texture_width":64,"texture_height":64},
                "bones":[$boneJson]}]}""".toByteArray()
            ModelModule().read(id.location.namespace, listOf(id.type), "${id.location.path}.json", content,
                pack, isClientSide = false, fromServer = true)
        }

        read("""{"name":"eyes2","cubes":[{"origin":[0,0,0],"size":[16,16,-0.252],"uv":[8,8]}]}""")
        val receiver = view(ModelInstance(StubAnimatable(), id))
        val near = ray(receiver, Vec3(-0.25, 0.75, -1.0), Vec3(-0.25, 0.75, 1.0))!!
        assertEquals(-0.252 / 16, near.positionB.z, 1e-6)
        assertVector(Vec3(0.0, 0.0, -1.0), near.geometricNormalB)

        val bad = assertThrows(PackContentException::class.java) {
            read("""{"name":"panel","poly_mesh":{
                "positions":[[0,0,0],[2,0,0],[0.9,0.5,0],[2,2,0],[0,2,0]],
                "normals":[[0,0,1]],"uvs":[[0,0]],"polys":[[[0,0,0],[1,0,0],[2,0,0],[3,0,0],[4,0,0]]]}}""")
        }
        assertTrue(bad.userMessage.string.contains(id.location.toString()))
        assertTrue(bad.userMessage.string.contains("bone panel, poly_mesh face 0"))
    }

    private fun model(vararg bones: OBone): ModelInstance {
        OModel.ORIGINS[id] = OModel(64, 64, bones.associateByTo(linkedMapOf()) { it.name })
        return ModelInstance(StubAnimatable(), id)
    }

    private fun bone(name: String, parent: String? = null, cubes: List<OCube> = emptyList(), mesh: OMesh? = null) =
        OBone(name, parent, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), cubes, mesh)

    private fun cube(origin: Vec3 = Vec3.ZERO, size: Vec3 = Vec3(1.0, 1.0, 1.0), inflate: Double = 0.0,
                     pivot: Vec3 = Vec3.ZERO, rotation: Vec3 = Vec3.ZERO, uv: OUVUnion = faceUv(*Direction.values())) =
        OCube(origin, size, pivot, rotation, inflate, uv, false, 64, 64)

    private fun faceUv(vararg directions: Direction) =
        OUVUnion(null, directions.associateWith { OUVUnion.FaceUV(Vec2(8f, 8f), Vec2(16f, 16f)) })

    private fun meshFace(vararg coordinates: Double) = OMeshPolygon(coordinates.toList().chunked(2).mapIndexed { i, (x, y) ->
        OMeshVertex(Vec3(x, y, 0.0), if (i == 0) Vec3(0.0, 0.0, 1.0) else Vec3(0.0, 0.6, 0.8), Vec2.ZERO)
    })

    private fun view(model: ModelInstance, included: Set<String>? = null) = model to included

    private fun ray(view: Pair<ModelInstance, Set<String>?>, from: Vec3, to: Vec3, excluded: Set<String> = emptySet()) =
        ModelSurfaceQuery.raycast(view.first, from, to, excludedBones = excluded, includedBones = view.second)

    private fun move(matrix: Matrix4d, v: Vec3) = matrix.transformPosition(Vector3d(v.x, v.y, v.z)).asSurfaceVec()

    private fun assertVector(expected: Vec3, actual: Vec3) =
        assertTrue(expected.distanceTo(actual) < 1e-6, "expected $expected but got $actual")
}
