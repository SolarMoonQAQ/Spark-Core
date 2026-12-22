package cn.solarmoon.spark_core.sound.payload;

import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

public record SpreadingSoundFadePayload(UUID uuid) {

    public void encode(@NotNull FriendlyByteBuf buffer) {
        buffer.writeUUID(uuid);
    }

    public static @NotNull SpreadingSoundFadePayload decode(@NotNull FriendlyByteBuf buffer) {
        return new SpreadingSoundFadePayload(buffer.readUUID());
    }
}
