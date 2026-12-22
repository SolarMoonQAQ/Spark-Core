package cn.solarmoon.spark_core.interop;

import cn.solarmoon.spark_core.animation.anim.AnimScalars;
import cn.solarmoon.spark_core.animation.anim.origin.Loop;
import cn.solarmoon.spark_core.animation.anim.origin.OAnimation;
import cn.solarmoon.spark_core.animation.anim.origin.OBoneAnimation;
import cn.solarmoon.spark_core.animation.model.origin.OBone;
import cn.solarmoon.spark_core.pack.diagnostic.PackCodec;
import cn.solarmoon.spark_core.pack.diagnostic.PackContentException;
import com.mojang.serialization.Codec;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 紧凑 Java 互操作 ABI 守卫：验证 Kotlin 侧对外暴露的 {@code @JvmOverloads} 构造器与静态重载。
 */
class JavaApiInteropTest {

    @Test
    void ikChannelJavaOverloadsArePreserved() {
        var bone = new OBone("arm", null, Vec3.ZERO, Vec3.ZERO, new LinkedHashMap<>(), List.of(), null);
        var track = new OBoneAnimation(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
        var bones = new LinkedHashMap<String, OBoneAnimation>();
        bones.put(bone.getName(), track);
        var clip = new OAnimation(Loop.ONCE, 1f, bones, new LinkedHashMap<>());

        assertTrue(clip.hasTransform("arm"));
        assertFalse(clip.hasTransform("leg"));
        assertNull(track.getIkWeight());
        assertEquals(1f, new AnimScalars().ikWeight("arm", bone.getIkWeight()));
    }

    @Test
    void packDiagnosticJavaOverloadsArePreserved() {
        PackContentException exception = new PackContentException(Component.literal("bad content"));
        assertEquals("bad content", exception.getMessage());
        assertEquals("hello", PackCodec.read(Codec.STRING, "\"hello\"".getBytes(StandardCharsets.UTF_8)));
    }
}
