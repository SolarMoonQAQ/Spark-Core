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
     * 服务端主线程向自由下落且无 Bullet 载荷的甲板施加一次模拟爆炸冲量，检查世界位移、转向和速度。
     * @param helper 本次测试场地
     */
    @GameTest(template = "empty_platform", batch = "sparkDeckExplosion", timeoutTicks = 180)
    public static void explosionImpulse(GameTestHelper helper) {
        verifyExplosion(helper, false);
    }

    /** 主线程保存落船快照，待船已明显下落后由物理线程提交，验证力臂取自作用时刻。 */
    @GameTest(template = "empty_platform", batch = "sparkQueuedExplosion", timeoutTicks = 220)
    public static void queuedExplosion(GameTestHelper helper) {
        verifyExplosion(helper, true);
    }

    /** 主线程对比即时与异步交付的同一偏心冲量，两者使用相同的速度与转动验收条件。 */
    private static void verifyExplosion(GameTestHelper helper, boolean queued) {
        var level = helper.getLevel();
        var anchor = assemble(level, new BlockPos(queued ? 71 : 39, 180, 5));
        var sequence = helper.startSequence();
        sequence.thenWaitUntil(() -> {
            var frame = MovingPlatforms.frameAt(level, anchor);
            helper.assertTrue(frame != null && frame.getVelocity().y < -0.05, "目标未进入自由落体");
        }).thenExecute(() -> {
            var frame = MovingPlatforms.frameAt(level, anchor);
            var ship = (ServerSubLevel) SubLevelContainer.getContainer(level).getSubLevel(UUID.fromString(frame.getId()));
            double massKg = ship.getMassTracker().getMass() * 1000.0;
            var center = frame.getWorldPivot();
            var point = center.add(RIGHT);
            // 质心以东一格处沿 +Z 冲击。预期平移增速 3 m/s，转轴为 -Y。
            var impulse = new Vec3(0, 0, 3.0 * massKg);
            double expectedSpin = -impulse.z * ship.getMassTracker().getInverseInertiaTensor().m11() / 1000.0;
            helper.assertTrue(!MovingPlatforms.applyImpulseAt(level, frame, point, Vec3.ZERO)
                    && !MovingPlatforms.applyImpulseAt(level, frame, point, new Vec3(Double.NaN, 0, 0)),
                    "无效冲量被接收");
            var submitted = new AtomicBoolean();
            if (queued) {
                var physics = SparkLevel.getPhysicsLevel(level);
                helper.startSequence().thenWaitUntil(() -> {
                    var live = frame.refresh(level);
                    helper.assertTrue(live != null && center.y - live.getWorldPivot().y > 0.25, "等待质心离开作用时刻的位置");
                }).thenExecute(() -> physics.submitImmediateTask(PPhase.POST, () -> {
                    submitted.set(!MovingPlatforms.submitImpulseAt(level, frame, point, Vec3.ZERO)
                            && !MovingPlatforms.submitImpulseAt(level, frame, point, new Vec3(Double.NaN, 0, 0))
                            && MovingPlatforms.submitImpulseAt(level, frame, point, impulse));
                    return kotlin.Unit.INSTANCE;
                }));
            } else {
                helper.assertTrue(MovingPlatforms.applyImpulseAt(level, frame, point, impulse), "动态船未接受爆炸冲量");
            }
            helper.startSequence().thenWaitUntil(() -> {
                var live = frame.refresh(level);
                helper.assertTrue(live != null && live.getWorldPivot().z - center.z > 0.2,
                        "爆炸后船体未沿 +Z 移动");
            }).thenExecute(() -> {
                var live = frame.refresh(level);
                double dv = live.getVelocity().z - frame.getVelocity().z;
                double spin = live.getAngularVelocity().y;
                double tilt = live.toWorldDirection(RIGHT).z;
                if (queued) {
                    helper.assertTrue(submitted.get() && Math.abs(live.getAngularVelocity().x) < 0.05,
                            "延迟提交的偏心冲量引入额外横滚 " + live.getAngularVelocity());
                }
                helper.assertTrue(Math.abs(dv - 3.0) < 0.3, "显式冲量未全量交付一次，Δv=" + dv);
                helper.assertTrue(spin < -1.0 && tilt > 0.05 && Math.abs(spin - expectedSpin) < Math.abs(expectedSpin) * 0.1,
                        "偏心爆炸转动异常，ω=" + spin + " 预期=" + expectedSpin + " tilt=" + tilt);
            }).thenSucceed();
        });
    }

    /**
     * 服务端主线程给同形双船施加相反的角冲量，仅第二艘附加线冲量。用自由落体对消重力。
     * @param helper 本次测试场地
     */
    @GameTest(template = "empty_platform", batch = "sparkDeckTorque", timeoutTicks = 180)
    public static void torqueImpulse(GameTestHelper helper) {
        verifyTorque(helper, false);
    }

    /** 物理线程提交纯角冲量与组合冲量，主线程用双船对消重力并核对真实运动。 */
    @GameTest(template = "empty_platform", batch = "sparkQueuedTorque", timeoutTicks = 200)
    public static void queuedTorque(GameTestHelper helper) {
        verifyTorque(helper, true);
    }

    /** 主线程装配并观测同形双船，分别检查立即交付和物理线程排队交付。 */
    private static void verifyTorque(GameTestHelper helper, boolean queued) {
        var level = helper.getLevel();
        var first = assemble(level, new BlockPos(queued ? 87 : 55, 180, 5));
        var second = assemble(level, new BlockPos(queued ? 87 : 55, 180, 11));
        var sequence = helper.startSequence();
        sequence.thenWaitUntil(() -> {
            var a = MovingPlatforms.frameAt(level, first);
            var b = MovingPlatforms.frameAt(level, second);
            helper.assertTrue(a != null && b != null && a.getVelocity().y < -0.05 && b.getVelocity().y < -0.05,
                    "双船未进入自由落体");
        }).thenExecute(() -> {
            var a = MovingPlatforms.frameAt(level, first);
            var b = MovingPlatforms.frameAt(level, second);
            var ship = (ServerSubLevel) SubLevelContainer.getContainer(level).getSubLevel(UUID.fromString(a.getId()));
            double inertiaY = 1000.0 / ship.getMassTracker().getInverseInertiaTensor().m11();
            double massKg = ship.getMassTracker().getMass() * 1000.0;
            var angular = new Vec3(0, 2.0 * inertiaY, 0);
            var invalid = new Vec3(0, Double.NaN, 0);
            helper.assertTrue(!MovingPlatforms.applyTorqueImpulse(level, a, Vec3.ZERO)
                    && !MovingPlatforms.applyImpulse(level, a, RIGHT, invalid)
                    && !MovingPlatforms.applyImpulse(level, a, invalid, angular), "无效冲量被接收");
            var submitted = new AtomicBoolean();
            if (queued) {
                SparkLevel.getPhysicsLevel(level).submitImmediateTask(PPhase.POST, () -> {
                    submitted.set(!MovingPlatforms.submitTorqueImpulse(level, a, Vec3.ZERO)
                            && !MovingPlatforms.submitImpulse(level, a, RIGHT, invalid)
                            && MovingPlatforms.submitTorqueImpulse(level, a, angular)
                            && MovingPlatforms.submitImpulse(level, b, RIGHT.scale(3.0 * massKg), angular.scale(-1)));
                    return kotlin.Unit.INSTANCE;
                });
            } else {
                helper.assertTrue(MovingPlatforms.applyTorqueImpulse(level, a, angular), "纯角冲量未被接收");
                helper.assertTrue(MovingPlatforms.applyImpulse(level, b, RIGHT.scale(3.0 * massKg), angular.scale(-1)),
                        "组合冲量未被接收");
            }
            var checks = helper.startSequence().thenWaitUntil(() -> {
                var spin = a.refresh(level);
                var moving = b.refresh(level);
                helper.assertTrue(spin != null && moving != null && spin.toWorldDirection(RIGHT).z < -0.05
                        && moving.toWorldDirection(RIGHT).z > 0.05, "双船未按相反方向转动");
            }).thenExecute(() -> {
                var spin = a.refresh(level);
                var moving = b.refresh(level);
                if (queued) helper.assertTrue(submitted.get(), "物理线程未成功提交完整冲量");
                var dv = moving.getVelocity().subtract(spin.getVelocity());
                helper.assertTrue(spin.getVelocity().horizontalDistance() < 1e-4
                        && spin.getWorldPivot().subtract(a.getWorldPivot()).horizontalDistance() < 1e-4,
                        "纯角冲量引入了水平平移");
                helper.assertTrue(dv.distanceTo(RIGHT.scale(3.0)) < 0.3, "组合冲量的相对速度异常，Δv=" + dv);
                helper.assertTrue(spin.getAngularVelocity().distanceTo(new Vec3(0, 2, 0)) < 0.2
                        && moving.getAngularVelocity().distanceTo(new Vec3(0, -2, 0)) < 0.2,
                        "角冲量交付异常，双船角速度为 " + spin.getAngularVelocity() + " 和 " + moving.getAngularVelocity());
            });
            if (queued) {
                // 船旋转后局部投影大于 256 格，合法的世界范围仍须完成预约。
                var area = net.minecraft.world.phys.AABB.ofSize(a.getWorldPivot(), 240, 32, 240);
                var ticket = MovingPlatforms.prepareTerrain(level, area, 100);
                var found = new AtomicBoolean();
                checks.thenWaitUntil(() -> {
                    var live = a.refresh(level);
                    helper.assertTrue(live != null && area.contains(live.getWorldPivot())
                            && live.localBounds(area).getXsize() > 256 && ticket.isReady(), "等待旋转大范围预约完成");
                }).thenExecute(() -> {
                    var physics = SparkLevel.getPhysicsLevel(level);
                    physics.submitImmediateTask(PPhase.PRE, () -> {
                        var surfaces = MovingPlatforms.surfacesIn(physics, area);
                        found.set(surfaces.stream().filter(s -> a.samePlatform(s.getFrame())).count() == 1
                                && surfaces.stream().filter(s -> b.samePlatform(s.getFrame())).count() == 1);
                        return kotlin.Unit.INSTANCE;
                    });
                }).thenWaitUntil(() -> helper.assertTrue(found.get(), "未按船去重返回两艘运动中的甲板"))
                  .thenExecute(ticket::release);
            }
            checks.thenSucceed();
        });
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
        if (pause) {
            system.setPaused(true);
            helper.assertTrue(!MovingPlatforms.applyImpulseAt(level, a, p, RIGHT), "暂停时接受了显式冲量");
        }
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
                    double scale = cn.solarmoon.spark_core.SparkCoreConfig.getPLATFORM_CONTACT_IMPULSE_SCALE().get();
                    if (!pause && scale > 0.0) {
                        // 60 kg 的球以 8 m/s 撞击，名义动量为 0.48 kpg·m/s。允许接触回弹和自由落体中的阻力衰减。
                        var ship = (ServerSubLevel) SubLevelContainer.getContainer(level).getSubLevel(UUID.fromString(a.getId()));
                        double momentum = -dv * ship.getMassTracker().getMass();
                        helper.assertTrue(momentum > 0.24 * scale && momentum < 0.96 * scale,
                                "60 kg 弹体的反馈量级异常，倍率=" + scale + " 船体动量=" + momentum);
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
