package cn.solarmoon.spark_core.animation.anim;

import cn.solarmoon.spark_core.animation.anim.origin.Loop;
import cn.solarmoon.spark_core.animation.anim.origin.OAnimation;
import cn.solarmoon.spark_core.animation.anim.origin.OBoneAnimation;
import cn.solarmoon.spark_core.animation.model.origin.OBone;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IKChannelJavaTest {
    @Test
    void originalJavaConstructorsAndEmptyBoneSemanticsArePreserved() {
        var bone = new OBone("arm", null, Vec3.ZERO, Vec3.ZERO, new LinkedHashMap<>(), List.of(), null);
        var track = new OBoneAnimation(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
        var bones = new LinkedHashMap<String, OBoneAnimation>();
        bones.put(bone.getName(), track);
        var clip = new OAnimation(Loop.ONCE, 1f, bones, new LinkedHashMap<>());

        assertTrue(clip.hasTransform("arm"));
        assertFalse(clip.hasTransform("leg"));
        assertNull(track.getIkWeight());
        assertTrue(clip.getCurves().isEmpty());
        assertEquals(1f, bone.getIkWeight());
        assertEquals(1f, new AnimScalars().ikWeight("arm", bone.getIkWeight()));
    }
}
