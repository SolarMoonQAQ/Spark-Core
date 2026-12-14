package cn.solarmoon.spark_core.particle.common;

import cn.solarmoon.spark_core.particle.client.ParticleEffectDeserializer;
import cn.solarmoon.spark_core.particle.client.ParticleEmitterManager;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import cn.solarmoon.spark_core.particle.common.data.event.EventNode;
import com.google.gson.JsonParser;
import com.jme3.math.Transform;
import com.jme3.math.Vector3f;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 发射器收尾的两条路：自然到期或停喷（{@link ParticleEmitterInstance#stopEmitting()}）只断新粒子的出生，
 * 销毁（{@link ParticleEmitterManager#destroyEmitter(UUID)}）连在场粒子一起清掉。
 * <p>
 * 所有用例都跑真实的反序列化与 tick 管线，只关掉方块碰撞（构造器里 {@code setCollisionEnabled(false)}），
 * 因此不需要世界实例：停止后的排空、解绑与回收都是引擎自身的判定，不依赖渲染或网络。
 */
class ParticleEmitterLifecycleTest {

    /** Minecraft 固定步长 */
    private static final float DT = 0.05f;
    /** 粒子寿命 0.5 秒 = 10 tick */
    private static final String LIFETIME = """
            "minecraft:particle_lifetime_expression": { "max_lifetime": 0.5 },
            "minecraft:particle_appearance_billboard": { "size": [0.1, 0.1] }
            """;

    private static ParticleEmitterInstance newEmitter(float activeTime) {
        return newEmitter("\"minecraft:emitter_lifetime_once\": { \"active_time\": " + activeTime + " }");
    }

    private static ParticleEmitterInstance newEmitter(String lifetimeComponent) {
        String json = """
                { "particle_effect": {
                    "description": { "identifier": "test:emitter_lifetime" },
                    "components": {
                        "minecraft:emitter_rate_steady": { "spawn_rate": 100, "max_particles": 128 },
                        %s,
                        %s
                    }
                } }
                """.formatted(lifetimeComponent, LIFETIME);
        ParticleEffectDefinition definition = ParticleEffectDeserializer.deserialize(
                ResourceLocation.parse("test:emitter_lifetime"), JsonParser.parseString(json));
        ParticleEmitterInstance emitter = new ParticleEmitterInstance(definition, null);
        // 单位测试没有世界，关掉扫掠后位移走纯积分分支
        emitter.setCollisionEnabled(false);
        return emitter;
    }

    private static int live(ParticleEmitterInstance emitter) {
        return emitter.getDoubleBuffer().getActiveCount();
    }

    @Test
    void activeTimeStopsEmissionButManagerKeepsLiveParticles() {
        ParticleEmitterManager manager = ParticleEmitterManager.getInstance();
        manager.clear();
        try {
            ParticleEmitterInstance emitter = newEmitter(2 * DT);
            UUID id = manager.add(emitter);
            manager.tick(null, DT);
            manager.tick(null, DT);
            assertFalse(emitter.isEmitting());
            assertEquals(10, live(emitter));
            assertSame(emitter, manager.getEmitter(id));
            assertTrue(manager.getActiveEmitters().contains(emitter));

            manager.tick(null, DT);
            assertEquals(10, live(emitter), "到期后不再出生粒子");
            // 每个 tick 先检查粒子寿命，再推进年龄。第 11 tick 开始时第一批已满 0.5 秒。
            for (int i = 0; i < 8; i++) manager.tick(null, DT);
            assertEquals(5, live(emitter), "第 11 tick 只有第一批粒子到期");
            assertSame(emitter, manager.getEmitter(id));
            manager.tick(null, DT);
            assertEquals(0, live(emitter));
            assertNull(manager.getEmitter(id), "最后一批粒子到期时回收实例");
        } finally {
            manager.clear();
        }
    }

    @Test
    void expirationExpressionStopsEmissionAndDrains() {
        ParticleEmitterInstance emitter = newEmitter("""
                "minecraft:emitter_lifetime_expression": { "expiration_expression": "1" }
                """);
        emitter.tick(null, DT);
        assertFalse(emitter.isEmitting());
        assertTrue(emitter.isActive());
        emitter.tick(null, DT);
        assertEquals(5, live(emitter));
        for (int i = 0; i < 9; i++) emitter.tick(null, DT);
        assertTrue(emitter.isExpired());
        assertEquals(0, live(emitter));
    }

    @Test
    void emitterExpirationFiresOnceBeforeParticleEventsFinish() {
        ParticleEmitterInstance emitter = newEmitter("""
                "minecraft:emitter_lifetime_once": { "active_time": 0.05 },
                "minecraft:emitter_lifetime_events": {
                    "expiration_event": "stop", "timeline": { "0.1": "late" }
                },
                "minecraft:particle_lifetime_events": { "expiration_event": "end" }
                """);
        List<String> fired = new ArrayList<>();
        for (String name : List.of("stop", "late", "end", "on_expire")) {
            emitter.getDefinition().getEvents().put(name, List.of(new EventNode.ExpressionEvent(name, ctx -> {
                fired.add(name);
                return 0;
            })));
        }
        emitter.tick(null, DT);
        assertEquals(List.of("stop"), fired);
        assertEquals(5, live(emitter));
        for (int i = 0; i < 10; i++) emitter.tick(null, DT);
        assertEquals(List.of("stop", "end", "end", "end", "end", "end"), fired);
        assertTrue(emitter.isExpired());
    }

    @Test
    void legacyParticleExpirationStillFiresWithoutConfiguredEvent() {
        ParticleEmitterInstance emitter = newEmitter(DT);
        List<String> fired = new ArrayList<>();
        emitter.getDefinition().getEvents().put("on_expire", List.of(new EventNode.ExpressionEvent("legacy", ctx -> {
            fired.add("legacy");
            return 0;
        })));
        for (int i = 0; i < 11; i++) emitter.tick(null, DT);
        assertEquals(5, fired.size());
    }

    @Test
    void loopingEmitterCanWakeAfterSleepingAndDrainAfterManualStop() {
        ParticleEmitterInstance emitter = newEmitter("""
                "minecraft:emitter_lifetime_looping": { "active_time": 0.1, "sleep_time": 0.1 }
                """);
        emitter.tick(null, DT);
        emitter.tick(null, DT);
        assertEquals(10, live(emitter));
        emitter.tick(null, DT);
        emitter.tick(null, DT);
        assertEquals(10, live(emitter));
        emitter.tick(null, DT);
        assertEquals(15, live(emitter));
        emitter.stopEmitting();
        for (int i = 0; i < 10; i++) emitter.tick(null, DT);
        assertTrue(emitter.isExpired());
        assertEquals(0, live(emitter));
    }

    @Test
    void manualStopCanDrainPastActiveTime() {
        ParticleEmitterInstance emitter = newEmitter(2 * DT);
        emitter.tick(null, DT);
        emitter.stopEmitting();
        emitter.tick(null, DT);
        assertTrue(emitter.isActive());
        assertEquals(5, live(emitter));
        for (int i = 0; i < 9; i++) emitter.tick(null, DT);
        assertTrue(emitter.isExpired());
        assertEquals(0, live(emitter));
    }

    /** 停喷后不再出生新粒子，在场上粒子照常老死，排空那一 tick 实例才被回收 */
    @Test
    void stopEmittingDrainsThenRecycles() {
        ParticleEmitterInstance emitter = newEmitter(600f);
        for (int i = 0; i < 4; i++) {
            emitter.tick(null, DT);
        }
        int before = live(emitter);
        assertTrue(before > 0, "稳态发射器在前 4 tick 内应已出生粒子");

        emitter.stopEmitting();
        assertFalse(emitter.isEmitting());
        assertTrue(emitter.isActive(), "停喷不等于回收：实例仍要参与渲染与 tick");

        for (int i = 0; i < 4; i++) {
            emitter.tick(null, DT);
            assertFalse(emitter.isExpired(), "粒子还在场时不应回收实例");
            assertTrue(live(emitter) <= before, "停喷后在场粒子数只能减少");
            before = live(emitter);
        }

        // 粒子寿命 0.5 秒，20 tick 足够排空
        for (int i = 0; i < 20 && !emitter.isExpired(); i++) {
            emitter.tick(null, DT);
        }
        assertTrue(emitter.isExpired(), "粒子排空后实例应被回收");
        assertFalse(emitter.isActive());
        assertEquals(0, live(emitter));
    }

    /** 起完立刻停、一颗粒子都没生过：实例在下一 tick 直接回收，不空转 */
    @Test
    void stopEmittingBeforeFirstTickRecyclesImmediately() {
        ParticleEmitterInstance emitter = newEmitter(600f);
        emitter.stopEmitting();
        emitter.tick(null, DT);
        assertTrue(emitter.isExpired());
        assertEquals(0, live(emitter));
    }

    /** 停喷同时与锚点解绑，位姿冻在最后一次轮询到的值（烟留在原地，不跟着锚点走） */
    @Test
    void stopEmittingUnbindsAnchorAndFreezesPose() {
        ParticleEmitterInstance emitter = newEmitter(600f);
        IParticleAnchor anchor = new IParticleAnchor() {
            @Override
            public Transform getLocatorTransform(UUID instanceId, String locatorName) {
                return new Transform(new Vector3f(1f, 2f, 3f), new com.jme3.math.Quaternion(),
                        new Vector3f(1f, 1f, 1f));
            }
        };
        emitter.bindToAnchor(anchor, "trail");
        assertTrue(emitter.isBoundToAnchor());
        emitter.tick(null, DT);
        assertEquals(1.0, emitter.getPosition().x, 1e-4, "首 tick 应取到锚点位姿");

        emitter.stopEmitting();
        assertFalse(emitter.isBoundToAnchor());
        emitter.tick(null, DT);
        assertEquals(1.0, emitter.getPosition().x, 1e-4, "解绑后位姿不再被锚点改写");
        assertEquals(2.0, emitter.getPosition().y, 1e-4);
        assertEquals(3.0, emitter.getPosition().z, 1e-4);
    }

    /** 管理器：同一 tick 内「起」与「停」都入队时，停喷仍能落到刚添加的实例上 */
    @Test
    void stopEmittingQueuedInSameTickReachesNewlyAddedEmitter() {
        ParticleEmitterManager manager = ParticleEmitterManager.getInstance();
        manager.clear();
        try {
            ParticleEmitterInstance emitter = newEmitter(600f);
            UUID id = manager.add(emitter);
            manager.stopEmitting(id);
            manager.tick(null, DT);

            // 停喷先于本次 tick 生效：实例一颗弹都没生、排空判定立刻成立，同一 tick 就被回收
            assertFalse(emitter.isEmitting(), "入队顺序应保证停喷命中刚添加的实例");
            assertTrue(emitter.isExpired());
            assertEquals(0, live(emitter));
            assertNull(manager.getEmitter(id));
        } finally {
            manager.clear();
        }
    }

    /** 管理器：销毁立刻把实例摘出活动表，在场粒子一并消失 */
    @Test
    void destroyEmitterRemovesInstanceAndParticles() {
        ParticleEmitterManager manager = ParticleEmitterManager.getInstance();
        manager.clear();
        try {
            ParticleEmitterInstance emitter = newEmitter(600f);
            UUID id = manager.add(emitter);
            manager.tick(null, DT);
            assertTrue(live(emitter) > 0);

            manager.destroyEmitter(id);
            manager.tick(null, DT);

            assertNull(manager.getEmitter(id), "销毁后实例不应留在活动表中");
            assertEquals(0, manager.getEmitterCount());
        } finally {
            manager.clear();
        }
    }
}
