package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 在 {@link ClipContext#getBlockShape} 入口记录当前线程本次查询的 {@link ClipContext.Block} 模式与目标方块坐标，
 * 供紧随其后的 {@link BlockGetter#clipWithInteractionOverride} 判断是否启用 16³ 微体素穿孔。
 * <p>
 * 这样不仅兼容原版 {@code BlockGetter.clip}，也自动兼容 TaCZ（{@code BlockRayTrace}）、
 * SuperbWarfare（{@code IAdvancedHitDetection}）等自建 DDA 遍历循环但仍调用
 * {@code clipContext.getBlockShape} + {@code level.clipWithInteractionOverride} 的第三方模组。
 */
@Mixin(ClipContext.class)
public abstract class ClipContextAccessor {

    @Shadow
    @Final
    private ClipContext.Block block;

    @Inject(method = "getBlockShape", at = @At("HEAD"))
    private void spark$recordClipBlockMode(
        BlockState blockState,
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<VoxelShape> cir
    ) {
        VoxelBlockClipper.recordThreadClipMode(this.block, pos);
    }
}
