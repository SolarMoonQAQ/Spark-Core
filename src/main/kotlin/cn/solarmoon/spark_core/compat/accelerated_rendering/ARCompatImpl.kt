package cn.solarmoon.spark_core.compat.accelerated_rendering

import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OCube
import com.github.argon4w.acceleratedrendering.core.CoreBuffers
import com.github.argon4w.acceleratedrendering.core.CoreFeature
import com.github.argon4w.acceleratedrendering.core.buffers.accelerated.AcceleratedBufferSource
import com.github.argon4w.acceleratedrendering.core.buffers.accelerated.builders.VertexConsumerExtension
import com.github.argon4w.acceleratedrendering.core.buffers.accelerated.layers.LayerDrawType
import com.github.argon4w.acceleratedrendering.core.programs.culling.EmptyCullingProgramSelector.EmptyCullingProgramDispatcher
import com.github.argon4w.acceleratedrendering.features.entities.AcceleratedEntityRenderingFeature
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.RenderType
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.GameShuttingDownEvent
import org.joml.Matrix3f
import org.joml.Matrix4f
import java.util.function.Consumer

object ARCompatImpl {

    private var hudBuffer: VertexConsumer? = null
    private val hudSource by lazy(LazyThreadSafetyMode.NONE) {
        val source = AcceleratedBufferSource(CoreBuffers.POS_COLOR.environment)
        NeoForge.EVENT_BUS.addListener(GameShuttingDownEvent::class.java) { _ -> source.delete() }
        source
    }

    /**
     * 客户端渲染线程独占这个批次。只允许回调拿到的缓冲在世界阶段外走整骨骼加速。
     * @param type 双面纯色图层
     * @param draw 向当前缓冲写入骨骼的同步回调
     * @return 条件不满足或批次正在使用时返回 false，回调抛出的异常向上传递
     */
    internal fun tryDrawHudBones(type: RenderType, draw: Consumer<VertexConsumer>): Boolean {
        if (hudBuffer != null || !CoreFeature.isLoaded() || CoreFeature.isRenderingLevel() ||
            !AcceleratedEntityRenderingFeature.isEnabled() ||
            !AcceleratedEntityRenderingFeature.shouldUseAcceleratedPipeline() ||
            !AcceleratedEntityRenderingFeature.shouldAccelerateInGui() ||
            type.format() !== DefaultVertexFormat.POSITION_COLOR || type.mode() != VertexFormat.Mode.QUADS
        ) return false

        val source = hudSource
        if (source.environment !== CoreBuffers.POS_COLOR.environment) return false
        try {
            val buffer = source.getBuffer(type, {}, {}, 0) ?: return false
            if (!buffer.isAccelerated || buffer.cullingProgramDispatcher !== EmptyCullingProgramDispatcher.INSTANCE) return false
            hudBuffer = buffer
            draw.accept(buffer)
            source.prepareBuffers()
            source.drawBuffers(LayerDrawType.ALL)
            return true
        } finally {
            hudBuffer = null
            source.clearBuffers()
        }
    }

    /**
     * Cube级加速渲染 —— 单个cube一个mesh，适用于需要逐个cube渲染的场景
     */
    fun renderCubeWithAR(
        cube: OCube,
        poseStack: PoseStack,
        buffer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean {
        val extension = VertexConsumerExtension.getAccelerated(buffer)
        val pose = poseStack.last()
        if (AcceleratedEntityRenderingFeature.isEnabled()
            && AcceleratedEntityRenderingFeature.shouldUseAcceleratedPipeline()
            && (CoreFeature.isRenderingLevel() || (CoreFeature.isRenderingGui() && AcceleratedEntityRenderingFeature.shouldAccelerateInGui()))
            && extension.isAccelerated
        ) {
            extension.doRender(
                ARCubeRenderer,
                cube,
                pose.pose(),
                pose.normal(),
                light,
                overlay,
                color
            )
            return true
        } else {
            return false
        }
    }

    /**
     * 骨骼级加速渲染 —— 将整个骨骼的cube和mesh合批为单个mesh，一次draw call
     * @param bone 要渲染的骨骼
     * @param transform 骨骼的世界变换矩阵（已包含父骨骼+动画变换）
     * @param normal 骨骼的法线变换矩阵
     */
    fun renderBoneWithAR(
        bone: OBone,
        transform: Matrix4f,
        normal: Matrix3f,
        buffer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean {
        val extension = VertexConsumerExtension.getAccelerated(buffer)
        if (AcceleratedEntityRenderingFeature.isEnabled()
            && AcceleratedEntityRenderingFeature.shouldUseAcceleratedPipeline()
            && (CoreFeature.isRenderingLevel() || buffer === hudBuffer)
            && extension.isAccelerated
        ) {
            extension.doRender(ARBoneRenderer, bone, transform, normal, light, overlay, color)
            return true
        }
        return false
    }
}
