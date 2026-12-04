package cn.solarmoon.spark_core.mixin_iris;

import cn.solarmoon.spark_core.event.RenderWorldShadowEvent;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.neoforged.neoforge.common.NeoForge;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 将 Iris 1.8.8 的不透明物体阴影阶段接到通用客户端事件，不引入 Iris 类依赖。 */
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
public abstract class ShadowRendererMixin {

    @Shadow @Final private boolean shouldRenderEntities;

    /** 在 Iris 封装不透明批次前派发事件，继续由 Iris 提交缓冲和生成阴影贴图。 */
    @Inject(method = "renderShadows", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/batchedentityrendering/impl/FullyBufferedMultiBufferSource;readyUp()V"),
            require = 0)
    private void sparkCore$postWorldShadow(CallbackInfo ci, @Local(argsOnly = true) Camera camera,
                                           @Local PoseStack modelView,
                                           @Local(name = "tickDelta") float partialTick,
                                           @Local(name = "entityShadowFrustum") Frustum frustum,
                                           @Local MultiBufferSource.BufferSource buffers) {
        ClientLevel level = Minecraft.getInstance().level;
        if (shouldRenderEntities && level != null) {
            NeoForge.EVENT_BUS.post(new RenderWorldShadowEvent(level, camera.getPosition(), partialTick,
                    modelView, frustum, buffers));
        }
    }
}
