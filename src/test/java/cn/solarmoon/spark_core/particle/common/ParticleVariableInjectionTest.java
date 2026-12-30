package cn.solarmoon.spark_core.particle.common;

import cn.solarmoon.spark_core.particle.client.ParticleEffectDeserializer;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 发射器实例级 MoLang 变量注入与渲染期位姿插值。
 * 所有用例走真实反序列化与 tick 管线，无世界夹具关闭碰撞。
 */
class ParticleVariableInjectionTest {

    private static final float DT = 0.05f;

    private static ParticleEffectDefinition definition(String components) {
        return definition(components, "");
    }

    private static ParticleEffectDefinition definition(String components, String curves) {
        var id = ResourceLocation.parse("test:variable_injection");
        String extra = components.isBlank()
                ? "\"minecraft:emitter_local_space\":{\"position\":false,\"rotation\":false,\"velocity\":false}"
                : components;
        String curveJson = curves.isBlank() ? "\"curves\":{}" : curves;
        var json = JsonParser.parseString("""
                {"particle_effect":{
                  "description":{"identifier":"test:variable_injection"},
                  "components":{
                    "minecraft:emitter_lifetime_once":{"active_time":2},
                    "minecraft:emitter_rate_steady":{"spawn_rate":"80 * v.mm_load","max_particles":64},
                    "minecraft:emitter_shape_point":{"offset":["v.off_x",0,0],"direction":[0,0,1]},
                    "minecraft:particle_initial_speed":0,
                    "minecraft:particle_lifetime_expression":{"max_lifetime":0.5},
                    "minecraft:particle_appearance_billboard":{"size":["v.scale","v.scale"]},
                    %s
                  },
                  %s
                }}
                """.formatted(extra, curveJson));
        return ParticleEffectDeserializer.deserialize(id, json);
    }

    private static ParticleEmitterInstance emitter(ParticleEffectDefinition definition) {
        var instance = new ParticleEmitterInstance(definition, null);
        instance.setCollisionEnabled(false);
        return instance;
    }

    private static int tick(ParticleEmitterInstance instance) {
        instance.tick(null, DT);
        return instance.getDoubleBuffer().getActiveCount();
    }

    @Test
    void instanceVariablesAreLiveSharedAndIsolated() {
        var definition = definition("");
        var left = emitter(definition);
        var right = emitter(definition);
        left.setVariables(Map.of("mm_load", 0.25, "off_x", 2.0, "scale", 1.0));
        right.setVariables(Map.of("mm_load", 0.75, "off_x", 0.0, "scale", 1.0));

        assertEquals(1, tick(left));
        assertEquals(3, tick(right));
        var leftParticles = left.getDoubleBuffer().getRender();
        var rightParticles = right.getDoubleBuffer().getRender();
        assertEquals(2.0, leftParticles.getPosX(0), 1e-5);
        assertEquals(0.0, rightParticles.getPosX(0), 1e-5);

        left.setVariable("scale", 2.0);
        tick(left);
        assertEquals(2.0, left.getDoubleBuffer().getRender().getWidth(0), 1e-5,
                "已存活粒子应在下一 tick 读到实时共享值");
        assertEquals(1.0, right.getDoubleBuffer().getRender().getWidth(0), 1e-5,
                "同名模板的另一个实例不应受 left 变量影响");

        left.setVariable("mm_load", 1.0);
        tick(left);
        assertEquals(6, left.getDoubleBuffer().getActiveCount());
    }

    @Test
    void reservedInvalidNamesAndNonFiniteValuesAreRejected() {
        var instance = emitter(definition(""));
        for (String name : new String[]{"particle_age", "emitter_age", "particle_random_1", "", "v.mm_load", "1abc"}) {
            assertThrows(IllegalArgumentException.class, () -> instance.setVariable(name, 1.0), name);
        }
        assertThrows(IllegalArgumentException.class, () -> instance.setVariable("mm_load", Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> instance.setVariable("mm_load", Double.POSITIVE_INFINITY));
    }

    @Test
    void setVariablesIsAtomicAndChecksCurveCollisions() {
        var instance = emitter(definition(""));
        assertThrows(IllegalArgumentException.class, () -> instance.setVariables(Map.of(
                "mm_load", 1.0, "particle_random_2", 0.5)));
        assertEquals(0, tick(instance), "校验失败不能留下半更新状态");

        instance.setVariables(Map.of("mm_load", 1.0, "off_x", 0.0, "scale", 1.0));
        assertEquals(4, tick(instance));

        var curveDefinition = definition("", """
                "curves":{"variable.curve_size":{
                  "type":"linear","input":"v.particle_age","horizontal_range":"1","nodes":[0,1]
                }}
                """);
        var withCurve = emitter(curveDefinition);
        assertThrows(IllegalArgumentException.class, () -> withCurve.setVariable("curve_size", 1.0));
        assertThrows(IllegalArgumentException.class, () -> withCurve.setVariable("CURVE_SIZE", 1.0));
    }

    @Test
    void removeVariableStopsExpressionReading() {
        var instance = emitter(definition(""));
        instance.setVariables(Map.of("mm_load", 1.0, "off_x", 0.0, "scale", 1.0));
        assertEquals(4, tick(instance));

        instance.removeVariable("mm_load");
        assertEquals(4, tick(instance));
        instance.setVariable("mm_load", 0.5);
        assertEquals(6, tick(instance));
    }

    @Test
    void interpolatedTransformFollowsTheTickPosePair() {
        var instance = emitter(definition(""));
        var from = new Matrix4f().translationRotateScale(new Vector3f(0, 0, 0),
                new Quaternionf(), new Vector3f(1, 1, 1));
        var to = new Matrix4f().translationRotateScale(new Vector3f(10, 0, 0),
                new Quaternionf().rotateY((float) Math.PI / 2), new Vector3f(2, 2, 2));
        instance.setTransform(from);
        instance.updateTransform(to);

        var start = instance.getInterpolatedTransform(0f);
        var mid = instance.getInterpolatedTransform(0.5f);
        var end = instance.getInterpolatedTransform(1f);
        var translation = new Vector3f();
        var scale = new Vector3f();

        assertEquals(0.0, start.getTranslation(translation).x, 1e-5);
        assertEquals(5.0, mid.getTranslation(translation).x, 1e-5);
        assertEquals(10.0, end.getTranslation(translation).x, 1e-5);
        assertEquals(1.5, mid.getScale(scale).x, 1e-5);

        var direction = mid.transformDirection(new Vector3f(0, 0, 1)).normalize();
        assertEquals(Math.sqrt(0.5), Math.abs(direction.x), 1e-4);
        assertEquals(Math.sqrt(0.5), Math.abs(direction.z), 1e-4);
        assertEquals(0.0, direction.y, 1e-4);
    }
}
