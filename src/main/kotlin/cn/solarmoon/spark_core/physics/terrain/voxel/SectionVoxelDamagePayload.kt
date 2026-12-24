package cn.solarmoon.spark_core.physics.terrain.voxel

import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf

/**
 * 按 Section 批量同步微体素损伤的网络包（服务端 → 客户端，1.20.1 Forge `SimpleChannel` 负载）。
 *
 * 每个条目用 2 字节 `localIndex`（0..4095）定位 Section 内方块，用紧凑掩码编码传输空洞掩码
 * （空数组表示清除该方块的微体素损伤）。
 */
class SectionVoxelDamagePayload(
    val sectionPos: SectionPos,
    val entries: List<BlockEntry>
) {

    data class BlockEntry(
        val localIndex: Short,
        val trimmedMask: LongArray
    )

    fun encode(buf: FriendlyByteBuf) {
        buf.writeVarInt(sectionPos.x())
        buf.writeVarInt(sectionPos.y())
        buf.writeVarInt(sectionPos.z())
        buf.writeVarInt(entries.size)
        for (entry in entries) {
            buf.writeShort(entry.localIndex.toInt())
            VoxelBitMath.writeCompactMask(buf, entry.trimmedMask)
        }
    }

    companion object {
        /** 客户端接收处理器，由客户端模块在启动时注入。 */
        @Volatile
        var clientHandler: ((SectionVoxelDamagePayload) -> Unit)? = null

        @JvmStatic
        fun decode(buf: FriendlyByteBuf): SectionVoxelDamagePayload {
            val sx = buf.readVarInt()
            val sy = buf.readVarInt()
            val sz = buf.readVarInt()
            val count = buf.readVarInt().coerceIn(0, VoxelBitMath.VOXEL_COUNT)
            val entries = ArrayList<BlockEntry>(count)
            repeat(count) {
                val localIdx = buf.readShort()
                val mask = VoxelBitMath.readCompactMask(buf)
                entries.add(BlockEntry(localIdx, mask))
            }
            return SectionVoxelDamagePayload(SectionPos.of(sx, sy, sz), entries)
        }
    }
}
