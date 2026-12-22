package cn.solarmoon.spark_core.visual_effect.trail

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.registry.client.SparkShaders
import cn.solarmoon.spark_core.visual_effect.VisualEffectRenderer
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferUploader
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.LightTexture
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import net.minecraftforge.client.event.RenderLevelStageEvent
import org.joml.Vector3f
import java.util.concurrent.ConcurrentLinkedQueue

class TrailRenderer: VisualEffectRenderer() {

    val meshes = ConcurrentLinkedQueue<TrailMesh>()

    fun createMesh(info: TrailInfo): TrailMesh {
        val mesh = TrailMesh(info)
        meshes.add(mesh)
        return mesh
    }

    override fun physTick(physLevel: PhysicsLevel) {}

    override fun tick() {
        meshes.forEach {
            it.tick()
        }
    }

    override fun getRenderStage(): RenderLevelStageEvent.Stage = RenderLevelStageEvent.Stage.AFTER_PARTICLES

    override fun render(event: RenderLevelStageEvent, bufferSource: MultiBufferSource, partialTicks: Float) {
        doRender(event.camera.position, partialTicks)
    }

    @Deprecated("改用 render()", ReplaceWith("render"))
    override fun render(
        mc: Minecraft,
        camPos: Vec3,
        poseStack: PoseStack,
        bufferSource: MultiBufferSource,
        partialTicks: Float
    ) {
        doRender(camPos, partialTicks)
    }

    private fun doRender(camPos: Vec3, partialTicks: Float) {
        meshes.forEach { mesh ->
            RenderSystem.enableDepthTest()
            RenderSystem.disableCull()
            RenderSystem.setShaderTexture(0, Minecraft.getInstance().mainRenderTarget.colorTextureId)
            RenderSystem.setShaderTexture(1, ResourceLocation(SparkCore.MOD_ID, "textures/test.png"))
            RenderSystem.setShader { SparkShaders.STATIC_DISTORT }
            RenderSystem.enableBlend()
            RenderSystem.defaultBlendFunc()

            val tesselator = Tesselator.getInstance()
            val builder = tesselator.builder
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.NEW_ENTITY)

            mesh.frame(partialTicks)
            renderMesh(mesh, camPos.toVector3f(), builder, partialTicks)

            val rendered = builder.end()
            if (!rendered.isEmpty) {
                BufferUploader.drawWithShader(rendered)
            } else {
                rendered.release()
            }
            RenderSystem.disableBlend()
            RenderSystem.enableCull()
        }
    }

    fun renderMesh(
        mesh: TrailMesh,
        camPos: Vector3f,
        buffer: VertexConsumer,
        partialTicks: Float
    ) {
        val light = LightTexture.FULL_BRIGHT
        val overlay = OverlayTexture.NO_OVERLAY

        // 使用四边形渲染（每4个顶点一个四边形）
        mesh.zipRenderPoints().forEach { element ->
            // 获取四边形四个顶点
            val v0 = element.p1.start.sub(camPos, Vector3f())
            val v1 = element.p1.end.sub(camPos, Vector3f())
            val v2 = element.p2.start.sub(camPos, Vector3f())
            val v3 = element.p2.end.sub(camPos, Vector3f())

            val uv0 = element.uv1 // A点左侧UV
            val uv1 = element.uv2 // A点右侧UV
            val uv2 = element.uv3 // B点左侧UV
            val uv3 = element.uv4 // B点右侧UV

            // 计算法线（基于四边形平面）
            val normal = Vector3f(0f, 1f, 0f)

            // 颜色
            val color1 = element.p1.getColor(partialTicks)
            val color2 = element.p2.getColor(partialTicks)

            // 构建四边形
            buffer.vertex(v0.x.toDouble(), v0.y.toDouble(), v0.z.toDouble())
                .color(color1.red, color1.green, color1.blue, color1.alpha)
                .uv(uv0.x, uv0.y)
                .overlayCoords(overlay)
                .uv2(light)
                .normal(normal.x, normal.y, normal.z)
                .endVertex()

            buffer.vertex(v1.x.toDouble(), v1.y.toDouble(), v1.z.toDouble())
                .color(color1.red, color1.green, color1.blue, color1.alpha)
                .uv(uv1.x, uv1.y)
                .overlayCoords(overlay)
                .uv2(light)
                .normal(normal.x, normal.y, normal.z)
                .endVertex()

            buffer.vertex(v3.x.toDouble(), v3.y.toDouble(), v3.z.toDouble())
                .color(color2.red, color2.green, color2.blue, color2.alpha)
                .uv(uv3.x, uv3.y)
                .overlayCoords(overlay)
                .uv2(light)
                .normal(normal.x, normal.y, normal.z)
                .endVertex()

            buffer.vertex(v2.x.toDouble(), v2.y.toDouble(), v2.z.toDouble())
                .color(color2.red, color2.green, color2.blue, color2.alpha)
                .uv(uv2.x, uv2.y)
                .overlayCoords(overlay)
                .uv2(light)
                .normal(normal.x, normal.y, normal.z)
                .endVertex()
        }
    }

    private fun calculateNormal(v0: Vector3f, v1: Vector3f, v2: Vector3f, v3: Vector3f): Vector3f {
        val edge1 = Vector3f(
            (v1.x - v0.x).toFloat(),
            (v1.y - v0.y).toFloat(),
            (v1.z - v0.z).toFloat()
        )
        val edge2 = Vector3f(
            (v2.x - v0.x).toFloat(),
            (v2.y - v0.y).toFloat(),
            (v2.z - v0.z).toFloat()
        )
        val normal = edge1.cross(edge2)
        return normal.normalize()
    }
}