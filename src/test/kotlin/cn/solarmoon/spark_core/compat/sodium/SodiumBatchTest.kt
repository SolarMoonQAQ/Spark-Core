package cn.solarmoon.spark_core.compat.sodium

import cn.solarmoon.spark_core.animation.model.origin.*
import cn.solarmoon.spark_core.animation.renderer.emit
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.lwjgl.system.MemoryStack
import java.lang.reflect.Proxy

class SodiumBatchTest {
    private class Recorder : VertexWriter {
        override val stride = 36
        val counts = mutableListOf<Int>()
        val vertices = mutableListOf<Vec3>()
        val normals = mutableListOf<Int>()
        val addresses = mutableListOf<Long>()
        override fun getWriter(consumer: VertexConsumer) = this
        override fun emitVertex(
            ptr: Long, x: Float, y: Float, z: Float, color: Int, u: Float, v: Float,
            overlay: Int, light: Int, normal: Int
        ) {
            assertEquals(0x80442211.toInt(), color)
            assertEquals(0x00123456, overlay)
            assertEquals(0x00F000F0, light)
            vertices.add(Vec3(x.toDouble(), y.toDouble(), z.toDouble()))
            normals.add(normal)
            addresses.add(ptr)
        }

        override fun push(writer: Any, stack: MemoryStack, ptr: Long, count: Int) {
            assertSame(this, writer)
            assertEquals(count, addresses.size)
            for (i in addresses.indices) assertEquals(ptr + i * stride, addresses[i])
            counts.add(count)
            addresses.clear()
        }
    }

    @Test
    fun cubeAndMeshKeepTranslationRotationColorAndQuadBoundariesAcrossBatches() {
        val consumer = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(VertexConsumer::class.java)) { _, m, _ ->
            error("Unexpected delegated call: ${m.name}")
        } as VertexConsumer
        val writer = Recorder()
        val cube = OCube(Vec3.ZERO, Vec3(1.0, 1.0, 1.0), Vec3.ZERO, Vec3.ZERO, 0.0,
            OUVUnion(Vec2.ZERO, null), false, 16, 16)
        val triangle = OMeshPolygon(listOf(Vec3.ZERO, Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0))
            .map { OMeshVertex(it, Vec3(0.0, 0.0, 1.0), Vec2.ZERO) })
        val bone = OBone("test", null, Vec3.ZERO, Vec3.ZERO, linkedMapOf(), List(11) { cube },
            OMesh(true, 16, 16, listOf(triangle)))
        val model = Matrix4f().translation(7f, 8f, 9f).rotateY((Math.PI / 2).toFloat())
        MemoryStack.stackPush().use { stack ->
            val batch = SodiumCompat.Batch(consumer, writer, writer, stack)
            bone.emit(model, Matrix3f(model), batch, 0x00F000F0, 0x00123456, 0x80112244.toInt(), false, null)
            batch.flush()
        }
        assertEquals(listOf(256, 12), writer.counts)
        assertEquals(Vec3(8.0, 9.0, 9.0), writer.vertices.first())
        assertEquals(127 shl 16, writer.normals.first())
        assertEquals(listOf(Vec3(7.0, 8.0, 9.0), Vec3(7.0, 8.0, 8.0), Vec3(7.0, 9.0, 9.0),
            Vec3(7.0, 9.0, 9.0)), writer.vertices.takeLast(4))
        assertEquals(List(4) { 127 }, writer.normals.takeLast(4))
    }
}
