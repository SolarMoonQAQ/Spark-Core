package cn.solarmoon.spark_core.mixin.animation;

import cn.solarmoon.spark_core.animation.model.origin.EntityBuffer;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MultiBufferSource.BufferSource.class)
public abstract class EntityBufferSourceMixin {
    @ModifyReturnValue(method = "getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
            at = @At("RETURN"), require = 0)
    private VertexConsumer sparkCore$rememberType(VertexConsumer consumer, RenderType type) {
        if (consumer instanceof EntityBuffer buffer) buffer.setSparkRenderType(type);
        return consumer;
    }
}
