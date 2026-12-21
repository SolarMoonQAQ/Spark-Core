package cn.solarmoon.spark_core.compat.sodium

import cn.solarmoon.spark_core.animation.model.origin.FaceCulling
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OCube
import cn.solarmoon.spark_core.animation.renderer.emit
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.util.FastColor
import net.neoforged.fml.ModList
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.lwjgl.system.MemoryStack

/** 复用普通路径的顶点变换、面剔除与法线，按完整 QUADS 提交标准实体顶点。 */
object SodiumCompat {
    var IS_LOADED = false
    private var writer: VertexWriter? = null
    private var hasSodium = false
    private const val BATCH_SIZE = 256

    fun init() {
        val modList = ModList.get()
        hasSodium = modList.isLoaded("sodium")
        writer = when {
            hasSodium -> SodiumVertexWriter
            modList.isLoaded("embeddium") -> EmbeddiumVertexWriter
            else -> null
        }
        IS_LOADED = writer != null
    }

    fun renderBone(
        bone: OBone,
        transform: Matrix4f,
        normalMatrix: Matrix3f,
        consumer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean = batch(consumer) { out, culling ->
        bone.emit(transform, normalMatrix, out, light, overlay, color, false, culling)
    }

    fun renderCube(
        cube: OCube,
        poseStack: PoseStack,
        consumer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean = batch(consumer) { out, culling ->
        val pose = poseStack.last()
        cube.emit(pose.pose(), pose.normal(), out, light, overlay, color, false, culling)
    }

    private inline fun batch(consumer: VertexConsumer, emit: (VertexConsumer, FaceCulling?) -> Unit): Boolean {
        val w = writer ?: return false
        val culling = FaceCulling.current(consumer)
        // 光影可能修改投影或抖动采样点，保留所有带 UV 的面，交给 Iris 注册的转换器补齐属性。
        if (culling == null && (!hasSodium || !SodiumVertexWriter.supportsExtendedEntity(consumer))) return false
        val target = w.getWriter(consumer) ?: return false
        MemoryStack.stackPush().use { stack ->
            val out = Batch(consumer, w, target, stack)
            emit(out, culling)
            out.flush()
        }
        return true
    }

    internal class Batch(
        consumer: VertexConsumer,
        private val writer: VertexWriter,
        private val target: Any,
        private val stack: MemoryStack
    ) : VertexConsumer by consumer {
        private val start = stack.nmalloc(4, BATCH_SIZE * writer.stride)
        private var count = 0

        override fun addVertex(
            x: Float, y: Float, z: Float, color: Int, u: Float, v: Float,
            overlay: Int, light: Int, normalX: Float, normalY: Float, normalZ: Float
        ) {
            // VertexConsumer 接收 ARGB，EntityVertex.write 直接写入内存中的 RGBA 字节。
            writer.emitVertex(start + count * writer.stride, x, y, z, FastColor.ABGR32.fromArgb32(color),
                u, v, overlay, light, writer.packNormal(normalX, normalY, normalZ))
            if (++count == BATCH_SIZE) flush()
        }

        fun flush() {
            if (count == 0) return
            writer.push(target, stack, start, count)
            count = 0
        }
    }
}
