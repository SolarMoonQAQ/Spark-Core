package cn.solarmoon.spark_core.physics

import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import io.netty.buffer.Unpooled
import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TerrainUpdatePayloadTest {

    @Test
    fun `terrain update payload round trips section positions`() {
        val sections = linkedSetOf(
            SectionPos.of(0, 0, 0),
            SectionPos.of(12, -4, 31),
            SectionPos.of(-3, 7, -19)
        )
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try {
            TerrainUpdatePayload(sections).encode(buffer)
            assertEquals(sections, TerrainUpdatePayload.decode(buffer).sections)
        } finally {
            buffer.release()
        }
    }
}
