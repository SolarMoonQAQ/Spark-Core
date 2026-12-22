package cn.solarmoon.spark_core.sound;

import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import javax.sound.sampled.AudioFormat;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;

public record SoundData(ByteBuffer byteBuffer, AudioFormat audioFormat) {
    private static final ConcurrentHashMap<ResourceLocation, SoundData> REGISTRY = new ConcurrentHashMap<>();

    public void register(ResourceLocation resourceLocation) {
        REGISTRY.put(resourceLocation, this);
    }

    @Nullable
    public static SoundData getSound(ResourceLocation resourceLocation) {
        return REGISTRY.get(resourceLocation);
    }

    public static void clearRegistry() {
        REGISTRY.clear();
    }
}
