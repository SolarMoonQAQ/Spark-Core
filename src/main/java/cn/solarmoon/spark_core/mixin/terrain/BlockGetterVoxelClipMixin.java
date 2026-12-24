package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 在 {@link BlockGetter#clipWithInteractionOverride} 拦截对微体素受损方块的单块求交：
 * <ul>
 *   <li>原版 {@code BlockGetter.clip}（箭、三叉戟、雪球、火球、生物视线）；</li>
 *   <li>TaCZ {@code BlockRayTrace.rayTraceBlocks}（全部枪械子弹）；</li>
 *   <li>SuperbWarfare {@code IAdvancedHitDetection.rayTraceBlocks / rayTraceBlocksWithFluid}（全部弹丸、机炮、炮弹）；</li>
 *   <li>以及其它自建 DDA 但复用 {@code ClipContext.getBlockShape + clipWithInteractionOverride} 的模组。</li>
 * </ul>
 * 仅在紧前 {@code ClipContext.getBlockShape} 为 {@code COLLIDER} 或 {@code VISUAL} 且当前方块存在微体素空洞时生效；
 * {@code OUTLINE} 保持原版整块轮廓，维度无损时 O(1) 零开销短路。
 */
@Mixin(BlockGetter.class)
public interface BlockGetterVoxelClipMixin {

    @Inject(
        method = "clipWithInteractionOverride(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/phys/BlockHitResult;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void spark$clipDamagedBlockWithVoxelHoles(
        Vec3 startVec,
        Vec3 endVec,
        BlockPos pos,
        VoxelShape shape,
        BlockState state,
        CallbackInfoReturnable<BlockHitResult> cir
    ) {
        if ((Object) this instanceof Level level && VoxelBlockClipper.shouldInterceptBlock(level, pos, shape)) {
            cir.setReturnValue(VoxelBlockClipper.clipDamagedBlock(level, startVec, endVec, pos, state));
        }
    }
}
