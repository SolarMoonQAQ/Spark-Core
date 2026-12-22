package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.PhysicsRayTestResult;
import com.jme3.bullet.collision.shapes.CompoundCollisionShape;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.simsilica.mathd.Vec3d;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 验证真实世界 {@link PhysicsChunkSection} 地形刚体对多子盒方块（楼梯）的碰撞几何。
 */
@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class SparkTerrainShapeGameTest {

    private static final String TEMPLATE = "empty_platform";
    private static final String BATCH = "sparkTerrainShape";
    private static final int TERRAIN_HOLD_TICKS = 4000;
    private static final double EPS = 1.0e-3;

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 400)
    public static void stairSectionBodyMatchesStairVoxelGeometry(GameTestHelper helper) {
        BlockPos stairPos = helper.absolutePos(new BlockPos(2, 1, 2));
        // 清空周围 3×3 的 y=1 层，确保楼梯保持 STRAIGHT 且水平探测射线不被邻格遮挡。
        for (int dx = 1; dx <= 3; dx++) {
            for (int dz = 1; dz <= 3; dz++) {
                helper.setBlock(dx, 1, dz, Blocks.AIR);
            }
        }
        helper.setBlock(2, 0, 2, Blocks.STONE_BRICKS);
        BlockState stairState = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.NORTH)
                .setValue(StairBlock.HALF, Half.BOTTOM)
                .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT);
        helper.setBlock(2, 1, 2, stairState);

        ServerLevel level = helper.getLevel();
        CompletableFuture<Void> result = new CompletableFuture<>();
        boolean[] started = {false};
        String[] lastStatus = {"未收到物理线程首次轮询"};

        helper.succeedWhen(() -> {
            if (result.isDone()) {
                try {
                    result.join();
                } catch (CompletionException error) {
                    Throwable cause = error.getCause() == null ? error : error.getCause();
                    helper.assertTrue(false, "楼梯地形刚体断言失败: " + cause);
                }
                return;
            }
            PhysicsLevel physics = SparkLevel.getPhysicsLevel(level);
            ChunkPos centerChunk = new ChunkPos(stairPos);
            SparkLevel.scheduleChunkLoad(level, centerChunk,
                    stairPos.getY() - 1, stairPos.getY(), 0, TERRAIN_HOLD_TICKS);
            if (!started[0]) {
                pollUntilStairReady(physics, stairPos, lastStatus, result);
                started[0] = true;
            }
            helper.assertTrue(result.isDone(), "等待楼梯进入地形刚体并完成射线校验 (" + lastStatus[0] + ")");
            result.join();
        });
    }

    private static void pollUntilStairReady(PhysicsLevel physics, BlockPos stairPos,
                                            String[] lastStatus, CompletableFuture<Void> result) {
        // 在 PPhase.POST 轮询：确保本步 PPhase.PRE 的 shape 替换已随 stepSimulation 刷新 Bullet broadphase AABB。
        physics.submitDelayedTask(PPhase.POST, 1, () -> {
            if (result.isDone()) return null;
            try {
                PhysicsChunkManager manager = physics.getTerrainManager();
                PhysicsChunkSection section = manager.getSectionForBlockPos(stairPos);
                if (section == null || !section.isActive()) {
                    lastStatus[0] = "section=" + (section == null ? "null"
                            : "active=" + section.isActive() + ",built=" + section.isBuilt()
                            + ",building=" + section.isBuilding() + ",empty=" + section.isEmpty());
                    pollUntilStairReady(physics, stairPos, lastStatus, result);
                    return null;
                }
                PhysicsRigidBody body = section.getPhysicsBody();
                var snap = section.getBlockSnapshot(stairPos);
                if (body == null || !body.isInWorld() || snap == null || !snap.getState().is(Blocks.OAK_STAIRS)) {
                    lastStatus[0] = "body=" + (body == null ? "null" : "inWorld=" + body.isInWorld())
                            + ",snap=" + (snap == null ? "null" : snap.getState())
                            + ",built=" + section.isBuilt() + ",building=" + section.isBuilding();
                    pollUntilStairReady(physics, stairPos, lastStatus, result);
                    return null;
                }

                double bx = stairPos.getX();
                double by = stairPos.getY();
                double bz = stairPos.getZ();

                // 朝北底楼梯：高台阶在 z∈[0, 0.5]（顶面 by+1.0），低踏面在 z∈[0.5, 1.0]（顶面 by+0.5）。
                Double highY = rayHitBodyYDown(physics, body, bx + 0.5, bz + 0.25, by + 1.5, by - 0.5);
                Double lowY = rayHitBodyYDown(physics, body, bx + 0.5, bz + 0.75, by + 1.5, by - 0.5);
                if (highY == null || Math.abs(highY - (by + 1.0)) > EPS) {
                    throw new AssertionError("高台阶顶面预期 " + (by + 1.0) + "，实际 " + highY);
                }
                if (lowY == null || Math.abs(lowY - (by + 0.5)) > EPS) {
                    throw new AssertionError("低踏面顶面预期 " + (by + 0.5) + "（非完整方块），实际 " + lowY);
                }

                boolean hitGap = rayHitsBody(physics, body,
                        new Vec3d(bx - 0.2, by + 0.75, bz + 0.75),
                        new Vec3d(bx + 1.2, by + 0.75, bz + 0.75));
                if (hitGap) {
                    throw new AssertionError("楼梯上方缺口不应阻挡水平射线");
                }

                boolean hitStep = rayHitsBody(physics, body,
                        new Vec3d(bx - 0.2, by + 0.75, bz + 0.25),
                        new Vec3d(bx + 1.2, by + 0.75, bz + 0.25));
                if (!hitStep) {
                    throw new AssertionError("楼梯高台阶侧面应命中水平射线");
                }

                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
            return null;
        });
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 400)
    public static void stairRowMergesWithAdjacentSlabsInSectionBody(GameTestHelper helper) {
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockState stairState = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.NORTH)
                .setValue(StairBlock.HALF, Half.BOTTOM)
                .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT);
        BlockState lowerSlab = Blocks.STONE_SLAB.defaultBlockState()
                .setValue(SlabBlock.TYPE, SlabType.BOTTOM);

        // 铺设 3 格宽直楼梯（z=2）+ 紧贴其南侧的 3 格宽下半砖（z=3），均在 y=1 层。
        for (int x = 1; x <= 3; x++) {
            helper.setBlock(x, 0, 2, Blocks.STONE_BRICKS);
            helper.setBlock(x, 0, 3, Blocks.STONE_BRICKS);
            helper.setBlock(x, 1, 1, Blocks.AIR);
            helper.setBlock(x, 1, 2, stairState);
            helper.setBlock(x, 1, 3, lowerSlab);
        }

        ServerLevel level = helper.getLevel();
        CompletableFuture<Void> result = new CompletableFuture<>();
        boolean[] started = {false};
        String[] lastStatus = {"未收到物理线程首次轮询"};

        helper.succeedWhen(() -> {
            if (result.isDone()) {
                try {
                    result.join();
                } catch (CompletionException error) {
                    Throwable cause = error.getCause() == null ? error : error.getCause();
                    helper.assertTrue(false, "楼梯+半砖合并断言失败: " + cause);
                }
                return;
            }
            PhysicsLevel physics = SparkLevel.getPhysicsLevel(level);
            ChunkPos centerChunk = new ChunkPos(anchor);
            ChunkPos.rangeClosed(
                            new ChunkPos(centerChunk.x - 1, centerChunk.z - 1),
                            new ChunkPos(centerChunk.x + 1, centerChunk.z + 1))
                    .forEach(chunk -> SparkLevel.scheduleChunkLoad(level, chunk,
                            anchor.getY() - 1, anchor.getY(), 0, TERRAIN_HOLD_TICKS));
            if (!started[0]) {
                pollUntilMergedRowReady(physics, anchor, lastStatus, result);
                started[0] = true;
            }
            helper.assertTrue(result.isDone(), "等待楼梯与半砖进入地形刚体并完成合并校验 (" + lastStatus[0] + ")");
            result.join();
        });
    }

    private static void pollUntilMergedRowReady(PhysicsLevel physics, BlockPos anchor,
                                                String[] lastStatus, CompletableFuture<Void> result) {
        // 在 PPhase.POST 轮询：确保本步 PPhase.PRE 的 shape 替换已随 stepSimulation 刷新 Bullet broadphase AABB。
        physics.submitDelayedTask(PPhase.POST, 1, () -> {
            if (result.isDone()) return null;
            try {
                PhysicsChunkManager manager = physics.getTerrainManager();
                for (int dx = -1; dx <= 1; dx++) {
                    BlockPos stairPos = anchor.offset(dx, 0, 0);
                    BlockPos slabPos = anchor.offset(dx, 0, 1);
                    PhysicsChunkSection stairSection = manager.getSectionForBlockPos(stairPos);
                    PhysicsChunkSection slabSection = manager.getSectionForBlockPos(slabPos);
                    var stairSnap = manager.getBlockSnapshotAt(stairPos);
                    var slabSnap = manager.getBlockSnapshotAt(slabPos);
                    boolean sectionsReady = stairSection != null && stairSection.isActive()
                            && stairSection.getPhysicsBody() != null && stairSection.getPhysicsBody().isInWorld()
                            && slabSection != null && slabSection.isActive()
                            && slabSection.getPhysicsBody() != null && slabSection.getPhysicsBody().isInWorld();
                    if (!sectionsReady || stairSnap == null || !stairSnap.getState().is(Blocks.OAK_STAIRS)
                            || slabSnap == null || !slabSnap.getState().is(Blocks.STONE_SLAB)) {
                        lastStatus[0] = "dx=" + dx
                                + ",stairSec=" + (stairSection == null ? "null"
                                : "act=" + stairSection.isActive() + "/inW=" + (stairSection.getPhysicsBody() != null && stairSection.getPhysicsBody().isInWorld())
                                + "/built=" + stairSection.isBuilt())
                                + ",slabSec=" + (slabSection == null ? "null"
                                : "act=" + slabSection.isActive() + "/inW=" + (slabSection.getPhysicsBody() != null && slabSection.getPhysicsBody().isInWorld())
                                + "/built=" + slabSection.isBuilt())
                                + ",stair=" + (stairSnap == null ? "null" : stairSnap.getState())
                                + ",slab=" + (slabSnap == null ? "null" : slabSnap.getState());
                        pollUntilMergedRowReady(physics, anchor, lastStatus, result);
                        return null;
                    }
                }
                PhysicsChunkSection section = manager.getSectionForBlockPos(anchor);
                if (!(section.getPhysicsBody().getCollisionShape() instanceof CompoundCollisionShape)) {
                    throw new AssertionError("section 碰撞体应为 CompoundCollisionShape");
                }

                // 验证整排 3 格楼梯的南北踏面与相邻下半砖顶高全部精确
                double by = anchor.getY();
                double bz = anchor.getZ();
                for (int dx = -1; dx <= 1; dx++) {
                    double x = anchor.getX() + dx + 0.5;
                    Double highY = rayHitAnyTerrainYDown(physics, x, bz + 0.25, by + 1.5, by - 0.5);
                    Double treadY = rayHitAnyTerrainYDown(physics, x, bz + 0.75, by + 1.5, by - 0.5);
                    Double slabY = rayHitAnyTerrainYDown(physics, x, bz + 1.5, by + 1.5, by - 0.5);
                    if (highY == null || Math.abs(highY - (by + 1.0)) > EPS) {
                        throw new AssertionError("第 " + dx + " 格楼梯高台阶顶面预期 " + (by + 1.0) + "，实际 " + highY);
                    }
                    if (treadY == null || Math.abs(treadY - (by + 0.5)) > EPS) {
                        throw new AssertionError("第 " + dx + " 格楼梯低踏面预期 " + (by + 0.5) + "，实际 " + treadY);
                    }
                    if (slabY == null || Math.abs(slabY - (by + 0.5)) > EPS) {
                        throw new AssertionError("第 " + dx + " 格半砖顶面预期 " + (by + 0.5) + "，实际 " + slabY);
                    }
                }
                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
            return null;
        });
    }

    private static Double rayHitAnyTerrainYDown(PhysicsLevel physics, double x, double z, double startY, double endY) {
        List<PhysicsRayTestResult> hits = new ArrayList<>();
        physics.getWorld().rayTestDp(new Vec3d(x, startY, z), new Vec3d(x, endY, z), hits);
        float bestFraction = Float.POSITIVE_INFINITY;
        for (PhysicsRayTestResult hit : hits) {
            if (hit.getHitFraction() < bestFraction) {
                bestFraction = hit.getHitFraction();
            }
        }
        return Float.isFinite(bestFraction) ? startY + (endY - startY) * bestFraction : null;
    }

    private static Double rayHitBodyYDown(PhysicsLevel physics, PhysicsRigidBody target,
                                          double x, double z, double startY, double endY) {
        List<PhysicsRayTestResult> hits = new ArrayList<>();
        physics.getWorld().rayTestDp(new Vec3d(x, startY, z), new Vec3d(x, endY, z), hits);
        float bestFraction = Float.POSITIVE_INFINITY;
        for (PhysicsRayTestResult hit : hits) {
            if (hit.getCollisionObject() == target && hit.getHitFraction() < bestFraction) {
                bestFraction = hit.getHitFraction();
            }
        }
        return Float.isFinite(bestFraction) ? startY + (endY - startY) * bestFraction : null;
    }

    private static boolean rayHitsBody(PhysicsLevel physics, PhysicsRigidBody target, Vec3d from, Vec3d to) {
        List<PhysicsRayTestResult> hits = new ArrayList<>();
        physics.getWorld().rayTestDp(from, to, hits);
        for (PhysicsRayTestResult hit : hits) {
            if (hit.getCollisionObject() == target) return true;
        }
        return false;
    }
}
