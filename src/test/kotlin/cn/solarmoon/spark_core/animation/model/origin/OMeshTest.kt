package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.pack.diagnostic.PackContentException
import cn.solarmoon.spark_core.pack.graph.SparkPackMetaInfo
import cn.solarmoon.spark_core.pack.graph.SparkPackage
import cn.solarmoon.spark_core.pack.modules.ModelModule
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.serialization.JsonOps
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OMeshTest {
    private val id = ModelIndex("part", ResourceLocation.fromNamespaceAndPath("test", "meshy"))
    private val empty = Component.empty()
    private val pack = SparkPackage(SparkPackMetaInfo(id.location, "1.0", empty, empty, empty, emptyList()), linkedMapOf())

    // 面积比 2:1 的折角。两个位置通过不同的 UV 索引跨过接缝，三角形用首点补齐。
    private val fold = """
        "normalized_uvs":false,
        "positions":[[0,0,0],[-8,0,0],[0,8,0],[0,0,4]],
        "normals":[[0,1,0]],
        "uvs":[[8,28],[20,28],[20,20],[32,40]],
        "polys":[[[0,0,0],[1,0,1],[2,0,2],[0,0,0]],[[0,0,1],[3,0,3],[1,0,2],[0,0,1]]]
    """.trimIndent()

    @AfterEach
    fun removeOrigin() { OModel.ORIGINS.remove(id) }

    private fun load(fields: String, width: Int = 64): OMesh {
        val content = """{"minecraft:geometry":[{"description":{"texture_width":$width,"texture_height":32},
            "bones":[{"name":"panel","poly_mesh":{$fields}}]}]}""".toByteArray()
        ModelModule().read(id.location.namespace, listOf(id.type), "meshy.json", content, pack, false, true)
        return OModel.ORIGINS.getValue(id).bones.getValue("panel").mesh!!
    }

    @Test
    fun `pixel and normalized UVs agree on a nonsquare atlas including seams and tiling`() {
        val pixel = load(fold)
        val normalized = load(fold.replace("false", "true").replace(
            "[8,28],[20,28],[20,20],[32,40]", "[0.125,0.875],[0.3125,0.875],[0.3125,0.625],[0.5,1.25]"))
        for (mesh in listOf(pixel, normalized)) {
            val a = mesh.polygons[0].vertices[0]
            val b = mesh.polygons[1].vertices[0]
            assertEquals(0.125f, a.uv.x)
            assertEquals(0.125f, a.uv.y)
            assertEquals(0.3125f, b.uv.x)
            assertEquals(-0.25f, mesh.polygons[1].vertices[1].uv.y)
            assertEquals(a.position, b.position)
            assertEquals(a.normal, b.normal)
            assertTrue(a.normal.distanceTo(Vec3(0.0, 1.0, 2.0).normalize()) < 1e-7)
            assertEquals(6, mesh.vertexCount)
            assertTrue(mesh.polygons.all { it.isTriangle })
        }
    }

    @Test
    fun `mesh rotation uses final positions and lines do not create quads`() {
        val mesh = load(""""positions":[[0,0,0],[0,8,0],[0,0,8]],"uvs":[[0,0]],"normals":[[0,0,1]],
            "polys":[[[0,0,0],[1,0,0],[0,0,0],[0,0,0]],[[0,0,0],[1,0,0],[2,0,0],[0,0,0]]]""")
        assertEquals(1, mesh.polygonCount)
        assertTrue(mesh.polygons.single().vertices.all { it.normal.x == 1.0 })
        val output = RecordingBuffer()
        mesh.renderVertexes(Matrix4f(), Matrix3f(), output, 0, 0, -1, 1f)
        assertEquals(4, output.normals.size)
    }

    @Test
    fun `file normals can be split by corner or selected explicitly and flat uses face normals`() {
        val split = load(fold.replace("[[0,1,0]]", "[[-1,0,0],[0,1,0]]").replace("[0,0,1]", "[0,1,1]"))
        assertEquals(1.0, split.polygons[0].vertices[0].normal.x)
        assertEquals(1.0, split.polygons[1].vertices[0].normal.y)
        assertEquals(1.0, split.polygons[0].vertices[2].normal.x)
        val provided = load("""$fold,"spark_normal_mode":"provided"""")
        assertTrue(provided.polygons.flatMap { it.vertices }.all { it.normal.y == 1.0 })
        val flat = load("""$fold,"spark_normal_mode":"flat"""")
        assertEquals(1.0, flat.polygons[0].vertices[0].normal.z)
        assertEquals(1.0, flat.polygons[1].vertices[0].normal.y)
    }

    @Test
    fun `Blockbench smooth weights neighboring unit face normals equally across UV seams`() {
        val mesh = load("""$fold,"spark_normal_mode":"smooth"""")
        val shared = Vec3(0.0, 1.0, 1.0).normalize()
        for (polygon in mesh.polygons) {
            assertTrue(polygon.vertices[0].normal.distanceTo(shared) < 1e-7)
        }
        assertEquals(1.0, mesh.polygons[0].vertices[2].normal.z)
        assertEquals(1.0, mesh.polygons[1].vertices[1].normal.y)
        assertThrows(PackContentException::class.java) { load("""$fold,"spark_normal_mode":"typo"""") }
    }

    @Test
    fun `ordinary rendering transforms each normal including the repeated quad corner`() {
        val mesh = load(fold)
        val out = RecordingBuffer()
        mesh.renderVertexes(Matrix4f().scaling(2f, 0.5f, 1f), Matrix3f().scaling(0.5f, 2f, 1f), out, 0, 0, -1, 1f)
        val shared = Vec3(0.0, 1.0, 1.0).normalize()
        val front = Vec3(0.0, 0.0, 1.0)
        val expected = listOf(shared, shared, front, front, shared, Vec3(0.0, 1.0, 0.0), shared, shared)
        assertEquals(expected.size, out.normals.size)
        expected.zip(out.normals).forEach { (a, b) -> assertTrue(a.distanceTo(b) < 1e-6, "$a vs $b") }
    }

    @Test
    fun `missing and zero normals or singular matrices never submit NaN`() {
        for (source in listOf(fold.replace("[[0,1,0]]", "[]"), fold.replace("[[0,1,0]]", "[[0,0,0]]"))) {
            val mesh = load("""$source,"spark_normal_mode":"provided"""")
            assertTrue(mesh.polygons.all { p -> p.vertices.all { it.normal == p.faceNormal } })
            val out = RecordingBuffer()
            mesh.renderVertexes(Matrix4f(), Matrix3f().zero().invert(), out, 0, 0, -1, 1f)
            assertTrue(out.normals.all { it.lengthSqr() == 1.0 })
        }
    }

    @Test
    fun `invalid mesh reports source coordinates`() {
        for (bad in listOf("[2,0,9]", "[2,0]", "[-1,0,2]", "[2,7,2]")) {
            val ex = assertThrows(PackContentException::class.java) { load(fold.replace("[2,0,2]", bad)) }
            assertTrue(ex.userMessage.string.contains("test:meshy, bone panel, poly_mesh face 0, corner 2"), ex.message)
        }
        assertThrows(PackContentException::class.java) { load(fold, 0) }
        assertThrows(PackContentException::class.java) { load(fold.replace("[8,28]", "[8,1e1000]")) }
        assertThrows(PackContentException::class.java) { load(fold.replace("[0,8,0]", "[0,8]")) }
    }

    @Test
    fun `unindexed triangle and quad lists use the same corner convention`() {
        for ((mode, count) in mapOf("tri_list" to 3, "quad_list" to 4)) {
            val positions = listOf("[0,0,0]", "[-8,0,0]", "[-8,8,0]", "[0,8,0]").take(count).joinToString()
            val uvs = List(count) { "[0.25,0.75]" }.joinToString()
            val mesh = load(""""positions":[$positions],"uvs":[$uvs],"polys":"$mode"""")
            assertEquals(count, mesh.polygons.single().vertexCount)
            assertEquals(0.25f, mesh.polygons.single().vertices[0].uv.y)
        }
    }

    @Test
    fun `quad list padding compares the complete corner`() {
        val fields = """"positions":[[0,0,0],[-8,0,0],[-8,8,0],[0,0,0]],
            "uvs":[[0,0],[1,0],[1,1],[0,0]],"polys":"quad_list""""
        assertTrue(load(fields).polygons.single().isTriangle)
        assertTrue(load(fields.replace("[1,1],[0,0]", "[1,1],[0,1]")).polygons.single().isQuad)
    }

    @Test
    fun `JSON and binary round trips keep baked attributes and triangles`() {
        val mesh = load(fold)
        val encoded = OMesh.CODEC.encodeStart(JsonOps.INSTANCE, mesh).orThrow
        val decoded = OMesh.CODEC.parse(JsonOps.INSTANCE, encoded).orThrow
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try {
            OMesh.STREAM_CODEC.encode(buffer, mesh)
            val synced = OMesh.STREAM_CODEC.decode(buffer)
            for (copy in listOf(decoded, synced)) {
                assertEquals(mesh.polygonCount, copy.polygonCount)
                mesh.polygons.zip(copy.polygons).forEach { (a, b) ->
                    assertEquals(a.vertexCount, b.vertexCount)
                    a.vertices.zip(b.vertices).forEach { (x, y) ->
                        assertArrayEquals(x.toFloatArray(), y.toFloatArray(), 1e-6f)
                    }
                }
            }
        } finally {
            buffer.release()
        }
    }

    private class RecordingBuffer : VertexConsumer {
        val normals = mutableListOf<Vec3>()
        override fun addVertex(x: Float, y: Float, z: Float) = this
        override fun setColor(r: Int, g: Int, b: Int, a: Int) = this
        override fun setUv(u: Float, v: Float) = this
        override fun setUv1(u: Int, v: Int) = this
        override fun setUv2(u: Int, v: Int) = this
        override fun setNormal(x: Float, y: Float, z: Float) = apply {
            normals.add(Vec3(x.toDouble(), y.toDouble(), z.toDouble()))
        }
    }
}
