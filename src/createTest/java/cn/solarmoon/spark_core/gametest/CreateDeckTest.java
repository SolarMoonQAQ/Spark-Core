package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.body.CollisionGroups;
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.shapes.SphereCollisionShape;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.simibubi.create.content.contraptions.IControlContraption.RotationMode;
import com.simibubi.create.content.contraptions.bearing.MechanicalBearingBlockEntity;
import com.simibubi.create.foundation.blockEntity.behaviour.scrollValue.ScrollValueBehaviour;
import com.simsilica.mathd.Vec3d;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.concurrent.atomic.AtomicBoolean;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyExtensionKt;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyEvent;
import cn.solarmoon.spark_core.util.InlineEventConsumer;

@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class CreateDeckTest {
    /**
     * 主线程装配机械轴承并旋转偏心方块。物理线程验证唯一装置刚体的承托与接触材质。
     * @param helper 独立服务端的空场地，装配或承托超时即失败
     */
    @GameTest(template = "empty_platform", batch = "sparkCreateDeck", timeoutTicks = 180)
    public static void bearingDeck(GameTestHelper helper) {
        var level = helper.getLevel();
        var base = helper.absolutePos(new BlockPos(2, 2, 2));
        var bearingBlock = BuiltInRegistries.BLOCK.get(ResourceLocation.tryParse("create:mechanical_bearing"));
        level.setBlockAndUpdate(base, bearingBlock.defaultBlockState()
                .setValue(BlockStateProperties.FACING, Direction.UP));
        level.setBlockAndUpdate(base.above(), Blocks.SLIME_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(base.above().east(), Blocks.IRON_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(base.above().west(), Blocks.OAK_SLAB.defaultBlockState());
        helper.runAfterDelay(4, () -> assemble(helper, base));
    }

    /**
     * 主线程在轴承完成动能网络初始化后启动装配。
     * @param helper 当前测试场地
     * @param base 轴承的世界方块坐标
     */
    private static void assemble(GameTestHelper helper, BlockPos base) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var local = BlockPos.ZERO.east();
        var bearing = (MechanicalBearingBlockEntity) level.getBlockEntity(base);
        // 轴承无动力时保持装配，测试结束由控制器显式拆卸。
        bearing.getBehaviour(ScrollValueBehaviour.TYPE).setValue(RotationMode.ROTATE_NEVER_PLACE.ordinal());
        bearing.assemble();
        var entity = bearing.getMovedContraption();
        helper.assertTrue(entity != null && level.isEmptyBlock(base.above().east()), "机械轴承未装配偏心铁块");
        var initial = MovingPlatforms.frameOf(entity);
        helper.assertTrue(initial != null && entity.getUUID().equals(initial.getEntityId()), "入场时应能查询装置");
        var bounds = AABB.ofSize(Vec3.atCenterOf(base.above()), 6, 4, 6);
        var ticket = MovingPlatforms.prepareTerrain(level, bounds, 200);
        var rotating = new AtomicBoolean();
        bearing.setAngle(90);
        for (int tick = 1; tick <= 4; ++tick) {
            helper.runAfterDelay(tick, () -> {
                var moving = MovingPlatforms.frameOf(entity);
                if (moving == null) return;
                var velocity = moving.velocityAt(moving.toWorld(Vec3.atCenterOf(local)));
                if (Math.abs(velocity.x + 10 * Math.PI) < 1e-4 && Math.abs(velocity.z) < 1e-4) rotating.set(true);
            });
        }
        helper.runAfterDelay(5, () -> {
            var center = entity.toGlobalVector(Vec3.atCenterOf(local), 1);
            var frame = initial.refresh(level);
            helper.assertTrue(frame != null && frame.toWorld(Vec3.atCenterOf(local)).distanceTo(center) < 1e-5
                    && initial.toWorld(Vec3.atCenterOf(local)).distanceTo(center) > 1, "装置旋转或枢轴错误 Create=" + center
                    + " Spark=" + (frame == null ? null : frame.toWorld(Vec3.atCenterOf(local)))
                    + " initial=" + initial.toWorld(Vec3.atCenterOf(local)) + " angle=" + entity.getAngle(1)
                    + " removed=" + entity.getRemovalReason() + " controller=" + level.getBlockState(base)
                    + " running=" + (bearing.getMovedContraption() != null) + " ticks=" + entity.tickCount);
            helper.assertTrue(rotating.get() && frame.velocityAt(center).lengthSqr() < 1e-8,
                    "偏心点的切向速度或停转速度错误");
            helper.assertTrue(frame.stateAt(level, local) == Blocks.IRON_BLOCK.defaultBlockState()
                    && frame.stateAt(level, local.above()) == null, "装置局部方块查询错误");
            helper.assertTrue(MovingPlatforms.intersecting(level, new AABB(center, center).inflate(0.1))
                    .stream().filter(frame::samePlatform).count() == 1, "装置索引应只命中一次");
            // 从装置包围盒外部发射长射线，检查局部遍历裁剪与世界距离。
            var from = center.add(0, 2048, 0);
            var to = center.add(0, -1, 0);
            var hit = MovingPlatforms.clip(level, from, to);
            helper.assertTrue(hit != null && local.equals(hit.getLocalPos()) && hit.getStoragePos() == null
                    && hit.getState().is(Blocks.IRON_BLOCK) && hit.resolve(level) != null
                    && hit.getLocation().distanceTo(center.add(0, 0.5, 0)) < 1e-5, "装置局部命中不符");
            helper.assertTrue(MovingPlatforms.clip(level, from, to, state -> state.is(Blocks.IRON_BLOCK)) == null,
                    "过滤器应跳过装置上的铁块");
            helper.assertTrue(!MovingPlatforms.submitImpulseAt(level, frame, center, new Vec3(0, 1, 0)),
                    "运动学装置不能接受异步冲量");
            var solved = new AtomicBoolean();
            physics.submitImmediateTask(PPhase.PRE, () -> {
                var ball = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 1f);
                ball.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
                ball.setCollideWithGroups(CollisionGroups.TERRAIN);
                ball.setPhysicsLocationDp(new Vec3d(center.x, center.y + 0.83, center.z));
                var matched = new boolean[1];
                PhysicsBodyExtensionKt.onCollideSolved(ball, event -> {
                    var surface = event.getOtherSurface();
                    var point = event.getOtherPoint();
                    if (surface != null && frame.samePlatform(surface.getFrame()) && event.getNormalImpulse() > 0
                            && local.equals(surface.contactBlock(point)) && hit.getState() == surface.stateAt(point)) {
                        matched[0] = true;
                    }
                });
                PhysicsBodyExtensionKt.onPostPhysicsTick(ball, event -> {
                    if (!matched[0]) return kotlin.Unit.INSTANCE;
                    matched[0] = false;
                    var support = MovingPlatforms.support(physics, ball);
                    if (support == null || !support.samePlatform(frame)) return kotlin.Unit.INSTANCE;
                    var world = physics.getWorld();
                    long decks = world.getRigidBodyList().stream().map(MovingPlatforms::surfaceOf)
                            .filter(surface -> surface != null && frame.samePlatform(surface.getFrame())).count();
                    if (decks != 1) return kotlin.Unit.INSTANCE;
                    var nearby = MovingPlatforms.surfacesIn(physics, AABB.ofSize(center, 0.2, 0.2, 0.2));
                    if (nearby.size() != 1 || !nearby.get(0).getFrame().samePlatform(frame)
                            || nearby.get(0).collisionTop(1.5, 0, 0.5) != 1.0
                            || nearby.get(0).collisionTop(-1e-17, 0, 0.5) != 0.5
                            || nearby.get(0).collisionTop(0.0, 0, 0.5) != 1.0
                            || !Double.isNaN(nearby.get(0).collisionTop(1.5, 1, 0.5))) return kotlin.Unit.INSTANCE;
                    physics.submitImmediateTask(PPhase.POST, () -> {
                        world.detachBody(ball);
                        solved.set(MovingPlatforms.support(physics, ball) == null);
                        return kotlin.Unit.INSTANCE;
                    });
                    return kotlin.Unit.INSTANCE;
                });
                physics.getWorld().attachBody(ball);
                return kotlin.Unit.INSTANCE;
            });
            helper.startSequence().thenWaitUntil(() -> helper.assertTrue(solved.get(), "等待装置承托和接触方块"))
                    .thenExecute(() -> {
                helper.assertTrue(ticket.isReady(), "已承托的装置应就绪");
                var structure = entity.getContraption();
                if (structure.getBlocks().get(local).state().is(Blocks.IRON_BLOCK)) {
                    structure.getBlocks().put(local, new StructureTemplate.StructureBlockInfo(
                            local, Blocks.GOLD_BLOCK.defaultBlockState(), null));
                    structure.invalidateColliders();
                    if (hit.resolve(level) != null) throw new IllegalStateException("装置失效后应立即拒绝已保存的命中");
                    helper.assertTrue(!ticket.isReady(), "装置换形期间应等待重挂载");
                }
            }).thenWaitUntil(() -> {
                helper.assertTrue(hit.resolve(level) == null, "结构更新应使保存的命中失效");
                var updated = MovingPlatforms.clip(level, from, to);
                helper.assertTrue(updated != null && updated.getState().is(Blocks.GOLD_BLOCK), "装置几何未刷新");
                helper.assertTrue(ticket.isReady(), "等待更新后的装置结构挂载");
            }).thenExecute(() -> {
                var updated = MovingPlatforms.clip(level, from, to);
                ticket.release();
                bearing.disassemble();
                helper.assertTrue(initial.refresh(level) == null && updated.resolve(level) == null
                        && MovingPlatforms.clip(level, from, to) == null, "拆卸后残留装置");
            }).thenSucceed();
        });
    }

    /**
     * 主线程连续旋转装置并切换材质、几何。物理线程每个子步检查运动和承托。
     * @param helper 独立测试场地，要求至少跨越两次结构切换
     */
    @GameTest(template = "empty_platform", batch = "sparkMovingBearing", timeoutTicks = 120)
    public static void spinningBearing(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var base = helper.absolutePos(new BlockPos(2, 2, 2));
        var local = BlockPos.ZERO.east();
        var block = BuiltInRegistries.BLOCK.get(ResourceLocation.tryParse("create:mechanical_bearing"));
        level.setBlockAndUpdate(base, block.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.UP));
        level.setBlockAndUpdate(base.above(), Blocks.SLIME_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(base.above().east(), Blocks.IRON_BLOCK.defaultBlockState());
        helper.runAfterDelay(4, () -> {
            var bearing = (MechanicalBearingBlockEntity) level.getBlockEntity(base);
            bearing.getBehaviour(ScrollValueBehaviour.TYPE).setValue(RotationMode.ROTATE_NEVER_PLACE.ordinal());
            bearing.assemble();
            var entity = bearing.getMovedContraption();
            var frame = MovingPlatforms.frameOf(entity);
            helper.assertTrue(frame != null, "装置入场失败");
            var center = frame.toWorld(Vec3.atCenterOf(BlockPos.ZERO));
            var ids = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
            var supported = java.util.concurrent.ConcurrentHashMap.<net.minecraft.world.level.block.Block>newKeySet();
            var reentered = new java.util.concurrent.atomic.AtomicBoolean();
            var speeds = new java.util.concurrent.ConcurrentLinkedQueue<Double>();
            var ball = new java.util.concurrent.atomic.AtomicReference<PhysicsRigidBody>();
            physics.submitImmediateTask(PPhase.PRE, () -> {
                var sphere = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 1f);
                sphere.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
                sphere.setCollideWithGroups(CollisionGroups.TERRAIN);
                sphere.setPhysicsLocationDp(new Vec3d(center.x, center.y + 0.75, center.z));
                sphere.setSleepingThresholds(0f, 0f);
                PhysicsBodyExtensionKt.onPostPhysicsTick(sphere, event -> {
                    for (var body : physics.getWorld().getRigidBodyList()) {
                        var surface = MovingPlatforms.surfaceOf(body);
                        if (surface == null || !frame.samePlatform(surface.getFrame())) continue;
                        double omega = surface.getFrame().getAngularVelocity().y;
                        if (speeds.isEmpty() && Math.abs(omega) < 0.01) continue;
                        if (ids.add(body.nativeId())) {
                            var type = kotlin.jvm.JvmClassMappingKt.getKotlinClass(PhysicsBodyEvent.AddToWorld.class);
                            body.getEventHandlers().computeIfAbsent(type, key -> new java.util.ArrayList<>())
                                    .add((InlineEventConsumer<PhysicsBodyEvent.AddToWorld>) added -> reentered.set(true));
                        }
                        speeds.add(omega);
                        var support = MovingPlatforms.support(physics, sphere);
                        if (support != null && frame.samePlatform(support)) supported.add(surface.stateAt(local).getBlock());
                    }
                    return kotlin.Unit.INSTANCE;
                });
                physics.getWorld().attachBody(sphere);
                ball.set(sphere);
                return kotlin.Unit.INSTANCE;
            });
            var sequence = helper.startSequence();
            for (int i = 1; i <= 16; i++) {
                int step = i;
                sequence.thenExecuteAfter(1, () -> {
                    bearing.setAngle(step * 3);
                    if (step == 6 || step == 11) {
                        var structure = entity.getContraption();
                        var next = step == 6 ? Blocks.GOLD_BLOCK : Blocks.STONE_SLAB;
                        structure.getBlocks().put(local, new StructureTemplate.StructureBlockInfo(
                                local, next.defaultBlockState(), null));
                        structure.invalidateColliders();
                    }
                });
            }
            sequence.thenExecute(() -> {
                physics.submitImmediateTask(PPhase.PRE, () -> {
                    physics.getWorld().detachBody(ball.get());
                    return kotlin.Unit.INSTANCE;
                });
                bearing.disassemble();
                helper.assertTrue(!reentered.get(), "换形时重复触发装置入场事件");
                helper.assertTrue(ids.size() == 1 && speeds.size() >= 12, "结构更新不应更换装置刚体");
                helper.assertTrue(speeds.stream().allMatch(v -> Math.abs(v - Math.PI / 3) < 1e-4),
                        "转动时换材质或形状出现零速、尖峰或反向");
                helper.assertTrue(supported.containsAll(java.util.List.of(Blocks.IRON_BLOCK, Blocks.GOLD_BLOCK, Blocks.STONE_SLAB)),
                        "未在全部结构样本上获得承托");
            }).thenSucceed();
        });
    }
}
