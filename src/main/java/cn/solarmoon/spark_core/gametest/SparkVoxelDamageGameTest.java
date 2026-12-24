package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.terrain.TerrainVoxelDamage;
import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile;
import cn.solarmoon.spark_core.api.terrain.VoxelCarveResult;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * 1.20.1 Forge 真服务端 GameTest：验证微体素雕刻、跨模组射线穿透 Mixin（Level 覆写 + ClipContext）、
 * 慢速原版箭矢穿孔（AbstractArrowVoxelHoleMixin）及满块替换清孔（ServerLevelMixin）。
 */
@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class SparkVoxelDamageGameTest {

    private static final String TEMPLATE = "empty_platform";
    private static final String BATCH = "sparkVoxelDamage";

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void carvedHoleAllowsVanillaAndDirectClipPassthrough(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        for (int dx = 0; dx <= 4; dx++) {
            for (int dy = 1; dy <= 3; dy++) {
                for (int dz = 0; dz <= 4; dz++) {
                    helper.setBlock(dx, dy, dz, Blocks.AIR);
                }
            }
        }

        BlockPos frontPos = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos backPos = helper.absolutePos(new BlockPos(2, 2, 4));
        helper.setBlock(2, 2, 2, Blocks.STONE);
        helper.setBlock(2, 2, 4, Blocks.STONE);

        Vec3 holeStart = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 0.1);
        Vec3 holeEnd = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() + 1.1);
        VoxelCarveResult carved = TerrainVoxelDamage.carveTunnel(
            level, holeStart, holeEnd, 0.22f, VoxelCarveProfile.CLEAN
        );
        helper.assertTrue(carved.newlyCarvedVoxels() > 0 && carved.collapsedBlocks() == 0,
            "应当在前墙打出未崩塌的通孔: " + carved);
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, frontPos), "前墙应存在微体素损伤");

        Vec3 rayStart = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 1.0);
        Vec3 rayEnd = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, backPos.getZ() + 0.8);

        // 1) 原版 level.clip (COLLIDER & VISUAL 穿过孔洞命中后墙，OUTLINE 仍选中受损前墙)
        BlockHitResult colliderHit = level.clip(new ClipContext(rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, null));
        helper.assertTrue(colliderHit.getType() == HitResult.Type.BLOCK && colliderHit.getBlockPos().equals(backPos),
            "COLLIDER 射线应穿过通孔命中后墙，实际=" + colliderHit.getBlockPos());

        BlockHitResult visualHit = level.clip(new ClipContext(rayStart, rayEnd, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, null));
        helper.assertTrue(visualHit.getType() == HitResult.Type.BLOCK && visualHit.getBlockPos().equals(backPos),
            "VISUAL 射线应穿过通孔命中后墙，实际=" + visualHit.getBlockPos());

        BlockHitResult outlineHit = level.clip(new ClipContext(rayStart, rayEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, null));
        helper.assertTrue(outlineHit.getType() == HitResult.Type.BLOCK && outlineHit.getBlockPos().equals(frontPos),
            "OUTLINE 选框应保留受损前墙，实际=" + outlineHit.getBlockPos());

        // 2) TaCZ / SuperbWarfare 直接调用 ClipContext.getBlockShape(COLLIDER) + level.clipWithInteractionOverride
        BlockState frontState = level.getBlockState(frontPos);
        ClipContext directCtx = new ClipContext(rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, null);
        VoxelShape directShape = directCtx.getBlockShape(frontState, level, frontPos);
        BlockHitResult directHoleHit = level.clipWithInteractionOverride(rayStart, rayEnd, frontPos, directShape, frontState);
        helper.assertTrue(directHoleHit == null, "直调 clipWithInteractionOverride 穿孔应返回 null，实际=" + directHoleHit);

        Vec3 rimStart = new Vec3(frontPos.getX() + 0.08, frontPos.getY() + 0.08, frontPos.getZ() - 1.0);
        Vec3 rimEnd = new Vec3(frontPos.getX() + 0.08, frontPos.getY() + 0.08, backPos.getZ() + 0.8);
        ClipContext rimCtx = new ClipContext(rimStart, rimEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, null);
        VoxelShape rimShape = rimCtx.getBlockShape(frontState, level, frontPos);
        BlockHitResult directRimHit = level.clipWithInteractionOverride(rimStart, rimEnd, frontPos, rimShape, frontState);
        helper.assertTrue(directRimHit != null && directRimHit.getBlockPos().equals(frontPos),
            "直调 clipWithInteractionOverride 命中实心边缘应返回前墙，实际=" + directRimHit);

        // 3) 慢速原版箭矢飞过通孔不悬停，直接飞过前墙
        Arrow arrow = new Arrow(EntityType.ARROW, level);
        arrow.setNoGravity(true);
        arrow.setPos(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 0.8);
        arrow.setDeltaMovement(0.0, 0.0, 0.45);
        level.addFreshEntity(arrow);

        helper.succeedWhen(() -> {
            double z = arrow.getZ();
            helper.assertTrue(z > frontPos.getZ() + 1.05,
                "慢速箭矢应穿过前墙通孔而非定在孔洞内，当前 z=" + z + " (前墙 z=" + frontPos.getZ() + ")");

            // 4) 满块替换为黑曜石时旧弹孔必须立即清除（ServerLevelMixin）
            helper.setBlock(2, 2, 2, Blocks.OBSIDIAN);
            helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, frontPos), "满块替换后旧弹孔应被清除");
        });
    }
}
