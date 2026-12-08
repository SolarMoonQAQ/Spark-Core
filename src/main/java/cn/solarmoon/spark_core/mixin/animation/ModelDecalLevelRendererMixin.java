package cn.solarmoon.spark_core.mixin.animation;

import cn.solarmoon.spark_core.animation.renderer.decal.ModelDecalRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 世界贴花独立于共享实体缓冲，在底模写入深度之后绘制。 */
@Mixin(LevelRenderer.class)
public abstract class ModelDecalLevelRendererMixin {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void spark$beginDecals(CallbackInfo ci) {
        ModelDecalRenderer.beginWorldPass();
    }

    // Fabulous：实体批次已提交，尚未切换透明目标或复制深度。
    // Fast/Fancy：原版第二次 endLastBatch 已完成；有 Iris 时也已越过实体批次的刷新点。
    @Inject(method = "renderLevel", at = {
            @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/LevelRenderer;translucentTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;", ordinal = 0),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/RenderType;translucent()Lnet/minecraft/client/renderer/RenderType;", ordinal = 1)
    }, require = 2)
    private void spark$drawDecals(CallbackInfo ci) {
        ModelDecalRenderer.drawWorldPass();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void spark$endDecals(CallbackInfo ci) {
        ModelDecalRenderer.endWorldPass();
    }
}
