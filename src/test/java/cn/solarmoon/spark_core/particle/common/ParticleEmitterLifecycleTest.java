package cn.solarmoon.spark_core.particle.common;

import cn.solarmoon.spark_core.particle.client.ParticleEffectDeserializer;
import cn.solarmoon.spark_core.particle.client.ParticleEmitterManager;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import com.google.gson.JsonParser;
import com.jme3.math.Transform;
import com.jme3.math.Vector3f;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 发射器收尾的两条路：停喷（{@link ParticleEmitterInstance#stopEmitting()}）只断新粒子的出生，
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

    /**
     * 造一个稳态发射器定义。
     *
     * @param id           定义 id
     * @param activeTime   发射器寿命（秒）；取大值用来证明回收由排空而非 {@code active_time} 触发
     * @param maxParticles 同时存活的粒子上限
     */
    private static ParticleEffectDefinition steady(String id, float activeTime, int maxParticles) {
        String json = """
                { "particle_effect": {
                    "description": { "identifier": "%s" },
                    "components": {
                        "minecraft:emitter_rate_steady": { "spawn_rate": 100, "max_particles": %d },
                        "minecraft:emitter_lifetime_once": { "active_time": %s },
                        %s
                    }
                } }
                """.formatted(id, maxParticles, activeTime, LIFETIME);
        return ParticleEffectDeserializer.deserialize(ResourceLocation.parse(id), JsonParser.parseString(json));
    }

    private static ParticleEmitterInstance newEmitter(float activeTime) {
        ParticleEmitterInstance emitter = new ParticleEmitterInstance(
                steady("test:soft_stop", activeTime, 128), null);
        // 单位测试没有世界，关掉扫掠后位移走纯积分分支
        emitter.setCollisionEnabled(false);
        return emitter;
    }

    private static int live(ParticleEmitterInstance emitter) {
        return emitter.getDoubleBuffer().getActiveCount();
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
