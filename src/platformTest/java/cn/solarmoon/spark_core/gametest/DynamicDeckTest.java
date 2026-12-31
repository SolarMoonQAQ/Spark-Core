package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.body.CollisionGroups;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyExtensionKt;
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms;
import cn.solarmoon.spark_core.physics.platform.PlatformFrame;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.shapes.SphereCollisionShape;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.simsilica.mathd.Vec3d;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class DynamicDeckTest {
    private static final Vec3 RIGHT = new Vec3(1, 0, 0);

    /** 主线程装配两艘可自由下落的同形船。右侧偏心冲击只作用于第一艘。 */
    @GameTest(template = "empty_platform", batch = "sparkDynamicDeck", timeoutTicks = 160)
    public static void rotatingDeck(GameTestHelper helper) {
        launch(helper, false);
    }

    /** 主线程暂停 Sable，验证甲板承托有效且恢复步进时不回放暂停期间的偏心冲击。 */
    @GameTest(template = "empty_platform", batch = "sparkPausedDeck", timeoutTicks = 160)
    public static void pausedDeck(GameTestHelper helper) {
        launch(helper, true);
    }

    /**
     * 主线程等待双船自由下落，再布置冲击。
     * @param helper 本次测试场地
     * @param pause 是否在冲击期间暂停本维度的 Sable 求解
     */
    private static void launch(GameTestHelper helper, boolean pause) {
        var level = helper.getLevel();
        int x = pause ? 23 : 7;
        var loaded = assemble(level, new BlockPos(x, 180, 5));
        var control = assemble(level, new BlockPos(x, 180, 11));
        var launch = helper.startSequence();
        launch.thenWaitUntil(() -> {
            var a = MovingPlatforms.frameAt(level, loaded);
            var b = MovingPlatforms.frameAt(level, control);
            helper.assertTrue(a != null && b != null && a.getVelocity().y < -0.05 && b.getVelocity().y < -0.05,
                    "两艘船未进入自由落体");
        }).thenExecute(() -> impact(helper, loaded, control, pause));
    }

    /** 主线程装配三格对称甲板，实体载荷位于质心以东一格。 */
    private static BlockPos assemble(ServerLevel level, BlockPos anchor) {
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);
        var blocks = List.of(anchor.west(), anchor, anchor.east());
        for (var p : blocks) level.setBlockAndUpdate(p, Blocks.IRON_BLOCK.defaultBlockState());
        var ship = dev.ryanhcode.sable.api.SubLevelAssemblyHelper.assembleBlocks(level, anchor, blocks,
                new dev.ryanhcode.sable.companion.math.BoundingBox3i(anchor.west(), anchor.east()));
        return BlockPos.containing(ship.logicalPose().transformPositionInverse(Vec3.atCenterOf(anchor)));
    }

    /**
     * 主线程记录双船初始位姿，物理线程将动态球射向偏心铁块。
     * @param helper 本次测试场地
     * @param loaded 受载船中心的存储坐标
     * @param control 对照船中心的存储坐标
     * @param pause 是否在冲击期间暂停 Sable
     */
    private static void impact(GameTestHelper helper, BlockPos loaded, BlockPos control, boolean pause) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var a = MovingPlatforms.frameAt(level, loaded);
        var b = MovingPlatforms.frameAt(level, control);
        helper.assertTrue(a != null && b != null && !a.samePlatform(b), "未取得两艘独立的动态船");
        var initial = a.toWorld(Vec3.atCenterOf(loaded));
        var reference = b.toWorld(Vec3.atCenterOf(control));
        helper.assertTrue(Math.abs(initial.y - reference.y) < 1e-5 &&
                a.getVelocity().distanceTo(b.getVelocity()) < 1e-5 &&
                a.getAngularVelocity().distanceTo(b.getAngularVelocity()) < 1e-5, "双船释放不同步");
        var p = a.toWorld(Vec3.atCenterOf(loaded.east())).add(0, 0.83, 0);
        var speed = a.velocityAt(p);
        var ball = new AtomicReference<PhysicsRigidBody>();
        var touched = new AtomicBoolean();
        var system = dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem.get(level);
        if (pause) system.setPaused(true);
        physics.submitImmediateTask(PPhase.PRE, () -> {
            var body = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 60f);
            body.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
            body.setCollideWithGroups(CollisionGroups.TERRAIN);
            body.setPhysicsLocationDp(new Vec3d(p.x, p.y, p.z));
            if (pause) {
                body.setProtectGravity(true);
                body.setGravity(com.jme3.math.Vector3f.ZERO);
            }
            body.setLinearVelocityDp(new Vec3d(speed.x, speed.y - 8, speed.z));
            PhysicsBodyExtensionKt.onPostPhysicsTick(body, ev -> {
                var support = MovingPlatforms.support(physics, body);
                if (support != null && support.samePlatform(a)) {
                    touched.set(true);
                    // 让弹体在恢复前脱离接触并保持在采样范围内。
                    if (pause) body.setLinearVelocityDp(new Vec3d(0, 2, 0));
                }
                return kotlin.Unit.INSTANCE;
            });
            physics.getWorld().attachBody(body);
            ball.set(body);
            return kotlin.Unit.INSTANCE;
        });
        var samples = helper.startSequence();
        for (int i = 1; i <= 24; i++) {
            int step = i;
            samples.thenExecuteAfter(1, () -> {
                if (pause && step == 5) {
                    system.setPaused(false);
                    helper.assertTrue(touched.get(), "暂停期间未发生偏心冲击");
                }
                PlatformFrame live = a.refresh(level);
                PlatformFrame free = b.refresh(level);
                helper.assertTrue(live != null && free != null, "动态船离场");
                var shift = live.toWorld(Vec3.atCenterOf(loaded)).subtract(initial);
                var drift = free.toWorld(Vec3.atCenterOf(control)).subtract(reference);
                double dy = shift.y - drift.y;
                double tilt = live.toWorldDirection(RIGHT).y - free.toWorldDirection(RIGHT).y;
                double dv = live.getVelocity().y - free.getVelocity().y;
                double spin = live.getAngularVelocity().z - free.getAngularVelocity().z;
                if (step == (pause ? 12 : 5)) physics.submitImmediateTask(PPhase.PRE, () -> {
                    physics.getWorld().detachBody(ball.get());
                    return kotlin.Unit.INSTANCE;
                });
                if (step == 24) {
                    helper.assertTrue(touched.get(), "未发生偏心冲击");
                    helper.assertTrue(drift.y < -0.05, "对照船没有进入自由运动");
                    if (!pause && cn.solarmoon.spark_core.SparkCoreConfig.getPLATFORM_FEEDBACK().get()) {
                        // 60 kg 的球以 8 m/s 撞击，名义动量为 0.48 kpg·m/s。允许接触回弹和自由落体中的阻力衰减。
                        var ship = (ServerSubLevel) SubLevelContainer.getContainer(level).getSubLevel(UUID.fromString(a.getId()));
                        double momentum = -dv * ship.getMassTracker().getMass();
                        helper.assertTrue(momentum > 0.24 && momentum < 0.96, "船体竖直动量与 60 kg 弹体的冲击量级不符");
                        helper.assertTrue(dy < -1e-4 && tilt < -1e-4 && dv < -1e-4 && spin < -1e-4 && Math.abs(spin) < 1.0, "载荷应使船体向下移动并绕负 Z 轴转动");
                    } else {
                        helper.assertTrue(Math.abs(dy) < 1e-4 && Math.abs(tilt) < 1e-4 && Math.abs(dv) < 1e-4 && Math.abs(spin) < 1e-4,
                                pause ? "恢复时回放了暂停期间的冲量" : "无反馈时双船轨迹应一致");
                    }
                    helper.succeed();
                }
            });
        }
    }
}
