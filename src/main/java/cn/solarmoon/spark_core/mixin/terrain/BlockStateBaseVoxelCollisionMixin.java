package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelHalfCollision;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 为微体素受损方块提供 `2×2×2` 半格降采样实体碰撞，以及与原版半砖/楼梯一致的窒息与视野遮挡判定：
 * <ul>
 *   <li>{@code getCollisionShape}：命中半格变形块时返回预烘焙 {@code HALF_VOXEL_SHAPES[mask]}，零分配；</li>
 *   <li>{@code isSuffocating}：不再为完整方块时返回 {@code false}，防止玩家钻入已削空的半格区域时窒息；</li>
 *   <li>{@code isViewBlocking}：不再为完整方块时返回 {@code false}，防止 {@code ScreenEffectRenderer}
 *       在第一人称铺上全屏 {@code 0.1f} 暗色方块遮罩导致画面变黑。</li>
 * </ul>
 * 仅对 {@code Level} 调用生效（跳过 {@code EmptyBlockGetter} 静态缓存查询），维度无损时 O(1) 早退；
 * {@code OUTLINE}（选框与挖掘）不受影响。
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseVoxelCollisionMixin {

    @Inject(
        method = "getCollisionShape(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/phys/shapes/CollisionContext;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$resolveDownsampledVoxelCollision(
        BlockGetter level,
        BlockPos pos,
        CollisionContext context,
        CallbackInfoReturnable<VoxelShape> cir
    ) {
        VoxelShape override = VoxelHalfCollision.resolveCollisionShape(level, pos);
        if (override != null) {
            cir.setReturnValue(override);
        }
    }

    @Inject(
        method = "isSuffocating(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$preventSuffocationInCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(
        method = "isViewBlocking(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$preventFirstPersonOverlayInCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(
        method = "getLightBlock(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)I",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$allowLightIntoCarvedHalfBlock(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Integer> cir
    ) {
        if (VoxelHalfCollision.isHalfCollisionReduced(level, pos)) {
            cir.setReturnValue(0);
        }
    }

    @Inject(
        method = "propagatesSkylightDown(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$allowSkylightThroughVerticalCarvedShaft(
        BlockGetter level,
        BlockPos pos,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (VoxelHalfCollision.allowsSkylightPropagation(level, pos)) {
            cir.setReturnValue(true);
        }
    }
}
