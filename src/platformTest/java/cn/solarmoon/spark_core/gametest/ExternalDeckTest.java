package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.body.CollisionGroups;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyExtensionKt;
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms;
import cn.solarmoon.spark_core.physics.platform.PlatformContacts;
import cn.solarmoon.spark_core.physics.platform.PlatformHit;
import cn.solarmoon.spark_core.physics.platform.PlatformReactions;
import cn.solarmoon.spark_core.physics.terrain.BlockPhysicsData;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.shapes.SphereCollisionShape;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.simsilica.mathd.Vec3d;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider;

@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class ExternalDeckTest {
    /**
     * 服务端主线程装配铁块并检查存储坐标，物理线程验证动态球体获得该甲板的支撑。
     *
     * @param helper 独立测试世界的空场地，超时即失败
     */
    @GameTest(template = "empty_platform", batch = "sparkRealDeck", timeoutTicks = 180)
    public static void assembledDeck(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        helper.assertTrue(MovingPlatforms.isAvailable(), "缺少平台适配");
        for (int x = 1; x <= 3; x++) {
            for (int z = 1; z <= 3; z++) helper.setBlock(x, 0, z, Blocks.STONE);
        }
        helper.setBlock(2, 1, 2, Blocks.IRON_BLOCK);
        var anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        var center = Vec3.atCenterOf(anchor);
        var ship = org.valkyrienskies.mod.common.assembly.ShipAssembler.assembleToShip(level, java.util.Set.of(anchor), 1.0);
        ship.setStatic(true);
        var yard = ship.getWorldToShip().transformPosition(new org.joml.Vector3d(center.x, center.y, center.z));
        var localDeck = BlockPos.containing(yard.x, yard.y, yard.z);
        var deckChunk = new net.minecraft.world.level.ChunkPos(localDeck);
        level.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.PORTAL, deckChunk, 2, localDeck);
        // 无玩家测试服由夹具加载船厂区块，模拟玩家附近的已加载舰船。
        level.getChunkAt(localDeck);
        var body = new java.util.concurrent.atomic.AtomicReference<PhysicsRigidBody>();
        var solved = new java.util.concurrent.atomic.AtomicBoolean();
        var supportedWithoutFeedback = new java.util.concurrent.atomic.AtomicBoolean();
        var ids = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
        var gold = new java.util.concurrent.atomic.AtomicBoolean();
        var first = new java.util.concurrent.atomic.AtomicReference<PlatformHit>();
        helper.startSequence().thenWaitUntil(() -> {
            var hit = MovingPlatforms.clip(level, center.add(0, 2048, 0), center.add(0, -1.2, 0));
            helper.assertTrue(hit != null && hit.getState().getBlock() == Blocks.IRON_BLOCK,
                    "未命中已装配的铁块 " + center);
            first.set(hit);
        }).thenExecute(() -> {
            var hit = first.get();
            helper.assertTrue(hit.getLocalPos().equals(hit.getStoragePos()) && hit.getFrame().getEntityId() == null,
                    "区块平台必须具有存储坐标");
            var storage = new net.minecraft.world.level.ChunkPos(hit.getStoragePos());
            helper.assertTrue(MovingPlatforms.isStorage(level, storage.x, storage.z)
                    && !MovingPlatforms.isStorage(level, anchor.getX() >> 4, anchor.getZ() >> 4), "存储区与普通区块分类错误");
            var frame = MovingPlatforms.frameAt(level, hit.getStoragePos());
            helper.assertTrue(frame != null && hit.getFrame().getId().equals(frame.getId()), "方块归属不符");
            helper.assertTrue(frame.toWorld(hit.getLocalHit().getLocation()).distanceTo(hit.getLocation()) < 1e-5, "命中点往返变换误差过大");
            var origin = center.add(0, 3, 0);
            var wall = new BlockHitResult(center.add(0, 2, 0), Direction.UP, anchor.above(), false);
            var floor = new BlockHitResult(center.add(0, -0.5, 0), Direction.UP, anchor.below(), false);
            var tied = new BlockHitResult(hit.getLocation(), Direction.UP, anchor, false);
            helper.assertTrue(MovingPlatforms.clipBefore(level, origin, wall) == null, "近处墙面应遮挡甲板");
            helper.assertTrue(MovingPlatforms.clipBefore(level, origin, tied) == null, "等距时保留已有命中");
            var nearer = MovingPlatforms.clipBefore(level, origin, floor);
            helper.assertTrue(nearer != null && nearer.getStoragePos().equals(hit.getStoragePos()), "甲板应遮挡地面");
            helper.assertTrue(MovingPlatforms.clipBefore(level, origin, floor, state -> state.is(Blocks.IRON_BLOCK)) == null,
                    "过滤条件应作用于平台方块");
            var fresh = frame.refresh(level);
            helper.assertTrue(fresh != null && fresh.samePlatform(frame), "不能按平台身份刷新");
            helper.assertTrue(hit.resolve(level) != null, "当前命中应能复核");
            helper.assertTrue(frame.stateAt(level, hit.getLocalPos()) == hit.getState(), "局部方块与射线命中不一致");
            var other = level.getServer().getLevel(net.minecraft.world.level.Level.NETHER);
            helper.assertTrue(other != null && frame.refresh(other) == null && hit.resolve(other) == null,
                    "其他维度不能解析本次命中");
            physics.submitImmediateTask(PPhase.PRE, () -> {
                var ball = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 1f);
                ball.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
                ball.setCollideWithGroups(CollisionGroups.TERRAIN);
                var p = hit.getLocation();
                ball.setPhysicsLocationDp(new Vec3d(p.x, p.y + 0.33, p.z));
                ball.setSleepingThresholds(0f, 0f);
                // 用独立队列读取本步真实接触点，避免 VS 异步领取使空队列断言误通过。
                var contacts = new PlatformContacts();
                var feedback = new PlatformReactions();
                PhysicsBodyExtensionKt.onCollideSolved(ball, event -> {
                    var surface = MovingPlatforms.surfaceOf(event.getO2());
                    if (surface != null && frame.samePlatform(surface.getFrame())) {
                        var point = event.getO2Point();
                        contacts.read(surface, ball, point.getIndex() == 0, point.getId(), feedback);
                    }
                    return kotlin.Unit.INSTANCE;
                });
                PhysicsBodyExtensionKt.onPostPhysicsTick(ball, event -> {
                    var support = MovingPlatforms.support(physics, ball);
                    var observed = contacts.support(ball);
                    contacts.beginStep();
                    if (support == null || !support.samePlatform(frame) || observed == null
                            || !observed.samePlatform(frame)) return kotlin.Unit.INSTANCE;
                    for (var otherBody : physics.getWorld().getRigidBodyList()) {
                        var surface = MovingPlatforms.surfaceOf(otherBody);
                        if (surface == null || !frame.samePlatform(surface.getFrame())) continue;
                        var state = surface.stateAt(hit.getLocalPos());
                        if (state == null) continue;
                        if (state.is(Blocks.IRON_BLOCK)) {
                            if (ids.add(otherBody.nativeId())) {
                                feedback.publish();
                                supportedWithoutFeedback.set(feedback.take(frame.getDimension(), 0.05).isEmpty());
                            }
                            solved.set(true);
                        }
                        if (state.is(Blocks.GOLD_BLOCK)) gold.set(true);
                    }
                    return kotlin.Unit.INSTANCE;
                });
                physics.getWorld().attachBody(ball);
                body.set(ball);
                return kotlin.Unit.INSTANCE;
            });
        }).thenWaitUntil(() -> helper.assertTrue(solved.get(), "等待平台支撑"))
          .thenExecuteAfter(5, () -> solved.set(false))
          .thenWaitUntil(() -> helper.assertTrue(solved.get(), "连续采样后失去承托"))
          .thenExecute(() -> {
            helper.assertTrue(supportedWithoutFeedback.get(), "静态船必须保留承托且不向反馈队列发布冲量");
            helper.assertTrue(ids.size() == 1, "稳定承托期间重建了平台刚体 " + ids);
            var hit = first.get();
            var origin = center.add(0, 3, 0);
            var floor = new BlockHitResult(center.add(0, -0.5, 0), Direction.UP, anchor.below(), false);
            level.setBlockAndUpdate(hit.getStoragePos(), Blocks.GOLD_BLOCK.defaultBlockState());
            helper.assertTrue(hit.resolve(level) == null, "完整方块互换应使已保存的命中失效");
            var updated = MovingPlatforms.clipBefore(level, origin, floor);
            helper.assertTrue(updated != null && updated.getState().is(Blocks.GOLD_BLOCK), "应命中同一平台上的新方块");
        }).thenWaitUntil(() -> helper.assertTrue(gold.get(), "几何失效后未读取到金块接触材质"))
                .thenExecute(() -> {
                    var index = physics.getTerrainManager().getChunkHeightIndex();
                    var storage = new net.minecraft.world.level.ChunkPos(first.get().getStoragePos());
                    helper.assertTrue(!index.hasChunk(storage) && !index.toPersistentMap().containsKey(storage.toLong()),
                            "平台存储区块进入普通高程索引");
                    physics.submitImmediateTask(PPhase.POST, () -> {
                        physics.getWorld().detachBody(body.get());
                        return kotlin.Unit.INSTANCE;
                    });
                }).thenSucceed();
    }

    /**
     * 主线程装配密封舱和露天甲板，物理线程在两处真实承托点读取同种材质的湿滑系数。
     * @param helper 隔离的测试世界
     */
    @GameTest(template = "empty_platform", batch = "sparkSealedDeck", timeoutTicks = 140)
    public static void sealedDeck(GameTestHelper helper) {
        var level = helper.getLevel();
        var inside = new BlockPos(5, 92, 7);
        var outside = inside.east(2);
        level.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.PORTAL,
                new net.minecraft.world.level.ChunkPos(inside), 2, inside);
        level.getChunkAt(inside);
        var hull = new java.util.HashSet<BlockPos>();
        for (var p : BlockPos.betweenClosed(inside.offset(-1, -1, -1), inside.offset(1, 1, 1))) {
            if (!p.equals(inside)) hull.add(p.immutable());
        }
        hull.add(outside.below());
        for (var block : hull) level.setBlockAndUpdate(block, Blocks.IRON_BLOCK.defaultBlockState());
        var ship = org.valkyrienskies.mod.common.assembly.ShipAssembler.assembleToShip(level, hull, 1.0);
        ship.setStatic(true);
        ship.getActiveChunksSet().forEach((x, z) -> {
            level.setChunkForced(x, z, true);
            level.getChunk(x, z);
        });
        level.setBlockAndUpdate(inside, Blocks.WATER.defaultBlockState());
        level.setBlockAndUpdate(outside, Blocks.WATER.defaultBlockState());
        var physics = SparkLevel.getPhysicsLevel(level);
        var material = new BlockPhysicsData(0.7f, 1f, 0.3f, 0.125f, 0.5f);
        var balls = new java.util.ArrayList<PhysicsRigidBody>();
        var slip = new java.util.concurrent.ConcurrentHashMap<BlockPos, Float>();
        helper.startSequence().thenWaitUntil(() -> {
            var center = Vec3.atCenterOf(inside);
            helper.assertTrue(MovingPlatforms.clip(level, center, center.add(0, -1, 0)) != null, "等待舱底装载");
        }).thenExecute(() -> {
            var center = Vec3.atCenterOf(inside);
            var deck = MovingPlatforms.clip(level, center, center.add(0, -1, 0)).getFrame();
            physics.submitImmediateTask(PPhase.PRE, () -> {
                for (var pos : java.util.List.of(inside, outside)) {
                    var ball = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 1f);
                    ball.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
                    ball.setCollideWithGroups(CollisionGroups.TERRAIN);
                    ball.setPhysicsLocationDp(new Vec3d(pos.getX() + 0.5, pos.getY() + 0.32, pos.getZ() + 0.5));
                    ball.setSleepingThresholds(0f, 0f);
                    PhysicsBodyExtensionKt.onPostPhysicsTick(ball, event -> {
                        var support = MovingPlatforms.support(physics, ball);
                        if (support != null && deck.samePlatform(support)
                                && physics.isSubmerged(pos.getX() + 0.5, pos.getY() + 0.001, pos.getZ() + 0.5)) {
                            for (var body : physics.getWorld().getRigidBodyList()) {
                                var surface = MovingPlatforms.surfaceOf(body);
                                if (surface == null || !deck.samePlatform(surface.getFrame())) continue;
                                var local = BlockPos.containing(support.toLocal(Vec3.atCenterOf(pos.below())));
                                if (surface.stateAt(local) != null) {
                                    slip.put(pos, surface.slipAt(pos.below(), material));
                                    break;
                                }
                            }
                        }
                        return kotlin.Unit.INSTANCE;
                    });
                    physics.getWorld().attachBody(ball);
                    balls.add(ball);
                }
                return kotlin.Unit.INSTANCE;
            });
        }).thenWaitUntil(() -> helper.assertTrue(slip.getOrDefault(inside, -1f) == material.getBaseSlip()
                && slip.getOrDefault(outside, -1f) == material.getBaseSlip() + material.getSlipFactor(),
                "水下舱内外的实际承托面湿滑系数错误 " + slip))
          .thenExecute(() -> {
            physics.submitImmediateTask(PPhase.POST, () -> {
                balls.forEach(physics.getWorld()::detachBody);
                return kotlin.Unit.INSTANCE;
            });
        }).thenSucceed();
    }

    /** 主线程验证 VS 拖拽开关只影响 Bullet 位移权威的刚体实体。 */
    @GameTest(template = "empty_platform", batch = "sparkDrag")
    public static void shipDrag(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var body = new java.util.concurrent.atomic.AtomicReference<PhysicsRigidBody>();
        var rigid = new cn.solarmoon.spark_core.physics.body.RigidBodyEntity(net.minecraft.world.entity.EntityType.ARMOR_STAND, level) {
            @Override public PhysicsRigidBody getBody() {
                return body.get();
            }
            @Override public void setPos(double x, double y, double z) {
                setPosRaw(x, y, z);
            }
        };
        var vanilla = net.minecraft.world.entity.EntityType.ARMOR_STAND.create(level);
        var drag = (IEntityDraggingInformationProvider) rigid;
        helper.assertTrue(drag.vs$shouldDrag(), "未接管时应保留 VS 拖拽");
        helper.assertTrue(((IEntityDraggingInformationProvider) vanilla).vs$shouldDrag(), "普通实体应保留 VS 拖拽");
        var center = Vec3.atCenterOf(helper.absolutePos(new BlockPos(2, 3, 2)));
        physics.submitImmediateTask(PPhase.PRE, () -> {
            var ball = new PhysicsRigidBody(new SphereCollisionShape(0.25f), 1f);
            ball.setPhysicsLocationDp(new Vec3d(center.x, center.y, center.z));
            ball.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
            ball.setCollideWithGroups(CollisionGroups.TERRAIN);
            body.set(ball);
            PhysicsBodyExtensionKt.setOwner(ball, rigid);
            physics.getWorld().attachBody(ball);
            return kotlin.Unit.INSTANCE;
        });
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(!drag.vs$shouldDrag(), "接管后应停止 VS 拖拽"))
                .thenExecute(() -> physics.submitImmediateTask(PPhase.PRE, () -> {
                    body.get().setCollideWithGroups(CollisionGroups.PHYSICS_BODY);
                    return kotlin.Unit.INSTANCE;
                }))
                .thenWaitUntil(() -> helper.assertTrue(drag.vs$shouldDrag(), "关闭地形碰撞后应恢复 VS 拖拽"))
                .thenExecute(() -> physics.submitImmediateTask(PPhase.POST, () -> {
                    physics.getWorld().detachBody(body.get());
                    PhysicsBodyExtensionKt.setOwner(body.get(), null);
                    return kotlin.Unit.INSTANCE;
                })).thenSucceed();
    }
}
