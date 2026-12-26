package cn.solarmoon.spark_core.particle.client;

import cn.solarmoon.spark_core.molang.MolangContextRegistry;
import cn.solarmoon.spark_core.molang.SparkMolangContext;
import cn.solarmoon.spark_core.particle.common.ParticleEmitterInstance;
import cn.solarmoon.spark_core.particle.common.data.component.appearance.ParticleAppearanceTinting;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ParticleCameraDistanceTest {
    private final ParticleMolangEnvironment env = new ParticleMolangEnvironment();
    private final ParticleMolangContext ctx = env.getContext();
    private final ParticleArray buf = new ParticleArray(4);
    private final int first = buf.allocate();

    @Test
    void animationRootKeepsLegacyQuery() {
        var model = new SparkMolangContext<>() {
            @Override public double queryCameraDistance() { return 13; }
        };
        assertEquals(13, model.queryDistanceFromCamera());
        var empty = new SparkMolangContext<>();
        for (String expression : new String[]{"q.camera_distance", "query.distance_from_camera"}) {
            assertEquals(0, MolangContextRegistry.compile(expression, empty).evaluate(empty));
        }
    }

    @Test
    void rootAndFreeParticleUseIndependentWorldPositions() {
        var root = env.compile("query.distance_from_camera");
        var point = env.compile("q.particle_distance_from_camera");
        var transform = new Matrix4f().translation(13, 4, 0);
        ctx.bindCamera(new Vec3(10, 0, 0), transform);
        assertEquals(5, env.evaluate(root));
        assertEquals(0, env.evaluate(point));
        buf.setPos(first, 10, 0, 12);
        ctx.bindParticlePosition(buf, first, null);
        assertEquals(12, env.evaluate(point));
        transform.translation(10, 0, 0);
        assertEquals(0, env.evaluate(root));
        assertEquals(12, env.evaluate(point));
        ctx.clearParticlePosition();
        assertEquals(0, env.evaluate(point));
        ctx.bindCamera(new Vec3(10, 0, 9), transform);
        ctx.bindParticlePosition(buf, first, null);
        assertEquals(9, env.evaluate(root));
        assertEquals(3, env.evaluate(point));
    }

    @Test
    void spawnAndLocalParticlesUseTheirOwnAffineTransforms() {
        var root = env.compile("q.distance_from_camera");
        var point = env.compile("query.particle_distance_from_camera");
        var transform = new Matrix4f().translation(10, 0, 0);
        ctx.bindCamera(new Vec3(4, 0, 0), transform);
        var birth = new Matrix4f().translation(1, 0, 0).rotateZ((float) Math.PI / 2).scale(2, 3, 4);
        ctx.bindParticlePosition(buf, first, birth);
        assertEquals(3, env.evaluate(point));
        buf.setPos(first, 2, 0, 0);
        assertEquals(5, env.evaluate(point), 1e-5);
        assertEquals(6, env.evaluate(root));
        ctx.bindParticlePosition(buf, first, transform);
        assertEquals(8, env.evaluate(point));
        transform.scale(2, 1, 1);
        assertEquals(10, env.evaluate(point));
        ctx.bindCamera(null, transform);
        ctx.bindParticlePosition(buf, first, transform);
        assertEquals(0, env.evaluate(root));
        assertEquals(0, env.evaluate(point));
    }

    @Test
    void tintReadsCurrentParticleAndCurrentEmitterWithSharedCompiledExpressions() {
        var component = ParticleComponentRuntimes.createAppearanceTinting(ParticleAppearanceTinting.fromJson(
                JsonParser.parseString("""
                    {"color":["q.distance_from_camera / 10",1,1,
                      "math.clamp((q.particle_distance_from_camera - 0.5) / 2.5, 0, 1)"]}
                    """).getAsJsonObject()), env);
        ctx.bindCamera(Vec3.ZERO, new Matrix4f().translation(0, 4, 0));
        int next = buf.allocate();
        buf.setPos(first, 0, 0, 0.25f);
        buf.setPos(next, 0, 0, 1.75f);
        ctx.bindParticlePosition(buf, first, null);
        component.onApply(buf, first, env);
        ctx.bindParticlePosition(buf, next, null);
        component.tick(buf, next, 0.05f, env);
        assertEquals(0, buf.getA(first));
        assertEquals(0.5f, buf.getA(next));
        assertEquals(0.4f, buf.getR(next), 1e-6);
        var other = new ParticleMolangEnvironment();
        other.getContext().bindCamera(new Vec3(0, 0, 5), new Matrix4f());
        other.getContext().bindParticlePosition(buf, first, null);
        component.tick(buf, first, 0.05f, other);
        assertEquals(1, buf.getA(first));
        assertEquals(0.5f, buf.getR(first));
        assertEquals(1.75, env.evaluate(env.compile("q.particle_distance_from_camera")));
    }

    @Test
    void emitterWithoutClientWorldHasNoCamera() {
        var def = ParticleEffectDeserializer.deserialize(ResourceLocation.parse("test:distance"),
                JsonParser.parseString("""
                    {"particle_effect":{"description":{"identifier":"test:distance"},"components":{
                      "minecraft:emitter_rate_instant":{"num_particles":"1 + q.distance_from_camera"},
                      "minecraft:emitter_lifetime_once":{"active_time":0.1},
                      "minecraft:particle_lifetime_expression":{"max_lifetime":1},
                      "minecraft:particle_appearance_tinting":{"color":[1,1,1,"q.particle_distance_from_camera"]}
                    }}}
                    """));
        var emitter = new ParticleEmitterInstance(def, null);
        emitter.setCollisionEnabled(false);
        emitter.setPosition(new Vec3(12, 0, 0));
        emitter.tick(null, 0.05f);
        assertEquals(1, emitter.getDoubleBuffer().getActiveCount());
        assertEquals(0, emitter.getDoubleBuffer().getRender().getA(0));
    }
}
