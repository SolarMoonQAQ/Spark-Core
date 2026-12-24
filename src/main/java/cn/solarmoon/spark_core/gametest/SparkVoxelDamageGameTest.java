package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.PhysicsRayTestResult;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.simsilica.mathd.Vec3d;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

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

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 200)
    public static void carvedHalfBlockUpdatesVanillaAndBulletCollision(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        for (int dx = 0; dx <= 4; dx++) {
            for (int dy = 1; dy <= 3; dy++) {
                for (int dz = 0; dz <= 4; dz++) {
                    helper.setBlock(dx, dy, dz, Blocks.AIR);
                }
            }
        }

        BlockPos targetPos = helper.absolutePos(new BlockPos(2, 1, 2));
        helper.setBlock(2, 0, 2, Blocks.STONE_BRICKS);
        helper.setBlock(2, 1, 2, Blocks.STONE);

        Vec3 topCenter = new Vec3(targetPos.getX() + 0.5, targetPos.getY() + 1.05, targetPos.getZ() + 0.5);
        VoxelCarveResult res = TerrainVoxelDamage.carveSphereInBlock(
            level, targetPos, topCenter, 0.85f, VoxelCarveProfile.CLEAN
        );
        helper.assertTrue(res.newlyCarvedVoxels() > 1500 && res.collapsedBlocks() == 0,
            "应削掉上半层且不触发整块崩塌: " + res);

        BlockState state = level.getBlockState(targetPos);
        VoxelShape dynamicCol = state.getCollisionShape(level, targetPos, CollisionContext.empty());
        helper.assertTrue(!dynamicCol.isEmpty() && Math.abs(dynamicCol.max(Direction.Axis.Y) - 0.5) < 1e-4,
            "削掉上半层后原版 getCollisionShape 应降采样为 0.5 高，实际 maxY=" + dynamicCol.max(Direction.Axis.Y));

        VoxelShape staticCol = state.getCollisionShape(EmptyBlockGetter.INSTANCE, targetPos, CollisionContext.empty());
        helper.assertTrue(Math.abs(staticCol.max(Direction.Axis.Y) - 1.0) < 1e-4,
            "EmptyBlockGetter 静态碰撞查询不得被污染");

        VoxelShape outline = state.getShape(level, targetPos, CollisionContext.empty());
        helper.assertTrue(Math.abs(outline.max(Direction.Axis.Y) - 1.0) < 1e-4,
            "OUTLINE 选框应维持完整 1.0 高，保证正常挖掘");

        helper.assertTrue(!state.isSuffocating(level, targetPos),
            "削掉上半层后 isSuffocating 应返回 false，避免钻洞窒息");
        helper.assertTrue(!state.isViewBlocking(level, targetPos),
            "削掉上半层后 isViewBlocking 应返回 false，避免第一人称全屏暗色遮挡");
        helper.assertTrue(state.getLightBlock(level, targetPos) == 0,
            "削掉上半层后 getLightBlock 应返回 0，避免洞内实体与第一人称光照归零");
        helper.assertTrue(state.isSuffocating(EmptyBlockGetter.INSTANCE, targetPos),
            "EmptyBlockGetter 静态查询不得被污染");
        helper.assertTrue(state.getLightBlock(EmptyBlockGetter.INSTANCE, targetPos) == 15,
            "EmptyBlockGetter 静态光照遮挡不得被污染");

        PhysicsLevel physics = SparkLevel.getPhysicsLevel(level);
        ChunkPos centerChunk = new ChunkPos(targetPos);
        CompletableFuture<Void> bulletChecked = new CompletableFuture<>();
        boolean[] scheduled = {false};
        String[] lastMsg = {"尚未轮询"};

        helper.succeedWhen(() -> {
            int skyLight = level.getBrightness(LightLayer.SKY, targetPos);
            helper.assertTrue(skyLight >= 12,
                "削掉上半层并触发光照重算后，目标格内天光应非零（不再把洞内玩家渲染成全黑），实际 skyLight=" + skyLight);
            if (bulletChecked.isDone()) {
                try {
                    bulletChecked.join();
                } catch (CompletionException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    helper.assertTrue(false, "Bullet 半格碰撞校验失败: " + cause);
                }
                return;
            }
            SparkLevel.scheduleChunkLoad(level, centerChunk, targetPos.getY() - 1, targetPos.getY() + 1, 0, 2000);
            if (!scheduled[0]) {
                pollBulletHalfCollision(physics, targetPos, lastMsg, bulletChecked, 0);
                scheduled[0] = true;
            }
            helper.assertTrue(bulletChecked.isDone(), "等待 Bullet 地形半格碰撞重建 (" + lastMsg[0] + ")");
            bulletChecked.join();
        });
    }

    private static void pollBulletHalfCollision(
        PhysicsLevel physics,
        BlockPos targetPos,
        String[] lastMsg,
        CompletableFuture<Void> result,
        int attempt
    ) {
        physics.submitDelayedTask(PPhase.POST, 2, () -> {
            if (result.isDone()) return null;
            try {
                PhysicsChunkManager mgr = physics.getTerrainManager();
                PhysicsChunkSection sec = mgr.getSectionForBlockPos(targetPos);
                if (sec == null || !sec.isActive() || sec.getPhysicsBody() == null) {
                    lastMsg[0] = "等待地形激活 attempt=" + attempt;
                    if (attempt < 40) pollBulletHalfCollision(physics, targetPos, lastMsg, result, attempt + 1);
                    return null;
                }
                PhysicsRigidBody body = sec.getPhysicsBody();
                double bx = targetPos.getX();
                double by = targetPos.getY();
                double bz = targetPos.getZ();

                List<PhysicsRayTestResult> upperHits = new ArrayList<>();
                physics.getWorld().rayTestDp(
                    new Vec3d(bx - 0.6, by + 0.78, bz + 0.5),
                    new Vec3d(bx + 1.6, by + 0.78, bz + 0.5),
                    upperHits
                );
                boolean hitUpper = upperHits.stream().anyMatch(h -> h.getCollisionObject() == body);

                List<PhysicsRayTestResult> lowerHits = new ArrayList<>();
                physics.getWorld().rayTestDp(
                    new Vec3d(bx - 0.6, by + 0.22, bz + 0.5),
                    new Vec3d(bx + 1.6, by + 0.22, bz + 0.5),
                    lowerHits
                );
                boolean hitLower = lowerHits.stream().anyMatch(h -> h.getCollisionObject() == body);

                if (!hitUpper && hitLower) {
                    result.complete(null);
                } else {
                    lastMsg[0] = "hitUpper=" + hitUpper + ", hitLower=" + hitLower + ", attempt=" + attempt;
                    if (attempt < 40) {
                        pollBulletHalfCollision(physics, targetPos, lastMsg, result, attempt + 1);
                    } else {
                        result.completeExceptionally(new AssertionError("Bullet 半格碰撞超时未收敛: " + lastMsg[0]));
                    }
                }
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
            return null;
        });
    }
}
