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
import com.jme3.bullet.collision.ManifoldPoints;
import com.jme3.bullet.collision.PersistentManifolds;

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
    @GameTest(template = "empty_platform", batch = "sparkFastDeck", timeoutTicks = 200)
    public static void fastDeck(GameTestHelper helper) {
        launch(helper, true);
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
            PhysicsBodyExtensionKt.onPostPhysicsTick(body, ev -> {
                var support = MovingPlatforms.support(physics, body);
                if (support != null && support.samePlatform(a)) {
                    // 求解完成后回收弹体，使其留在采样范围内且与甲板分离。
                    body.setLinearVelocityDp(new Vec3d(0, 1, 0));
                    // 水平甲板的法向冲量给出竖直动量变化，独立核对 VS 实际接收的总量。
                    for (long pair : physics.getWorld().listManifoldIds()) {
                        if (PersistentManifolds.getBodyAId(pair) != body.nativeId()
                                && PersistentManifolds.getBodyBId(pair) != body.nativeId()) continue;
                        for (int i = 0; i < PersistentManifolds.countPoints(pair); i++) {
                            impulse.add(ManifoldPoints.getAppliedImpulse(PersistentManifolds.getPointId(pair, i)));
                        }
                    }
                }
                return kotlin.Unit.INSTANCE;
            });
            physics.getWorld().attachBody(body);
            ball.set(body);
            return kotlin.Unit.INSTANCE;
        });
        boolean feedback = cn.solarmoon.spark_core.SparkCoreConfig.getPLATFORM_FEEDBACK().get();
        var start = new AtomicReference<PlatformFrame>();
        var sequence = helper.startSequence().thenWaitUntil(() -> helper.assertTrue(impulse.sum() > 0, "未发生偏心冲击"));
        if (feedback) sequence.thenWaitUntil(() -> {
            var live = a.refresh(level);
            var free = b.refresh(level);
            helper.assertTrue(live != null && free != null && live.getVelocity().y < free.getVelocity().y,
                    "VS 未发布受载船的首次响应");
        });
        // 首次响应可能只包含一个时间片。观察对照船继续自由下落后的两船运动。
        sequence.thenExecute(() -> start.set(b.refresh(level))).thenWaitUntil(() -> {
            var free = b.refresh(level);
            helper.assertTrue(free != null && free.getVelocity().y < start.get().getVelocity().y - 1.5
                            && free.getWorldPivot().y < start.get().getWorldPivot().y - 0.25,
                    "等待对照船在冲击后继续自由下落");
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
                helper.assertTrue(Math.abs(received - impulse.sum()) < 0.1 * impulse.sum(),
                        "船体收到的竖直冲量 " + received + " 与接触冲量 " + impulse.sum() + " 不符，航行位移 " + drift);
                helper.assertTrue(dy < -1e-4 && tilt < -1e-4 && dv < -1e-4 && spin < -1e-4 && Math.abs(spin) < 1.0,
                        "载荷应使船体下沉并绕负 Z 轴转动，dy=" + dy + " tilt=" + tilt + " dv=" + dv + " spin=" + spin);
            } else {
                helper.assertTrue(Math.abs(dy) < 1e-4 && Math.abs(tilt) < 1e-4 && Math.abs(dv) < 1e-4 && Math.abs(spin) < 1e-4,
                        "关闭反馈时双船轨迹应一致");
            }
        }).thenSucceed();
    }
}
