package cn.solarmoon.spark_core.particle.client;

import cn.solarmoon.spark_core.particle.common.ParticleEmitterInstance;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import cn.solarmoon.spark_core.particle.common.data.component.appearance.ParticleAppearanceBillboard;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** 加载真实 JSON，再检查交换给渲染器的缓冲，避免只验证表达式能否解析。 */
class ParticleCompatibilityTest {
    private static final float DT = 0.05f;

    private static ParticleEffectDefinition parse(String components) {
        return ParticleEffectDeserializer.deserialize(ResourceLocation.parse("test:compat"), JsonParser.parseString("""
                {"description":{"identifier":"test:compat"},"components":{
                    "minecraft:particle_lifetime_expression":{"max_lifetime":2},
                    %s
                }}
                """.formatted(components)));
    }

    private static ParticleEffectDefinition fixture(String name) throws IOException {
        try (var input = ParticleCompatibilityTest.class.getResourceAsStream("/particles/" + name + ".particle.json")) {
            assertNotNull(input, name);
            return ParticleEffectDeserializer.deserialize(ResourceLocation.parse("test:" + name),
                    JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)));
        }
    }

    private static ParticleEmitterInstance spawn(ParticleEffectDefinition def) {
        var emitter = new ParticleEmitterInstance(def);
        emitter.setCollisionEnabled(false);
        return emitter;
    }

    private static ParticleArray step(ParticleEmitterInstance emitter) {
        emitter.tick(null, DT);
        return emitter.getDoubleBuffer().getRender();
    }

    @Test
    void uvAndSizeFollowEachParticleWhileDraining() throws IOException {
        var emitter = spawn(fixture("uv_grid"));
        var first = step(emitter);
        var second = step(emitter);
        assertEquals(16, second.getCount());
        for (int i = 0; i < 16; i++) {
            float u = (int) (first.getRandom2(i) * 8) * 8f / 128;
            assertEquals(u, first.getU0(i));
            assertEquals(u, second.getU0(i));
            assertEquals(0, first.getV0(i));
            assertEquals(1f / 64, second.getV0(i), 1e-6);
            assertEquals(u + (first.getRandom1(i) < 0.5 ? 8f : 16f) / 128, second.getU1(i));
            assertEquals(9f / 64, second.getV1(i), 1e-6);
        }
    }

    @Test
    void standardFrameRateOverridesLegacyFps() {
        var emitter = spawn(parse("""
                "minecraft:emitter_rate_instant":{"num_particles":1},
                "minecraft:particle_appearance_billboard":{"uv":{"texture_width":32,"texture_height":16,
                    "flipbook":{"frames_per_second":20,"fps":1,"base_UV":[0,8],
                    "step_UV":[8,0],"size_UV":[8,8],"max_frame":4}}}
                """));
        assertEquals(0, step(emitter).getU0(0));
        assertEquals(0.25f, step(emitter).getU0(0));
    }

    @Test
    void activationCanSuspendAndResumeWithoutAccumulatingDebt() {
        var emitter = spawn(parse("""
                "minecraft:emitter_rate_steady":{"spawn_rate":20,"max_particles":8},
                "minecraft:emitter_lifetime_expression":{
                    "activation_expression":"v.emitter_age < 0.04 ? 0 : (v.emitter_age < 0.09 ? -1 : v.emitter_age > 0.14)"}
                """));
        assertEquals(0, step(emitter).getCount());
        assertEquals(1, step(emitter).getCount());
        assertEquals(1, step(emitter).getCount());
        assertEquals(2, step(emitter).getCount());
    }

    @Test
    void inactiveInstantCanExpireWithoutSpawning() {
        var emitter = spawn(parse("""
                "minecraft:emitter_rate_instant":{"num_particles":1},
                "minecraft:emitter_lifetime_expression":{"activation_expression":0,"expiration_expression":-1}
                """));
        assertEquals(0, step(emitter).getCount());
        assertTrue(emitter.isExpired());
    }

    @Test
    void initializationEventsAndDurationArePerInstance() {
        var json = JsonParser.parseString("""
                {"description":{"identifier":"test:creation"},"components":{
                    "minecraft:emitter_initialization":{"creation_expression":"v.duration = 0.15;"},
                    "minecraft:emitter_lifetime_once":{"active_time":"v.duration + v.emitter_age"},
                    "minecraft:emitter_lifetime_events":{"creation_event":["set","increment"]},
                    "minecraft:emitter_rate_steady":{"spawn_rate":20,"max_particles":8},
                    "minecraft:particle_appearance_billboard":{"size":["v.emitter_lifetime", "v.counter"]}
                },"events":{"set":{"expression":"v.counter = v.counter + 1;"},
                            "increment":{"expression":"v.counter = v.counter + 2;"}}}
                """);
        var def = ParticleEffectDeserializer.deserialize(ResourceLocation.parse("test:creation"), json);
        for (int i = 0; i < 2; i++) {
            var emitter = spawn(def);
            assertEquals(0.15f, step(emitter).getWidth(0), 1e-6);
            assertEquals(3, step(emitter).getHeight(0));
            assertEquals(3, step(emitter).getCount());
            assertFalse(emitter.isEmitting());
        }
    }

    @Test
    void sharedDefinitionDoesNotShareLoopPhase() {
        var def = parse("""
                "minecraft:emitter_rate_steady":{"spawn_rate":20,"max_particles":16},
                "minecraft:emitter_lifetime_looping":{"active_time":0.1,"sleep_time":0.1},
                "minecraft:particle_appearance_billboard":{"size":["v.emitter_lifetime", 1]}
                """);
        var a = spawn(def);
        var b = spawn(def);
        assertEquals(0.1f, step(a).getWidth(0), 1e-6);
        assertEquals(1, step(b).getCount());
        assertEquals(2, step(a).getCount());
        assertEquals(2, step(a).getCount());
        assertEquals(2, step(b).getCount());
        assertEquals(2, step(a).getCount());
        assertEquals(3, step(a).getCount());
    }

    @Test
    void zeroSleepDoesNotDropTicksAndInstantFiresOncePerCycle() {
        var emitter = spawn(parse("""
                "minecraft:emitter_rate_instant":{"num_particles":1},
                "minecraft:emitter_lifetime_looping":{"active_time":0.1,"sleep_time":0}
                """));
        for (int count : new int[]{1, 1, 2, 2, 3}) assertEquals(count, step(emitter).getCount());
    }

    @Test
    void customDirectionUpdatesWithoutChangingMotion() throws IOException {
        var emitter = spawn(fixture("direction"));
        assertEquals(0, step(emitter).getDirY(0));
        var buf = step(emitter);
        assertEquals(Math.sin(Math.toRadians(4.5)), buf.getDirY(0), 1e-6);
        assertEquals(0, buf.getVelY(0));
    }

    @Test
    void thresholdRetainsLastDirectionThroughGrowthCompactionAndCopy() {
        var def = ParticleAppearanceBillboard.fromJson(JsonParser.parseString("""
                {"facing_camera_mode":"direction_z","direction":{"min_speed_threshold":0.5}}
                """).getAsJsonObject());
        var ctx = new ParticleMolangEnvironment();
        var comp = ParticleComponentRuntimes.createAppearanceBillboard(def, ctx);
        var buf = new ParticleArray(2);
        buf.allocate();
        int i = buf.allocate();
        buf.setVel(i, 1, 0, 0);
        comp.tick(buf, i, DT, ctx);
        buf.allocate();
        buf.markDead(0);
        buf.compact();
        var copy = new ParticleArray(2);
        copy.copyFrom(buf);
        copy.setVel(0, 0, 0.5f, 0);
        comp.tick(copy, 0, DT, ctx);
        assertEquals(1, copy.getDirX(0));
        assertEquals(0, copy.getDirY(0));
        assertEquals(0, copy.getDirX(1));
    }
}
