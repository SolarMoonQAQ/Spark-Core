package cn.solarmoon.spark_core.mixin.animation;

import cn.solarmoon.spark_core.animation.model.origin.EntityBuffer;
import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BufferBuilder.class)
public abstract class EntityBufferMixin implements EntityBuffer {
    @Unique private RenderType sparkCore$renderType;

    @Override
    public RenderType getSparkRenderType() {
        return sparkCore$renderType;
    }

    @Override
    public void setSparkRenderType(RenderType type) {
        sparkCore$renderType = type;
    }
}
