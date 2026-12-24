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
 * 为微体素受损方块提供 `2×2×2` 半格降采样实体碰撞（行走、钻过弹坑/墙洞、防窒息）。
 * <p>
 * 仅对 `Level` 调用生效（跳过 `EmptyBlockGetter` 等静态缓存查询），维度无损时 O(1) 早退，
 * 命中时直接返回预烘焙 `HALF_VOXEL_SHAPES[mask]`，零分配；`OUTLINE`（选框与挖掘）不受影响。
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
}
