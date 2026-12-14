package cn.solarmoon.spark_core.particle.client.render;

import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/** 屏幕空间光照需要粒子深度，加色材质仍只写颜色。 */
class ParticleDepthPolicyTest {
    @Test void onlyAdditiveParticlesSkipDepthWrites() throws Exception {
        var texture = ResourceLocation.parse("machine_max:textures/particle/policy_test.png");
        for (String material : new String[]{"particles_blend", "particles_add", "particles_alpha", "particles_opaque"}) {
            Object state = field(ParticleRenderType.fromMaterial(material, texture), "state");
            Object mask = field(state, "writeMaskState");
            assertEquals(true, field(mask, "writeColor"), material);
            assertEquals(!material.equals("particles_add"), field(mask, "writeDepth"), material);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
}
