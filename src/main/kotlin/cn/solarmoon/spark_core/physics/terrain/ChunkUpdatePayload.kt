package cn.solarmoon.spark_core.physics.terrain

import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf

/**
 * 服务端 → 客户端的地形脏 section 同步包（1.20.1 Forge `SimpleChannel` 负载）。
 *
 * 1.21.1 使用 NeoForge `CustomPacketPayload`；这里只保留纯数据与编解码，
 * 通道注册和主线程分发见 `cn.solarmoon.spark_core.physics.network.PhysicsNetwork`。
 */
data class TerrainUpdatePayload(val sections: Set<SectionPos>) {

    fun encode(buf: FriendlyByteBuf) {
        buf.writeVarInt(sections.size)
        sections.forEach { sectionPos ->
            buf.writeVarInt(sectionPos.x())
            buf.writeVarInt(sectionPos.y())
            buf.writeVarInt(sectionPos.z())
        }
    }

    companion object {
        @JvmStatic
        fun decode(buf: FriendlyByteBuf): TerrainUpdatePayload {
            val count = buf.readVarInt()
            val sections = linkedSetOf<SectionPos>()
            repeat(count) {
                sections.add(SectionPos.of(buf.readVarInt(), buf.readVarInt(), buf.readVarInt()))
            }
            return TerrainUpdatePayload(sections)
        }
    }
}
