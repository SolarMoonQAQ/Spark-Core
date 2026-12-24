package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBlockClipper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 在 {@link Level} 覆写 {@link BlockGetter#clipWithInteractionOverride} 以拦截微体素受损方块的单块求交
 * （Forge 1.20.1 的 Mixin 0.8.5 不支持对 interface 默认方法使用 {@code @Inject}，因此在 {@link Level} 层覆写）：
 * <ul>
 *   <li>原版 {@code BlockGetter.clip}（箭、三叉戟、雪球、火球、生物视线）；</li>
 *   <li>TaCZ {@code BlockRayTrace.rayTraceBlocks}（全部枪械子弹）；</li>
 *   <li>SuperbWarfare {@code IAdvancedHitDetection.rayTraceBlocks / rayTraceBlocksWithFluid}（全部弹丸、机炮、炮弹）；</li>
 *   <li>以及其它自建 DDA 但复用 {@code ClipContext.getBlockShape + clipWithInteractionOverride} 的模组。</li>
 * </ul>
 * 仅在紧前 {@code ClipContext.getBlockShape} 为 {@code COLLIDER} 或 {@code VISUAL} 且当前方块存在微体素空洞时生效；
 * {@code OUTLINE} 保持原版整块轮廓，维度无损时 O(1) 零开销短路。
 */
@Mixin(Level.class)
public abstract class BlockGetterVoxelClipMixin implements BlockGetter {

    @Override
    @Nullable
    public BlockHitResult clipWithInteractionOverride(
        Vec3 startVec,
        Vec3 endVec,
        BlockPos pos,
        VoxelShape shape,
        BlockState state
    ) {
        Level level = (Level) (Object) this;
        if (VoxelBlockClipper.shouldInterceptBlock(level, pos, shape)) {
            return VoxelBlockClipper.clipDamagedBlock(level, startVec, endVec, pos, state);
        }
        // 直接内联 BlockGetter#clipWithInteractionOverride 的原版默认逻辑，
        // 避免 Mixin 0.8.5 合并接口 super 调用时把 InterfaceMethodref 错重写为 Level 的 Methodref。
        BlockHitResult shapeHit = shape.clip(startVec, endVec, pos);
        if (shapeHit != null) {
            BlockHitResult interactionHit = state.getInteractionShape(level, pos).clip(startVec, endVec, pos);
            if (interactionHit != null
                && interactionHit.getLocation().subtract(startVec).lengthSqr()
                    < shapeHit.getLocation().subtract(startVec).lengthSqr()) {
                return shapeHit.withDirection(interactionHit.getDirection());
            }
        }
        return shapeHit;
    }
}
