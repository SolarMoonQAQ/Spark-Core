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
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.event.RegisteredListener;
import org.valkyrienskies.core.api.events.PhysTickEvent;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.mod.api.ValkyrienSkies;

import java.util.function.Consumer;

import java.util.List;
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

    /** 服务端主线程在 VS 异步高速航行中检查受载船的位移、转动和冲量。 */
    @GameTest(template = "empty_platform", batch = "sparkFastDeck", timeoutTicks = 600)
    public static void fastDeck(GameTestHelper helper) {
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
        var anchor = assemble(level, new BlockPos(queued ? 71 : 39, 150, 37), 1);
        var ship = (ServerShip) ValkyrienSkies.getShipManagingBlock(level, anchor);
        var sequence = helper.startSequence().thenExecuteAfter(40, () -> {
            var fixed = MovingPlatforms.frameAt(level, anchor);
            helper.assertTrue(fixed != null && !MovingPlatforms.applyImpulseAt(level, fixed, fixed.getWorldPivot(), RIGHT),
                    "静态船接受了显式冲量");
            ship.setStatic(false);
        });
        sequence.thenWaitUntil(() -> {
            var frame = MovingPlatforms.frameAt(level, anchor);
            helper.assertTrue(frame != null && frame.getVelocity().y < -0.05, "目标未进入自由落体");
        }).thenExecute(() -> {
            var frame = MovingPlatforms.frameAt(level, anchor);
            double massKg = ship.getInertiaData().getMass();
            var center = frame.getWorldPivot();
            var point = center.add(RIGHT);
            // 质心以东一格处沿 +Z 冲击。预期平移增速 3 m/s，转轴为 -Y。
            var impulse = new Vec3(0, 0, 3.0 * massKg);
            double expectedSpin = -impulse.z / ship.getInertiaData().getInertiaTensor().m11();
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
        // 各批次共享世界。自由落体航线与高速双船的 Z=5、11 隔开，避免异步下落时相撞。
        int x = queued ? 87 : 23;
        var first = assemble(level, new BlockPos(x, 150, 53), 1);
        var second = assemble(level, new BlockPos(x, 150, 59), 1);
        var sequence = helper.startSequence();
        var ship = (ServerShip) ValkyrienSkies.getShipManagingBlock(level, first);
        sequence.thenExecuteAfter(40, () -> {
            var fixed = MovingPlatforms.frameAt(level, first);
            helper.assertTrue(fixed != null && !MovingPlatforms.applyTorqueImpulse(level, fixed, RIGHT),
                    "静态船接受了角冲量");
            ship.setStatic(false);
            ((ServerShip) ValkyrienSkies.getShipManagingBlock(level, second)).setStatic(false);
        });
        sequence.thenWaitUntil(() -> {
            var a = MovingPlatforms.frameAt(level, first);
            var b = MovingPlatforms.frameAt(level, second);
            helper.assertTrue(a != null && b != null && a.getVelocity().y < -0.05 && b.getVelocity().y < -0.05,
                    "双船未进入自由落体");
        }).thenExecute(() -> {
            var a = MovingPlatforms.frameAt(level, first);
            var b = MovingPlatforms.frameAt(level, second);
            double inertiaY = ship.getInertiaData().getInertiaTensor().m11();
            double massKg = ship.getInertiaData().getMass();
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
     * 主线程装配双船，VS 物理线程为高速组施加一次相同的质心冲量。
     * @param helper 独立测试场地
     * @param fast 为 true 时沿世界 X 轴加速至约 125 格/秒
     */
    private static void launch(GameTestHelper helper, boolean fast) {
        var level = helper.getLevel();
        int x = fast ? 71 : 7;
        int radius = fast ? 17 : 1;
        var loaded = assemble(level, new BlockPos(x, 100, 5), radius);
        var control = assemble(level, new BlockPos(x, 100, 11), radius);
        var listener = new AtomicReference<RegisteredListener>();
        var launch = helper.startSequence();
        // 船厂体素完成加载后，在同一游戏刻释放双船，避免不同的冻结时间影响对照。
        launch.thenExecuteAfter(40, () -> {
            var a = (ServerShip) ValkyrienSkies.getShipManagingBlock(level, loaded);
            var b = (ServerShip) ValkyrienSkies.getShipManagingBlock(level, control);
            long first = a.getId(), second = b.getId();
            if (fast) {
                var boosted = new AtomicBoolean();
                listener.set(ValkyrienSkies.api().getPhysTickEvent().on((Consumer<PhysTickEvent>) event -> {
                    var left = event.getWorld().getShipById(first);
                    var right = event.getWorld().getShipById(second);
                    if (left == null || right == null || left.isStatic() || right.isStatic()) return;
                    if (!boosted.compareAndSet(false, true)) return;
                    for (var ship : List.of(left, right)) ship.applyWorldForceToBodyPos(
                            new Vector3d(125 * ship.getMass() / event.getDelta(), 0, 0), new Vector3d());
                }));
            }
            a.setStatic(false);
            b.setStatic(false);
        });
        launch.thenWaitUntil(() -> {
            var a = MovingPlatforms.frameAt(level, loaded);
            var b = MovingPlatforms.frameAt(level, control);
            helper.assertTrue(a != null && b != null && a.getVelocity().y < -0.05 && b.getVelocity().y < -0.05
                    && (!fast || (a.getVelocity().x > 120 && b.getVelocity().x > 120)), "双船未达到冲击初速");
        }).thenExecute(() -> {
            if (fast) listener.get().unregister();
            impact(helper, loaded, control, fast);
        });
    }

    /** 主线程装配沿 X 轴左右各延伸 radius 格的对称甲板，返回船厂中心方块。 */
    private static BlockPos assemble(ServerLevel level, BlockPos anchor, int radius) {
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);
        var blocks = java.util.stream.IntStream.rangeClosed(-radius, radius).mapToObj(anchor::east).toList();
        for (var p : blocks) level.setBlockAndUpdate(p, Blocks.IRON_BLOCK.defaultBlockState());
        var ship = org.valkyrienskies.mod.common.assembly.ShipAssembler.assembleToShip(level, java.util.Set.copyOf(blocks), 1.0);
        ship.setStatic(true);
        // VS 在船厂活跃区块全部加载后才解冻物理体。无人测试世界需要显式加载边界区块。
        ship.getActiveChunksSet().forEach((x, z) -> {
            level.setChunkForced(x, z, true);
            level.getChunk(x, z);
        });
        var center = Vec3.atCenterOf(anchor);
        var yard = ship.getWorldToShip().transformPosition(new org.joml.Vector3d(center.x, center.y, center.z));
        var pos = BlockPos.containing(yard.x, yard.y, yard.z);
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(pos), 2, pos);
        level.getChunkAt(pos);
        return pos;
    }

    /** 主线程记录对照船和受载船的初始位姿，物理线程将动态球射向偏心铁块。 */
    private static void impact(GameTestHelper helper, BlockPos loaded, BlockPos control, boolean fast) {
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
        var p = a.toWorld(Vec3.atCenterOf(loaded.east(fast ? 12 : 1))).add(0, 0.83, 0);
        var speed = a.velocityAt(p);
        var ball = new AtomicReference<PhysicsRigidBody>();
        var impulse = new java.util.concurrent.atomic.DoubleAdder();
        var ship = (ServerShip) ValkyrienSkies.getShipManagingBlock(level, loaded);
        double mass = ship.getInertiaData().getMass();
        physics.submitImmediateTask(PPhase.PRE, () -> {
            var body = new PhysicsRigidBody(new SphereCollisionShape(0.25f), fast ? 500f : 60f);
            body.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
            body.setCollideWithGroups(CollisionGroups.TERRAIN);
            body.setPhysicsLocationDp(new Vec3d(p.x, p.y, p.z));
            // 仅测一次偏心冲击。关掉弹体重力和摩擦，避免持续载荷和横向拖带。
            body.setProtectGravity(true);
            body.setGravity(com.jme3.math.Vector3f.ZERO);
            body.setFriction(0);
            body.setLinearVelocityDp(new Vec3d(fast ? 0 : speed.x, speed.y - 8, speed.z));
            // 水平甲板的法向冲量给出竖直动量变化，独立核对 VS 实际接收的总量。
            PhysicsBodyExtensionKt.onCollideSolved(body, ev -> {
                var surface = ev.getOtherSurface();
                if (surface != null && a.samePlatform(surface.getFrame())) {
                    impulse.add(ev.getNormalImpulse());
                }
            });
            PhysicsBodyExtensionKt.onPostPhysicsTick(body, ev -> {
                var support = MovingPlatforms.support(physics, body);
                if (support != null && support.samePlatform(a)) {
                    // 求解完成后回收弹体，使其留在采样范围内且与甲板分离。
                    body.setLinearVelocityDp(new Vec3d(0, 1, 0));
                }
                return kotlin.Unit.INSTANCE;
            });
            physics.getWorld().attachBody(body);
            ball.set(body);
            return kotlin.Unit.INSTANCE;
        });
        double scale = cn.solarmoon.spark_core.SparkCoreConfig.getPLATFORM_CONTACT_IMPULSE_SCALE().get();
        boolean feedback = scale > 0.0;
        var start = new AtomicReference<PlatformFrame>();
        var sequence = helper.startSequence().thenWaitUntil(() -> helper.assertTrue(impulse.sum() > 0, "未发生偏心冲击"));
        if (feedback) sequence.thenWaitUntil(() -> {
            var live = a.refresh(level);
            var free = b.refresh(level);
            helper.assertTrue(live != null && free != null && live.getVelocity().y < free.getVelocity().y,
                    "VS 未发布受载船的首次响应");
        });
        // 首次响应可能只包含一个时间片。观察对照船继续自由下落后的两船运动。
        // 高速组的长甲板转动惯量大，给船体留出约 0.65 秒物理时间积累可观测的倾角。
        double fallSpeedGain = fast ? 6.5 : 1.5;
        sequence.thenExecute(() -> start.set(b.refresh(level))).thenWaitUntil(() -> {
            var free = b.refresh(level);
            helper.assertTrue(free != null && free.getVelocity().y < start.get().getVelocity().y - fallSpeedGain
                            && free.getWorldPivot().y < start.get().getWorldPivot().y - 0.25,
                    "等待对照船在冲击后继续自由下落，初速=" + start.get().getVelocity()
                            + " 当前速度=" + (free == null ? "离场" : free.getVelocity()));
        }).thenExecute(() -> {
            physics.submitImmediateTask(PPhase.PRE, () -> {
                physics.getWorld().detachBody(ball.get());
                return kotlin.Unit.INSTANCE;
            });
            PlatformFrame live = a.refresh(level);
            PlatformFrame free = b.refresh(level);
            helper.assertTrue(live != null && free != null, "动态船离场");
            var shift = live.toWorld(Vec3.atCenterOf(loaded)).subtract(initial);
            var drift = free.toWorld(Vec3.atCenterOf(control)).subtract(reference);
            double dy = shift.y - drift.y;
            double tilt = live.toWorldDirection(RIGHT).y - free.toWorldDirection(RIGHT).y;
            double dv = live.getVelocity().y - free.getVelocity().y;
            double spin = live.getAngularVelocity().z - free.getAngularVelocity().z;
            helper.assertTrue(drift.y < -0.05, "对照船没有进入自由运动");
            if (fast) helper.assertTrue(drift.x > 12 && live.getVelocity().x > 100, "双船未保持高速航行");
            if (feedback) {
                double received = -dv * mass;
                double expected = impulse.sum() * scale;
                helper.assertTrue(Math.abs(received - expected) < 0.1 * expected,
                        "船体收到的竖直冲量 " + received + " 与预期冲量 " + expected + " 不符，航行位移 " + drift);
                helper.assertTrue(dy < -1e-4 && tilt < -1e-4 && dv < -1e-4 && spin < -1e-4 && Math.abs(spin) < 1.0,
                        "载荷应使船体下沉并绕负 Z 轴转动，dy=" + dy + " tilt=" + tilt + " dv=" + dv + " spin=" + spin);
            } else {
                helper.assertTrue(Math.abs(dy) < 1e-4 && Math.abs(tilt) < 1e-4 && Math.abs(dv) < 1e-4 && Math.abs(spin) < 1e-4,
                        "关闭反馈时双船轨迹应一致");
            }
        }).thenSucceed();
    }
}
