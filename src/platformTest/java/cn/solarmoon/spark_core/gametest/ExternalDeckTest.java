package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.body.CollisionGroups;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyExtensionKt;
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms;
import cn.solarmoon.spark_core.physics.platform.PlatformContacts;
import cn.solarmoon.spark_core.physics.platform.PlatformHit;
import cn.solarmoon.spark_core.physics.platform.PlatformSurface;
import cn.solarmoon.spark_core.physics.platform.PlatformTerrainTicket;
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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider;

@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class ExternalDeckTest {
    /**
     * 主线程在无载具时预约横跨多个存储节的甲板，物理线程验证前方台阶和非半格形状。
     * @param helper 隔离的测试世界
     */
    @GameTest(template = "empty_platform", batch = "sparkPreparedDeck", timeoutTicks = 180)
    public static void preparedDeck(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var anchor = new BlockPos(104, 48, 8);
        var center = Vec3.atCenterOf(anchor);
        var bounds = AABB.ofSize(center, 22, 6, 4);
        var blocks = new java.util.ArrayList<BlockPos>();
        for (int dx = -9; dx <= 9; dx++) {
            var pos = anchor.east(dx);
            level.getChunkAt(pos);
            level.setBlockAndUpdate(pos.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(pos, Blocks.IRON_BLOCK.defaultBlockState());
            blocks.add(pos);
        }
        var stairs = anchor.east(9).above();
        var rod = anchor.west(9).above();
        level.setBlockAndUpdate(stairs, Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(net.minecraft.world.level.block.StairBlock.FACING, Direction.EAST));
        level.setBlockAndUpdate(rod, Blocks.END_ROD.defaultBlockState()
                .setValue(net.minecraft.world.level.block.EndRodBlock.FACING, Direction.EAST));
        blocks.add(stairs);
        blocks.add(rod);
        var ship = org.valkyrienskies.mod.common.assembly.ShipAssembler.assembleToShip(level, java.util.Set.copyOf(blocks), 1.0);
        ship.setStatic(true);
        ship.getActiveChunksSet().forEach((x, z) -> {
            var pos = new net.minecraft.world.level.ChunkPos(x, z);
            level.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.PORTAL, pos, 2, pos.getMiddleBlockPosition(48));
            level.getChunk(x, z);
        });
        var p = ship.getWorldToShip().transformPosition(new org.joml.Vector3d(center.x, center.y, center.z));
        var local = BlockPos.containing(p.x, p.y, p.z);
        var east = local.east(9).above();
        var west = local.west(9).above();
        var checked = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<kotlin.Unit>>();
        var tickets = new PlatformTerrainTicket[2];
        var start = new long[1];
        Runnable verify = () -> {
            try {
                checked.get().join();
            } catch (java.util.concurrent.CompletionException error) {
                helper.fail(error.getCause().toString());
            }
        };
        helper.startSequence().thenWaitUntil(() -> {
            var frame = MovingPlatforms.frameAt(level, local);
            helper.assertTrue(frame != null && frame.stateAt(level, east) != null && frame.stateAt(level, west) != null,
                    "等待甲板两端的存储区块");
        }).thenExecute(() -> {
            start[0] = level.getGameTime();
            tickets[0] = MovingPlatforms.prepareTerrain(level, bounds, 20);
            tickets[1] = MovingPlatforms.prepareTerrain(level, bounds.move(1e-12, 0, 0), 80);
            helper.assertTrue(!tickets[0].isReady(), "预约不能在首次采样前报告就绪");
        }).thenWaitUntil(() -> helper.assertTrue(tickets[0].isReady(), "等待甲板预热"))
          .thenExecute(() -> {
            var frame = MovingPlatforms.frameAt(level, local);
            helper.assertTrue(frame != null && tickets[0].renew(1) && tickets[0].isReady(), "短期续约应保留就绪状态");
            helper.assertTrue(tickets[1].isReady(), "重叠预约未共用挂载结果");
            tickets[1].release();
            tickets[1].release();
            helper.assertTrue(!tickets[1].isReady() && tickets[0].isReady(), "释放一张预约影响其他调用者");
            checked.set(physics.submitImmediateTaskFuture(PPhase.PRE, () -> {
                var result = new java.util.ArrayList<PlatformSurface>();
                MovingPlatforms.surfacesIn(physics, bounds, result);
                if (result.size() != 1 || !frame.samePlatform(result.get(0).getFrame())) {
                    throw new IllegalStateException("物理范围查询未按平台去重 " + result);
                }
                var surface = result.get(0);
                var rodState = surface.stateAt(west);
                if (surface.stateAt(east) != Blocks.OAK_STAIRS.defaultBlockState()
                        .setValue(net.minecraft.world.level.block.StairBlock.FACING, Direction.EAST)
                        || rodState == null || !rodState.is(Blocks.END_ROD)) {
                    throw new IllegalStateException("跨节查询未取得两端的方块");
                }
                int y = east.getY();
                if (surface.collisionTop(east.getX() + 0.25, y, east.getZ() + 0.25) != y + 0.5
                        || surface.collisionTop(east.getX() + 0.75, y, east.getZ() + 0.25) != y + 1.0
                        || surface.collisionTop(west.getX() + 0.1, y, west.getZ() + 0.5) != y + 0.625
                        || !Double.isNaN(surface.collisionTop(west.getX() + 0.5, y, west.getZ() + 0.1))
                        || !Double.isNaN(surface.collisionTop(east.getX() + 0.75, y + 1, east.getZ() + 0.25))) {
                    throw new IllegalStateException("阶梯或水平末地烛的格内采样错误");
                }
                MovingPlatforms.surfacesIn(physics, bounds.move(0, 15, 0), result);
                if (!result.isEmpty()) throw new IllegalStateException("范围外仍返回平台");
                return kotlin.Unit.INSTANCE;
            }));
          }).thenWaitUntil(() -> helper.assertTrue(checked.get().isDone(), "等待跨节采样"))
          .thenExecute(verify)
          .thenExecute(() -> {
              level.setBlockAndUpdate(east, Blocks.OAK_SLAB.defaultBlockState());
              MovingPlatforms.invalidate(level, east);
              helper.assertTrue(!tickets[0].isReady(), "脏节应等待重挂载");
          }).thenWaitUntil(() -> helper.assertTrue(tickets[0].isReady(), "等待脏节重新挂载"))
          .thenExecute(() -> checked.set(physics.submitImmediateTaskFuture(PPhase.PRE, () -> {
              var result = MovingPlatforms.surfacesIn(physics, bounds);
              if (result.size() != 1 || result.get(0).collisionTop(
                      east.getX() + 0.75, east.getY(), east.getZ() + 0.25) != east.getY() + 0.5) {
                  throw new IllegalStateException("半砖换形后读取到错误的顶高");
              }
              return kotlin.Unit.INSTANCE;
          }))).thenWaitUntil(() -> helper.assertTrue(checked.get().isDone(), "等待半砖采样"))
          .thenExecute(verify)
          .thenWaitUntil(() -> helper.assertTrue(tickets[0].isExpired(), "等待预约按游戏刻到期"))
          .thenExecute(() -> helper.assertTrue(level.getGameTime() - start[0] == 21 && !tickets[0].isReady()
                  && !tickets[0].renew(5), "预约期限或失效语义错误"))
          .thenExecuteAfter(2, () -> checked.set(physics.submitImmediateTaskFuture(PPhase.PRE, () -> {
              if (!MovingPlatforms.surfacesIn(physics, bounds).isEmpty()) {
                  throw new IllegalStateException("预约到期后无载具的甲板应离场");
              }
              return kotlin.Unit.INSTANCE;
          }))).thenWaitUntil(() -> helper.assertTrue(checked.get().isDone(), "等待甲板离场"))
          .thenExecute(verify)
          .thenSucceed();
    }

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
                    var surface = event.getOtherSurface();
                    if (surface != null && frame.samePlatform(surface.getFrame())) {
                        var point = event.getOtherPoint();
                        contacts.read(surface, ball, point.getIndex() == 0, ((cn.solarmoon.spark_core.physics.body.ManifoldPoint) point).getId(), feedback);
                    }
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

    /**
     * 验证 VS2 区块平台微体素闭环：物理线程预测雕刻与同刻 Read-Your-Own-Writes 穿透、主线程射线穿孔、
     * {@code walkStorageSlices} 跳过孔洞，以及半格碰撞变化自动触发 {@code PlatformSection} 碰撞体重建。
     */
    @GameTest(template = "empty_platform", batch = "sparkCarvedDeck", timeoutTicks = 200)
    public static void carvedPlatformVoxels(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var anchor = new BlockPos(136, 48, 8);
        var center = Vec3.atCenterOf(anchor);
        var bounds = AABB.ofSize(center, 10, 6, 6);
        level.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.PORTAL,
                new net.minecraft.world.level.ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);
        var blocks = new java.util.HashSet<BlockPos>();
        for (int dx = -1; dx <= 1; dx++) {
            var pos = anchor.east(dx);
            level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            blocks.add(pos);
        }
        var ship = org.valkyrienskies.mod.common.assembly.ShipAssembler.assembleToShip(level, blocks, 1.0);
        ship.setStatic(true);
        ship.getActiveChunksSet().forEach((x, z) -> {
            var cp = new net.minecraft.world.level.ChunkPos(x, z);
            level.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.PORTAL, cp, 2, cp.getMiddleBlockPosition(48));
            level.getChunk(x, z);
        });
        var p = ship.getWorldToShip().transformPosition(new org.joml.Vector3d(center.x, center.y, center.z));
        var local = BlockPos.containing(p.x, p.y, p.z);
        var eastLocal = local.east();
        var ticket = new PlatformTerrainTicket[1];
        var checked = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<kotlin.Unit>>();
        Runnable verify = () -> {
            try {
                checked.get().join();
            } catch (java.util.concurrent.CompletionException error) {
                helper.fail(error.getCause().toString());
            }
        };

        helper.startSequence().thenWaitUntil(() -> {
            var frame = MovingPlatforms.frameAt(level, local);
            helper.assertTrue(frame != null && frame.stateAt(level, local) != null
                    && frame.stateAt(level, eastLocal) != null, "等待 VS2 船体存储区块就绪");
        }).thenExecute(() -> {
            ticket[0] = MovingPlatforms.prepareTerrain(level, bounds, 120);
        }).thenWaitUntil(() -> helper.assertTrue(ticket[0].isReady(), "等待平台地形挂载"))
          .thenExecute(() -> {
            // 1) 物理线程在 local 打通沿 Z 的微体素通孔，并同刻验证 Read-Your-Own-Writes 穿透
            checked.set(physics.submitImmediateTaskFuture(PPhase.PRE, () -> {
                var surfaces = MovingPlatforms.surfacesIn(physics, bounds);
                if (surfaces.size() != 1 || !(surfaces.get(0) instanceof cn.solarmoon.spark_core.physics.platform.PlatformSection section)) {
                    throw new IllegalStateException("未取得唯一 PlatformSection: " + surfaces);
                }
                var voxels = physics.getTerrainVoxels();
                var holeStart = new Vec3(local.getX() + 0.5, local.getY() + 0.5, local.getZ() - 0.1);
                var holeEnd = new Vec3(local.getX() + 0.5, local.getY() + 0.5, local.getZ() + 1.1);
                var carved = voxels.carvePlatformCone(section, holeStart, holeEnd, 0.22f, 0.22f,
                        io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile.CLEAN);
                if (carved.newlyCarvedVoxels() <= 0 || carved.collapsedBlocks() != 0) {
                    throw new IllegalStateException("物理线程平台通孔雕刻异常: " + carved);
                }
                boolean[] hitThroughHole = {false};
                voxels.walkPlatformSolidSlices(section, holeStart, holeEnd, 0f, slice -> {
                    hitThroughHole[0] = true;
                    return false;
                });
                if (hitThroughHole[0]) {
                    throw new IllegalStateException("物理线程同刻 Read-Your-Own-Writes 应穿过刚挖出的通孔");
                }
                return kotlin.Unit.INSTANCE;
            }));
        }).thenWaitUntil(() -> helper.assertTrue(checked.get().isDone(), "等待物理线程雕刻"))
          .thenExecute(verify)
          .thenWaitUntil(() -> helper.assertTrue(
                  io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage.hasDamage(level, local),
                  "等待主线程排空并合入平台微体素空洞"))
          .thenExecute(() -> {
            // 2) 验证主线程 MovingPlatforms.clip 与 walkStorageSlices 均穿过 16³ 孔洞
            var frame = MovingPlatforms.frameAt(level, local);
            helper.assertTrue(frame != null, "船体应仍在场");
            var wStart = frame.toWorld(new Vec3(local.getX() + 0.5, local.getY() + 0.5, local.getZ() - 0.6));
            var wEnd = frame.toWorld(new Vec3(local.getX() + 0.5, local.getY() + 0.5, local.getZ() + 1.6));
            var hit = MovingPlatforms.clip(level, wStart, wEnd);
            helper.assertTrue(hit == null || !hit.getLocalPos().equals(local),
                    "主线程 MovingPlatforms.clip 应穿透 16³ 弹孔，实际命中=" + (hit == null ? "null" : hit.getLocalPos()));

            boolean[] sawHoleBlock = {false};
            MovingPlatforms.walkStorageSlices(level, wStart, wEnd, 0f, (f, off, ls, le, slice) -> {
                if (slice.blockPos(0).equals(local)) sawHoleBlock[0] = true;
                return true;
            });
            helper.assertTrue(!sawHoleBlock[0], "主线程 walkStorageSlices 应跳过已挖通的中心孔道");

            // 3) 削掉 eastLocal 上半层触发 2×2×2 半格碰撞变更，验证 PlatformTerrain 自动失效并重建碰撞体
            var halfCarved = io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage.carveSphereInBlock(
                    level, eastLocal,
                    new Vec3(eastLocal.getX() + 0.5, eastLocal.getY() + 1.05, eastLocal.getZ() + 0.5),
                    0.85f, io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile.CLEAN);
            helper.assertTrue(halfCarved.newlyCarvedVoxels() > 1500 && halfCarved.collapsedBlocks() == 0,
                    "eastLocal 应削掉上半层且不崩塌: " + halfCarved);
        }).thenWaitUntil(() -> helper.assertTrue(ticket[0].isReady(), "等待半格碰撞变化触发 PlatformTerrain 重建"))
          .thenExecute(() -> {
            checked.set(physics.submitImmediateTaskFuture(PPhase.PRE, () -> {
                var surfaces = MovingPlatforms.surfacesIn(physics, bounds);
                if (surfaces.size() != 1) throw new IllegalStateException("重建后平台数量异常: " + surfaces.size());
                double top = surfaces.get(0).collisionTop(
                        eastLocal.getX() + 0.5, eastLocal.getY(), eastLocal.getZ() + 0.5);
                if (Math.abs(top - (eastLocal.getY() + 0.5)) > 1e-4) {
                    throw new IllegalStateException("削掉上半层后 PlatformSection 碰撞顶高应降至 y+0.5，实际=" + top);
                }
                return kotlin.Unit.INSTANCE;
            }));
        }).thenWaitUntil(() -> helper.assertTrue(checked.get().isDone(), "等待物理线程校验重建后的半格碰撞顶高"))
          .thenExecute(verify)
          .thenExecute(() -> ticket[0].release())
          .thenSucceed();
    }
}
