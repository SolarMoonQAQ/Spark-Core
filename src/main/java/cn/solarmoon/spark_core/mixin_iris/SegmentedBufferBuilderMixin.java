package cn.solarmoon.spark_core.mixin_iris;

import cn.solarmoon.spark_core.animation.model.origin.EntityBuffer;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Iris 在关闭光影时也可能使用分段缓冲。只标记直接返回的缓冲，不拆包装器。 */
@Pseudo
@Mixin(targets = "net.irisshaders.batchedentityrendering.impl.SegmentedBufferBuilder", remap = false)
public abstract class SegmentedBufferBuilderMixin {
    @ModifyReturnValue(method = "getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
            at = @At("RETURN"), require = 0)
    private VertexConsumer sparkCore$rememberType(VertexConsumer consumer, RenderType type) {
        if (consumer instanceof EntityBuffer buffer) buffer.setSparkRenderType(type);
        return consumer;
    }
}
