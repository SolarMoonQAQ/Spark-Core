package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.SparkCoreConfig;
import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.event.PhysicsInputEvent;
import cn.solarmoon.spark_core.event.PhysicsSnapshotReadyEvent;
import cn.solarmoon.spark_core.physics.PhysicsHost;
import cn.solarmoon.spark_core.physics.body.CollisionGroups;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyEvent;
import cn.solarmoon.spark_core.physics.body.PhysicsBodyExtensionKt;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.level.PhysicsLevelState;
import cn.solarmoon.spark_core.physics.level.PhysicsWorld;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import cn.solarmoon.spark_core.util.InlineEventConsumer;
import cn.solarmoon.spark_core.util.PPhase;
import com.jme3.bullet.collision.PhysicsCollisionObject;
import com.jme3.bullet.collision.shapes.BoxCollisionShape;
import com.jme3.bullet.objects.PhysicsGhostObject;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.bullet.util.NativeLibrary;
import com.simsilica.mathd.Vec3d;
import kotlin.jvm.JvmClassMappingKt;
import kotlin.Unit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class SparkPhysicsLifecycleGameTest {

    /** 第三刻的最后一个 POST 必须在同一刻的游戏逻辑之前完成。 */
    @GameTest(template = "empty_platform", batch = "sparkPhysicsLifecycle", timeoutTicks = 200)
    public static void physicsRoundCompletesBeforeGameLogic(GameTestHelper helper) {
        PhysicsLevel physics = SparkLevel.getPhysicsLevel(helper.getLevel());
        boolean lockstep = helper.getLevel().getServer() instanceof GameTestServer
                && SparkCoreConfig.getBLOCKING_GAME_TEST_PHYSICS().get();
        helper.assertTrue(physics.getLockstep() == lockstep, "同步步进应只由测试服配置开启");
        int start = physics.getTickCount();
        int steps = 3 * physics.getBaseStep();
        var post = physics.submitDelayedTaskFuture(PPhase.POST, steps, () -> Unit.INSTANCE);
        if (!lockstep) {
            helper.succeedWhen(() -> helper.assertTrue(post.getNow(null) == Unit.INSTANCE, "等待异步物理任务"));
            return;
        }
        helper.runAfterDelay(3, () -> {
            helper.assertTrue(physics.getSkippedRequests() == 0, "同步步进不能丢弃请求");
            helper.assertTrue(physics.getTickCount() == start + steps, "三个游戏刻必须完整推进三轮物理");
            helper.assertTrue(physics.getState().getValue() == PhysicsLevelState.IDLE, "游戏逻辑开始前物理应已空闲");
            helper.assertTrue(post.getNow(null) == Unit.INSTANCE, "最后一个 POST 任务应已完成");
            helper.succeed();
        });
    }

    /**
     * 主线程在输入事件中沿 Z 轴移动实体，在就绪事件内核对刚体盒与横向射线。
     * @param helper 测试世界和游戏刻调度
     */
    @GameTest(template = "empty_platform", batch = "sparkPhysicsLifecycle", timeoutTicks = 100)
    public static void snapshotIncludesCurrentInput(GameTestHelper helper) {
        var level = helper.getLevel();
        var physics = SparkLevel.getPhysicsLevel(level);
        var pos = helper.absolutePos(new BlockPos(2, 2, 1));
        var pig = EntityType.PIG.create(level);
        pig.setNoAi(true);
        pig.setNoGravity(true);
        pig.moveTo(pos.getX(), pos.getY(), pos.getZ());
        level.addFreshEntity(pig);
        var host = (PhysicsHost) (Object) pig;
        helper.runAfterDelay(5, () -> {
            var inputs = new ArrayList<Long>();
            var publications = new ArrayList<Integer>();
            var errors = new ArrayList<String>();
            Consumer<PhysicsInputEvent> input = event -> {
                if (event.getLevel() != level) return;
                inputs.add(level.getGameTime());
                pig.moveTo(pos.getX(), pos.getY(), pos.getZ() + 2 * (inputs.size() % 2));
            };
            Consumer<PhysicsSnapshotReadyEvent> ready = event -> {
                if (event.getPhysicsLevel() != physics) return;
                publications.add(inputs.size());
                var center = pig.getBoundingBox().getCenter();
                var body = host.getPhysicsBody("body");
                var state = body == null ? null : body.getBodyStateOrNull();
                if (state == null || state.getAbsoluteLocation().distanceTo(center) > 1e-4
                        || Math.abs(state.getCachedBoundingBox().getCenter(null).z - center.z) > 1e-3) {
                    errors.add("刚体位置和包围盒应跟随本刻输入");
                }
                if (!snapshotContains(physics.getWorld(), host, new Vec3d(center.x, center.y, center.z))) {
                    errors.add("就绪时横向射线应在新位置命中实体");
                }
            };
            var bus = MinecraftForge.EVENT_BUS;
            bus.addListener(EventPriority.NORMAL, false, PhysicsInputEvent.class, input);
            bus.addListener(EventPriority.HIGHEST, false, PhysicsSnapshotReadyEvent.class, ready);
            helper.runAfterDelay(10, () -> {
                bus.unregister(input);
                bus.unregister(ready);
                pig.discard();
                helper.assertTrue(inputs.size() == 10 && inputs.stream().distinct().count() == 10, "每刻应准备一次输入");
                helper.assertTrue(publications.size() >= 2 && !publications.contains(0)
                        && publications.stream().distinct().count() == publications.size(), "每次输入最多发布一份快照");
                helper.assertTrue(errors.isEmpty(), errors.toString());
                helper.succeed();
            });
        });
    }

    /** 验证重复摘挂、宿主归属、快照射线与已摘除对象的永久解绑。 */
    @GameTest(template = "empty_platform", batch = "sparkPhysicsLifecycle", timeoutTicks = 200)
    public static void bodyAttachmentIsReversible(GameTestHelper helper) {
        PhysicsLevel physics = SparkLevel.getPhysicsLevel(helper.getLevel());
        PhysicsWorld world = physics.getWorld();
        var snapshot = physics.getWorldSnapshot();
        helper.assertTrue(world.getWorldSnapshot() == snapshot, "实时世界应转发维度快照");
        helper.assertTrue(snapshot.jniEnvId() == NativeLibrary.jniEnvId(), "快照应由服务端主线程创建");
        BlockPos pos = helper.absolutePos(new BlockPos(2, 2, 2));
        Vec3d center = new Vec3d(pos.getX() + 0.5, pos.getY() + 2.0, pos.getZ() + 0.5);
        PhysicsHost host = new PhysicsHost() {
            private final Map<String, PhysicsCollisionObject> bodies = new ConcurrentHashMap<>();

            @Override
            public PhysicsLevel getPhysicsLevel() { return physics; }

            @Override
            public Map<String, PhysicsCollisionObject> getAllPhysicsBodies() { return bodies; }
        };

        PhysicsRigidBody body = new PhysicsRigidBody(new BoxCollisionShape(0.5f), 1f);
        body.setKinematic(true);
        body.setCollisionGroup(CollisionGroups.PHYSICS_BODY);
        body.setCollideWithGroups(CollisionGroups.NONE);
        body.setPhysicsLocationDp(center);
        PhysicsGhostObject ghost = new PhysicsGhostObject(new BoxCollisionShape(0.5f));
        ghost.setCollisionGroup(CollisionGroups.TRIGGER);
        ghost.setCollideWithGroups(CollisionGroups.NONE);
        ghost.setPhysicsLocationDp(center);
        AtomicInteger attachEvents = new AtomicInteger();
        body.getEventHandlers().put(JvmClassMappingKt.getKotlinClass(PhysicsBodyEvent.AddToWorld.class),
                List.of((InlineEventConsumer<PhysicsBodyEvent.AddToWorld>) event -> attachEvents.incrementAndGet()));
        PhysicsBodyExtensionKt.setOwner(body, host);
        PhysicsBodyExtensionKt.setOwner(ghost, host);

        CompletableFuture<Void> attached = new CompletableFuture<>();
        CompletableFuture<Void> detached = new CompletableFuture<>();
        CompletableFuture<Void> reattached = new CompletableFuture<>();
        helper.startSequence()
                .thenExecute(() -> inPhysics(physics, attached, () -> {
                    helper.assertTrue(world.jniEnvId() == NativeLibrary.jniEnvId(), "实时世界应在其创建线程步进");
                    helper.assertTrue(physics.getSingleThreadMode() == (snapshot.jniEnvId() == NativeLibrary.jniEnvId()),
                            "多线程下实时步进和快照刷新应各自留在所属线程");
                    helper.assertTrue(world.getWorldSnapshot() == snapshot, "物理线程应拿到同一份快照");
                    world.attachBody(body);
                    world.attachBody(body);
                    world.attachBody(ghost);
                    world.attachBody(ghost);
                    helper.assertTrue(world.contains(body) && world.contains(ghost), "刚体和触发体已挂入");
                    helper.assertTrue(attachEvents.get() == 1, "重复挂入不能重复发送挂入事件");
                    assertOwner(helper, body, host);
                    assertOwner(helper, ghost, host);
                }))
                .thenWaitUntil(() -> assertCompleted(helper, attached))
                .thenWaitUntil(() -> helper.assertTrue(snapshotContains(world, host, center), "等待快照反映首次挂入"))
                .thenExecute(() -> inPhysics(physics, detached, () -> {
                    world.detachBody(ghost);
                    world.detachBody(ghost);
                    world.detachBody(body);
                    world.detachBody(body);
                    helper.assertTrue(!body.isInWorld() && !ghost.isInWorld(), "物理对象已摘除");
                    assertOwner(helper, body, host);
                    assertOwner(helper, ghost, host);
                }))
                .thenWaitUntil(() -> assertCompleted(helper, detached))
                .thenWaitUntil(() -> helper.assertTrue(!snapshotContains(world, host, center), "等待快照移除原刚体"))
                .thenExecute(() -> inPhysics(physics, reattached, () -> {
                    world.attachBody(body);
                    world.attachBody(ghost);
                    helper.assertTrue(world.contains(body) && world.contains(ghost), "原有对象已重新挂入");
                    helper.assertTrue(attachEvents.get() == 2, "第二次实际挂入只发送一次事件");
                    assertOwner(helper, body, host);
                    assertOwner(helper, ghost, host);
                }))
                .thenWaitUntil(() -> assertCompleted(helper, reattached))
                .thenWaitUntil(() -> helper.assertTrue(snapshotContains(world, host, center), "等待快照恢复原刚体"))
                .thenExecute(() -> physics.submitImmediateTask(PPhase.ALL, () -> {
                    world.detachBody(body);
                    world.detachBody(ghost);
                    return null;
                }))
                .thenExecute(() -> {
                    PhysicsBodyExtensionKt.removePhysicsBody(helper.getLevel(), body);
                    PhysicsBodyExtensionKt.removePhysicsBody(helper.getLevel(), ghost);
                })
                .thenWaitUntil(() -> helper.assertTrue(host.getAllPhysicsBodies().isEmpty()
                        && PhysicsBodyExtensionKt.getOwner(body) == null
                        && PhysicsBodyExtensionKt.getOwner(ghost) == null, "永久移除已摘除对象也应清空归属和宿主索引"))
                .thenWaitUntil(() -> helper.assertTrue(!snapshotContains(world, host, center), "永久移除后快照不再命中"))
                .thenSucceed();
    }

    /** 验证两个持有者共享区块时的范围更新与逐个释放。 */
    @GameTest(template = "empty_platform", batch = "sparkPhysicsLifecycle", timeoutTicks = 2000)
    public static void terrainHoldIsPerHolder(GameTestHelper helper) {
        PhysicsChunkManager terrain = SparkLevel.getPhysicsLevel(helper.getLevel()).getTerrainManager();
        // 独立区块，避免其他 GameTest 的地形调度窗口与本用例的保活范围重叠。
        BlockPos pos = helper.absolutePos(new BlockPos(2, 1, 2)).offset(128, 0, 128);
        ChunkPos chunk = new ChunkPos(pos);
        int section = SectionPos.blockToSectionCoord(pos.getY());
        BlockPos upper = pos.above(16);
        var level = helper.getLevel();
        level.getChunk(chunk.x, chunk.z);
        var oldLower = level.getBlockState(pos);
        var oldUpper = level.getBlockState(upper);
        level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(upper, Blocks.STONE.defaultBlockState());
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        helper.startSequence()
                // 先让方块更新通知走完，随后从未构建的区块创建地形。
                .thenIdle(20)
                .thenExecute(() -> {
                    terrain.holdVehicleChunkTerrain(first, chunk, section, section);
                    terrain.holdVehicleChunkTerrain(second, chunk, section + 1, section + 1);
                })
                .thenWaitUntil(() -> {
                    helper.assertTrue(isSectionAttached(terrain, chunk, section), "等待第一段地形就绪");
                    helper.assertTrue(isSectionAttached(terrain, chunk, section + 1), "等待第二段地形就绪");
                })
                .thenExecute(() -> {
                    terrain.releaseVehicleHeldChunkTerrain(first, chunk);
                    terrain.releaseVehicleHeldChunkTerrain(first, chunk);
                })
                .thenWaitUntil(() -> {
                    helper.assertTrue(isSectionDetached(terrain, chunk, section), "等待第一段地形摘除");
                    helper.assertTrue(isSectionAttached(terrain, chunk, section + 1), "释放第一辆车不能停用第二辆车的地形");
                })
                .thenExecute(() -> terrain.holdVehicleChunkTerrain(second, chunk, section, section))
                .thenWaitUntil(() -> {
                    helper.assertTrue(isSectionAttached(terrain, chunk, section), "等待恢复原范围");
                    helper.assertTrue(isSectionDetached(terrain, chunk, section + 1), "更新同一持有者不能保留旧范围");
                })
                .thenExecute(() -> {
                    // 普通地形调度和载具保活共享 MC ticket，释放载具不得取消调度。
                    terrain.scheduleTerrain(chunk, new kotlin.ranges.IntRange(section, section), 2000);
                    terrain.releaseVehicleHeldChunkTerrain(second, chunk);
                })
                .thenIdle(5)
                .thenExecute(() -> {
                    helper.assertTrue(isSectionAttached(terrain, chunk, section), "地形调度仍持有，应保留地形");
                    terrain.cancelAllSchedules(chunk);
                })
                .thenWaitUntil(() -> helper.assertTrue(isSectionDetached(terrain, chunk, section), "最后一个来源释放后应停用地形"))
                .thenExecute(() -> {
                    level.setBlockAndUpdate(pos, oldLower);
                    level.setBlockAndUpdate(upper, oldUpper);
                })
                .thenSucceed();
    }

    private static boolean isSectionAttached(PhysicsChunkManager terrain, ChunkPos chunk, int y) {
        var section = terrain.getSectionByCoords(chunk.x, chunk.z, y);
        return section != null && section.isActive() && section.getPhysicsBody() != null && section.getPhysicsBody().isInWorld();
    }

    private static boolean isSectionDetached(PhysicsChunkManager terrain, ChunkPos chunk, int y) {
        var section = terrain.getSectionByCoords(chunk.x, chunk.z, y);
        return section == null || (!section.isActive() && (section.getPhysicsBody() == null || !section.getPhysicsBody().isInWorld()));
    }

    private static void assertOwner(GameTestHelper helper, PhysicsCollisionObject body, PhysicsHost host) {
        helper.assertTrue(PhysicsBodyExtensionKt.getOwner(body) == host && host.getPhysicsBody(body.name) == body,
                "摘挂不能改变 owner 与宿主索引");
    }

    private static boolean snapshotContains(PhysicsWorld world, PhysicsHost host, Vec3d center) {
        return world.getWorldSnapshot().rayTestDp(new Vec3d(center.x - 2, center.y, center.z),
                        new Vec3d(center.x + 2, center.y, center.z), new ArrayList<>()).stream()
                .anyMatch(hit -> PhysicsBodyExtensionKt.getOwner(hit.getCollisionObject()) == host);
    }

    private static void inPhysics(PhysicsLevel physics, CompletableFuture<Void> completion, Runnable action) {
        physics.submitImmediateTask(PPhase.ALL, () -> {
            try {
                action.run();
                completion.complete(null);
            } catch (Throwable error) {
                completion.completeExceptionally(error);
            }
            return null;
        });
    }

    private static void assertCompleted(GameTestHelper helper, CompletableFuture<Void> completion) {
        helper.assertTrue(completion.isDone(), "等待物理任务完成");
        completion.getNow(null);
    }
}
