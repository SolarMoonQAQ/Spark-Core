package cn.solarmoon.spark_core.mixin.accessor;

import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读取 BlockBehaviour 的 protected hasCollision 标志。
 *
 * 1.21.1 的 accesstransformer.cfg 把该字段放宽为 public；当前 legacyforge 构建链没有把
 * Access Transformer 施加到编译期 classpath，因此用 Mixin accessor 保持与旧实现完全一致的判据。
 */
@Mixin(BlockBehaviour.class)
public interface BlockBehaviourAccessor {

    @Accessor("hasCollision")
    boolean sparkCore$hasCollision();
}
