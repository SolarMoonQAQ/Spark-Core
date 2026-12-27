package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.anim.StubAnimatable
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.*
import cn.solarmoon.spark_core.animation.renderer.decal.DecalSprites
import cn.solarmoon.spark_core.animation.renderer.decal.ModelDecalRenderer
import cn.solarmoon.spark_core.animation.renderer.render
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ResourceMetadata
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class ModelDecalRuntimeTest {
    private val index = ModelIndex("test", texture("decal_runtime"))
    private val a = ODecal(texture("decal_a"), 1.0, 1.0, 1.0, colorRgba = 0xFF402080.toInt())
    private val b = a.copy(texture = texture("decal_b"))

    @AfterEach
    fun removeOrigin() { OModel.ORIGINS.remove(index) }

    @Test
    fun `instances isolate their tables and removal does not reorder surviving entries`() {
        val model = install(bone("panel", plate(-1.0, 1.0)))
        val other = ModelInstance(StubAnimatable(), index)
        val ids = List(3) { UUID.randomUUID() }
        val decals = listOf(project(model, a), project(model, b), project(model, a))
        for (i in ids.indices) assertSame(decals[i], model.addDecal(ids[i], decals[i]))
        assertNull(other.getDecal(ids[0]))
        assertSame(decals[1], model.addDecal(ids[1], decals[2]))
        assertEquals(decals, model.decalValues(model.origin)!!.toList())
        assertSame(decals[1], model.removeDecal(ids[1]))
        assertEquals(listOf(decals[0], decals[2]), model.decalValues(model.origin)!!.toList())
        assertSame(decals[1], model.addDecal(ids[1], decals[1]))
        assertEquals(listOf(decals[0], decals[2], decals[1]), model.decalValues(model.origin)!!.toList())
        other.addDecal(ids[0], decals[0])
        model.clearDecals()
        assertNull(model.decalValues(model.origin))
        assertSame(decals[0], other.getDecal(ids[0]))
    }

    @Test
    fun `resource identity invalidates meshes once while missing bones retain their bindings`() {
        val model = install(bone("panel", plate(-1.0, 1.0)))
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val original = model.addDecal(first, project(model, a))
        model.addDecal(second, project(model, b))
        assertSame(original, model.getDecal(first))

        OModel.ORIGINS.remove(index)
        val unloaded = model.getDecal(first)!!
        assertNull(unloaded.bones.single().mesh)
        assertSame(unloaded, model.getDecal(first))

        install(bone("other", plate(-1.0, 1.0, 0.2)))
        val missing = model.getDecal(first)!!
        assertEquals("panel", missing.bones.single().boneName)
        assertNull(missing.bones.single().mesh)
        assertSame(missing, model.getDecal(first))

        install(bone("panel", plate(-1.0, 1.0, 0.2)))
        val rebuilt = model.getDecal(first)!!
        assertNotSame(original, rebuilt)
        assertSame(rebuilt, model.getDecal(first))
        assertEquals(listOf(rebuilt, model.getDecal(second)), model.decalValues(model.origin)!!.toList())
        assertTrue(rebuilt.bones.single().mesh!!.vertices.all { it.positionB.z == 0.2 })
    }

    @Test
    fun `renderer shares root and animated pose and preserves A B A while filtering bones`() {
        val model = install(bone("left", plate(-1.0, 0.0)), bone("right", plate(0.0, 1.0)))
        val original = model.addDecal(UUID.randomUUID(), project(model, a))
        model.addDecal(UUID.randomUUID(), project(model, b))
        model.addDecal(UUID.randomUUID(), project(model, a))
        val root = PoseStack().also { it.translate(10.0, 20.0, 30.0) }
        val left = model.origin.getBone("left")!!
        model.pose.getBonePose("left").apply {
            updateInternal(KeyAnimData(Vec3(0.0, 2.0, 1.0), Vec3.ZERO, Vec3(1.0, 1.0, 1.0)))
            setChanged()
        }
        val submitted = mutableListOf<RenderType>()
        val decals = Vertices()
        val buffers = MultiBufferSource { type -> submitted.add(type); decals }
        ModelDecalRenderer.render(model, root, buffers, 12, 34, -1, 1f, listOf(left))
        assertEquals(3, submitted.size)
        assertSame(submitted[0], submitted[2])
        assertNotSame(submitted[0], submitted[1])
        assertTrue(submitted.all { it.mode() == VertexFormat.Mode.TRIANGLES && !it.sortOnUpload() && !it.affectsCrumbling() })
        assertEquals(original.bones.first().mesh!!.triangleIndices.size * 3, decals.points.size)
        assertTrue(decals.points.all { it.x <= 10 && it.y in 21.5..22.5 && it.z == 31.0 })
        assertEquals(listOf(255, 64, 32, 128), decals.firstColor)

        val base = Vertices()
        left.render(model.pose, root, base, 12, 34, -1, 1f, skipAcceleration = true)
        assertTrue(base.points.isNotEmpty() && base.points.all { it.z == 31.0 })
        assertEquals(30f, root.last().pose().m32())

        model.pose.getBonePose("left").apply {
            updateInternal(KeyAnimData(Vec3.ZERO, Vec3.ZERO, Vec3.ZERO))
            setChanged()
        }
        submitted.clear()
        ModelDecalRenderer.render(model, root, buffers, 12, 34, -1, 1f, listOf(left))
        assertTrue(submitted.isEmpty())
    }

    @Test
    fun `sprites share a segment and restitching changes UV without rebuilding the decal`() {
        val model = install(bone("panel", plate(-1.0, 1.0)))
        val id = UUID.randomUUID()
        val spriteName = texture("decals/armor/decal_a")
        val file = texture("textures/decals/armor/decal_a.png")
        val first = model.addDecal(id, project(model, a.copy(texture = file)))
        val other = a.copy(texture = texture("standalone"))
        for (definition in listOf(b, other, a.copy(texture = spriteName))) model.addDecal(UUID.randomUUID(), project(model, definition))
        val original = first.bones.single().mesh!!
        val atlas = DecalSprites.ATLAS
        val root = PoseStack()
        val submitted = mutableListOf<RenderType>()
        val vertices = Vertices()
        val buffers = MultiBufferSource { type -> submitted.add(type); vertices }
        val image = SpriteContents(spriteName, FrameSize(8, 16), NativeImage(8, 16, true), ResourceMetadata.EMPTY)
        fun sprite(x: Int, y: Int) = object : TextureAtlasSprite(atlas, image, 32, 32, x, y) {}
        try {
            DecalSprites.replaceAtlas(atlas, mapOf(spriteName to sprite(0, 0), b.texture to sprite(16, 0)))
            assertSame(DecalSprites.region(spriteName), DecalSprites.region(file))
            val segments = mutableListOf<Int>()
            ModelDecalRenderer.forEachMesh(model, model.decalValues(model.origin)!!, root.last(), -1, 1f, null) {
                _, _, segment, _, _, _, _ -> segments.add(segment)
            }
            assertEquals(listOf(0, 0, 1, 2), segments)
            ModelDecalRenderer.render(model, root, buffers, 0, 0, -1, 1f)
            assertSame(submitted[0], submitted[1])
            assertNotSame(submitted[1], submitted[2])
            assertSame(submitted[0], submitted[3])
            val size = original.triangleIndices.size
            assertTrue(vertices.uv.take(size).all { it.x > 0 && it.x < .25f && it.y > 0 && it.y < .5f })
            assertTrue(vertices.uv.drop(size).take(size).all { it.x > .5f && it.x < .75f })
            assertTrue(vertices.uv.drop(2 * size).take(size).any { it.x == 1f })

            val region = DecalSprites.region(file)
            DecalSprites.replaceAtlas(atlas, mapOf(spriteName to sprite(24, 16)))
            assertNotSame(region, DecalSprites.region(file))
            assertSame(DecalSprites.region(spriteName), DecalSprites.region(file))
            assertSame(original, model.getDecal(id)!!.bones.single().mesh)
            assertEquals(atlas, DecalSprites.texture(file))
            assertEquals(b.texture, DecalSprites.texture(b.texture))
            vertices.uv.clear()
            ModelDecalRenderer.render(model, root, buffers, 0, 0, -1, 1f)
            assertTrue(vertices.uv.take(size).all { it.x > .75f && it.x < 1 && it.y > .5f && it.y < 1 })
            DecalSprites.replaceAtlas(atlas, emptyMap())
            assertEquals(file, DecalSprites.texture(file))
            assertNull(DecalSprites.region(spriteName))
        } finally {
            DecalSprites.replaceAtlas(atlas, emptyMap())
            image.close()
        }
    }

    @Test
    fun `ordinary mesh submits independent fans for triangle quad and pentagon`() {
        val faces = listOf(
            face(-4.0, 0.0, -3.0, 0.0, -4.0, 1.0),
            plate(-2.0, 0.0),
            face(1.0, 0.0, 2.0, 0.0, 3.0, 1.0, 2.0, 2.0, 1.0, 1.0)
        )
        val panel = bone("panel", *faces.toTypedArray())
        val model = install(panel)
        val vertices = Vertices()
        panel.render(model.pose, PoseStack(), vertices, 0, 0, -1, 1f, skipAcceleration = true)
        val expected = faces.flatMap { polygon ->
            val p = polygon.vertices.map { it.position }
            (1 until p.lastIndex).flatMap { listOf(p[0], p[it], p[it + 1], p[it + 1]) }
        }
        assertEquals(24, vertices.points.size)
        assertEquals(expected, vertices.points)
    }

    private fun install(vararg bones: OBone): ModelInstance {
        OModel.ORIGINS[index] = OModel(16, 16, bones.associateByTo(linkedMapOf()) { it.name })
        return ModelInstance(StubAnimatable(), index)
    }

    private fun project(model: ModelInstance, definition: ODecal) =
        ModelDecalProjection.project(definition, model, Matrix4d())!!

    private fun bone(name: String, vararg faces: OMeshPolygon) =
        OBone(name, null, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), emptyList(), OMesh(true, 16, 16, faces.asList()))

    private fun plate(left: Double, right: Double, z: Double = 0.0) =
        face(left, -1.0, right, -1.0, right, 1.0, left, 1.0, z = z)

    private fun face(vararg xy: Double, z: Double = 0.0) = OMeshPolygon(xy.toList().chunked(2).map { (x, y) ->
        OMeshVertex(Vec3(x, y, z), Vec3(0.0, 0.0, 1.0), Vec2.ZERO)
    })

    private fun texture(path: String) = ResourceLocation.fromNamespaceAndPath("spark_core", path)

    /** 记录普通 VertexConsumer 的正式顶点提交，不初始化图形设备。 */
    private class Vertices : VertexConsumer {
        val points = mutableListOf<Vec3>()
        var firstColor: List<Int>? = null
        override fun addVertex(x: Float, y: Float, z: Float) = apply { points.add(Vec3(x.toDouble(), y.toDouble(), z.toDouble())) }
        override fun setColor(r: Int, g: Int, b: Int, a: Int) = apply { if (firstColor == null) firstColor = listOf(r, g, b, a) }
        val uv = mutableListOf<Vec2>()
        override fun setUv(u: Float, v: Float) = apply { uv.add(Vec2(u, v)) }
        override fun setUv1(u: Int, v: Int) = this
        override fun setUv2(u: Int, v: Int) = this
        override fun setNormal(x: Float, y: Float, z: Float) = this
    }
}
