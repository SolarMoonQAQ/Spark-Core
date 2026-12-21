package cn.solarmoon.spark_core.compat.sodium

import cn.solarmoon.spark_core.animation.model.origin.EntityBuffer
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter
import net.caffeinemc.mods.sodium.api.vertex.format.common.EntityVertex
import net.caffeinemc.mods.sodium.api.vertex.serializer.VertexSerializerRegistry
import net.neoforged.fml.ModList
import org.lwjgl.system.MemoryStack

/**
 * Sodium 顶点写入实现 —— 使用 EntityVertex.FORMAT 格式
 */
object SodiumVertexWriter : VertexWriter {

    override val stride: Int = EntityVertex.STRIDE

    // Iris 是可选依赖。按格式对象和实际注册的转换器确认支持，不能单凭字节数猜布局。
    private val irisEntity: VertexFormat? by lazy {
        if (!ModList.get().isLoaded("iris")) return@lazy null
        try {
            val entity = Class.forName("net.irisshaders.iris.vertices.IrisVertexFormats")
                .getField("ENTITY").get(null) as VertexFormat
            val converter = Class.forName("net.irisshaders.iris.vertices.sodium.ModelToEntityVertexSerializer")
            entity.takeIf { converter.isInstance(VertexSerializerRegistry.instance().get(EntityVertex.FORMAT, it)) }
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            // 未注册转换器且 Sodium 无法为这个目标格式生成转换器。
            null
        }
    }

    fun supportsExtendedEntity(consumer: VertexConsumer): Boolean =
        consumer is BufferBuilder && RenderSystem.isOnRenderThread() &&
            (consumer as? EntityBuffer)?.sparkRenderType?.mode() == VertexFormat.Mode.QUADS &&
            consumer.format === irisEntity

    override fun emitVertex(
        ptr: Long,
        x: Float, y: Float, z: Float,
        color: Int,
        u: Float, v: Float,
        overlay: Int,
        light: Int,
        normal: Int
    ) {
        EntityVertex.write(ptr, x, y, z, color, u, v, overlay, light, normal)
    }

    override fun getWriter(consumer: VertexConsumer): Any? {
        return VertexBufferWriter.tryOf(consumer)
    }

    override fun push(writer: Any, stack: MemoryStack, ptr: Long, count: Int) {
        (writer as VertexBufferWriter).push(stack, ptr, count, EntityVertex.FORMAT)
    }
}
