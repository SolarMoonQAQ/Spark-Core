package cn.solarmoon.spark_core.sound.payload;

import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

public record SpreadingSoundStopPayload(UUID uuid) {

    public void encode(@NotNull FriendlyByteBuf buffer) {
        buffer.writeUUID(uuid);
    }

    public static @NotNull SpreadingSoundStopPayload decode(@NotNull FriendlyByteBuf buffer) {
        return new SpreadingSoundStopPayload(buffer.readUUID());
    }
}
