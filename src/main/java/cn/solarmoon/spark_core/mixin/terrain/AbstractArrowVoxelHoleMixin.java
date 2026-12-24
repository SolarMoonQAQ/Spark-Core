package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBlockClipper;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 防止慢速箭矢/三叉戟飞过微体素空洞时，在 {@link AbstractArrow#tick()} 的
 * {@code aabb.move(blockpos).contains(position)} 检出中把空洞误判为实体内部并悬空定在洞里。
 */
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowVoxelHoleMixin {

    @WrapOperation(
        method = "tick",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/phys/AABB;contains(Lnet/minecraft/world/phys/Vec3;)Z"
        )
    )
    private boolean spark$checkArrowInsideVoxelHole(AABB box, Vec3 point, Operation<Boolean> original) {
        if (!original.call(box, point)) {
            return false;
        }
        AbstractArrow self = (AbstractArrow) (Object) this;
        Level level = self.level();
        if (!VoxelBlockClipper.hasAnyDamage(level)) {
            return true;
        }
        BlockPos pos = self.blockPosition();
        BlockState state = level.getBlockState(pos);
        return VoxelBlockClipper.isPointInRemainingSolid(level, pos, state, point);
    }
}
