package cn.solarmoon.spark_core.particle.client.render;

import cn.solarmoon.spark_core.particle.client.ParticleArray;
import cn.solarmoon.spark_core.particle.client.ParticleDoubleBuffer;
import cn.solarmoon.spark_core.particle.common.ParticleEmitterInstance;
import cn.solarmoon.spark_core.particle.common.data.ParticlePreset.BillboardMode;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.List;
import java.util.function.ToIntFunction;

/**
 * 粒子 Billboard 渲染器入口。
 * <p>
 * 遍历所有发射器，对每个存活粒子进行 partialTick lerp 插值后提交 Billboard 顶点。
 * 使用 PoseStack 管线（push/translate → 朝向旋转 → 四边形 → pop），
 * 由 PoseStack 的视图变换自动处理世界→屏幕映射。
 * 建议挂在 RenderLevelStageEvent.Stage.AFTER_PARTICLES 阶段。
 */
public class ParticleRenderer {

    /** 求粒子世界坐标的临时向量（渲染线程独占）。 */
    private static final Vector3f TEMP_WORLD_POS = new Vector3f();

    // 第一人称路径仅传固定光照，按需为世界渲染创建缓存。
    private ParticleLightCache lightCache;

    /** 以调用者指定的固定光照绘制单个发射器，供第一人称等视图特效使用。 */
    public void renderEmitter(ParticleEmitterInstance emitter, PoseStack pose,
                              MultiBufferSource buffer, Camera camera,
                              float partialTick, int light) {
        renderEmitter(emitter, pose, buffer, camera, partialTick, light, null);
    }

    private void renderEmitter(ParticleEmitterInstance emitter, PoseStack pose,
                               MultiBufferSource buffer, Camera camera, float partialTick, int light,
                               @Nullable ToIntFunction<BlockPos> lookup) {
        ParticleDoubleBuffer db = emitter.getDoubleBuffer();
        ParticleArray buf = db.getRender(); // volatile 读

        int count = buf.getCount();
        if (count == 0) return;

        ResourceLocation texture = emitter.getTexture();
        String material = emitter.getDefinition().getDescription().getMaterial();
        BillboardMode mode = emitter.getDefinition().getParticlePreset().getFaceCameraMode();

        RenderType renderType = ParticleRenderType.fromMaterial(material, texture);
        boolean blended = "particles_blend".equals(material);
        VertexConsumer vc = buffer.getBuffer(renderType);

        // Local space 模式：粒子坐标相对于 emitter，先通过变换矩阵偏移 PoseStack
        boolean localSpace = emitter.getDefinition().getEmitterPreset().hasLocalPosition();
        Matrix4f localToWorld = null;
        if (localSpace) {
            localToWorld = emitter.getInterpolatedTransform(partialTick);
            pose.pushPose();
            pose.last().pose().mul(localToWorld);
        }

        // 快照视图矩阵（用于 DIRECTION_* / LOOKAT_DIRECTION 模式的轴向量计算）
        Matrix4f viewPose = new Matrix4f(pose.last().pose());

        for (int i = 0; i < count; i++) {
            if (!buf.isAlive(i)) continue;
            // 顶点 Alpha 量化为 0 后仍可能写深度，跳过完全淡出的半透明粒子。
            float alpha = buf.getA(i);
            if (blended && alpha < 1.0f / 255.0f) continue;

            // lerp 插值位置（世界坐标或发射器局部坐标）
            float rx = buf.getRenderX(i, partialTick);
            float ry = buf.getRenderY(i, partialTick);
            float rz = buf.getRenderZ(i, partialTick);

            // 每粒子 push → translate 到粒子位置 → 渲染 → pop
            pose.pushPose();
            pose.translate(rx, ry, rz);

            // 朝向计算与环境光采样共用插值后的世界坐标。
            Vector3f worldPos = TEMP_WORLD_POS.set(rx, ry, rz);
            if (localSpace) {
                localToWorld.transformPosition(worldPos);
            }

            BillboardHelper.renderBillboard(vc, pose, viewPose, camera,
                    buf.getRenderWidth(i, partialTick), buf.getRenderHeight(i, partialTick),
                    buf.getU0(i), buf.getV0(i), buf.getU1(i), buf.getV1(i),
                    buf.getR(i), buf.getG(i), buf.getB(i), alpha,
                    buf.getRot(i), mode,
                    buf.getDirX(i), buf.getDirY(i), buf.getDirZ(i),
                    worldPos.x, worldPos.y, worldPos.z,
                    lookup == null ? light : lightCache.sample(worldPos.x, worldPos.y, worldPos.z, lookup));

            pose.popPose();
        }

        if (localSpace) {
            pose.popPose();
        }
    }

    /** 世界粒子按所在方块取光。每次渲染独立采样，避免跨维度或光照更新后复用旧值。 */
    public void renderAll(List<ParticleEmitterInstance> emitters, PoseStack pose,
                          MultiBufferSource buffer, Camera camera, float partialTick, Level level) {
        if (emitters.isEmpty()) return;
        if (lightCache == null) lightCache = new ParticleLightCache();
        lightCache.clear();
        ToIntFunction<BlockPos> lookup = pos -> level.hasChunkAt(pos) ? LevelRenderer.getLightColor(level, pos) : 0;
        for (ParticleEmitterInstance emitter : emitters) {
            boolean lit = emitter.getDefinition().getParticlePreset().hasLighting();
            renderEmitter(emitter, pose, buffer, camera, partialTick, LightTexture.FULL_BRIGHT, lit ? lookup : null);
        }
    }

    /** 保留调用者提供统一环境光的批量渲染入口。 */
    public void renderAll(List<ParticleEmitterInstance> emitters, PoseStack pose,
                          MultiBufferSource buffer, Camera camera,
                          float partialTick, int light) {
        for (ParticleEmitterInstance emitter : emitters) {
            // 逐个发射器独立取光：不要就地改写入参 light，否则一旦遇到一个未启用
            // particle_appearance_lighting 的发射器，其后所有发射器都会被渲染成满亮度。
            int emitterLight = emitter.getDefinition().getParticlePreset().hasLighting()
                    ? light
                    : LightTexture.FULL_BRIGHT;
            renderEmitter(emitter, pose, buffer, camera, partialTick, emitterLight);
        }
    }
}
