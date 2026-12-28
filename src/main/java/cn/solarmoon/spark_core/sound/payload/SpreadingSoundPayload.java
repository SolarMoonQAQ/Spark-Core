package cn.solarmoon.spark_core.sound.payload;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

public record SpreadingSoundPayload(
        UUID uuid,
        SoundEvent soundEvent,
        SoundSource soundSource,
        Vec3 position,
        Vec3 velocity,
        float pitch,
        float volume,
        int fadeIn,
        int fadeOut,
        boolean loop,
        float soundSpeed
) {
    /** 省略音速的定点播放使用库默认值。 */
    public SpreadingSoundPayload(UUID uuid, SoundEvent soundEvent, SoundSource soundSource, Vec3 position,
                                 Vec3 velocity, float pitch, float volume, int fadeIn, int fadeOut, boolean loop) {
        this(uuid, soundEvent, soundSource, position, velocity, pitch, volume, fadeIn, fadeOut, loop,
                cn.solarmoon.spark_core.sound.SoundSourcePoint.DEFAULT_SOUND_SPEED);
    }

    public void encode(@NotNull FriendlyByteBuf buffer) {
        buffer.writeUUID(uuid);
        soundEvent.writeToNetwork(buffer);
        buffer.writeEnum(soundSource);
        buffer.writeDouble(position.x);
        buffer.writeDouble(position.y);
        buffer.writeDouble(position.z);
        buffer.writeDouble(velocity.x);
        buffer.writeDouble(velocity.y);
        buffer.writeDouble(velocity.z);
        buffer.writeFloat(pitch);
        buffer.writeFloat(volume);
        buffer.writeInt(fadeIn);
        buffer.writeInt(fadeOut);
        buffer.writeBoolean(loop);
        buffer.writeFloat(soundSpeed);
    }

    public static @NotNull SpreadingSoundPayload decode(@NotNull FriendlyByteBuf buffer) {
        UUID uuid = buffer.readUUID();
        SoundEvent soundEvent = SoundEvent.readFromNetwork(buffer);
        SoundSource soundSource = buffer.readEnum(SoundSource.class);
        Vec3 position = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
        Vec3 velocity = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
        float pitch = buffer.readFloat();
        float volume = buffer.readFloat();
        int fadeIn = buffer.readInt();
        int fadeOut = buffer.readInt();
        boolean loop = buffer.readBoolean();
        return new SpreadingSoundPayload(uuid, soundEvent, soundSource, position, velocity, pitch, volume,
                fadeIn, fadeOut, loop, buffer.readFloat());
    }
}
