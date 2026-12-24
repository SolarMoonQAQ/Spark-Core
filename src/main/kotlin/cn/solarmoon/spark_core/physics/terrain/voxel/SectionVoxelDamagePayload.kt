package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.SparkCore
import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.ResourceLocation
import net.neoforged.neoforge.network.handling.IPayloadContext

/**
 * 按 Section 批量同步微体素损伤的网络包（服务端 → 客户端）。
 *
 * 每个条目用 2 字节 `localIndex`（0..4095）定位 Section 内方块，用截断尾 0 的 `LongArray` 传输空洞掩码
 * （空数组表示清除该方块的微体素损伤）。
 */
class SectionVoxelDamagePayload(
    val sectionPos: SectionPos,
    val entries: List<BlockEntry>
) : CustomPacketPayload {

    data class BlockEntry(
        val localIndex: Short,
        val trimmedMask: LongArray
    )

    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        /** 客户端接收处理器，由客户端模块在启动时注入。 */
        @Volatile
        var clientHandler: ((SectionVoxelDamagePayload) -> Unit)? = null

        @JvmStatic
        fun handleInClient(payload: SectionVoxelDamagePayload, context: IPayloadContext) {
            context.enqueueWork {
                clientHandler?.invoke(payload)
            }
        }

        @JvmStatic
        val STREAM_CODEC: StreamCodec<FriendlyByteBuf, SectionVoxelDamagePayload> = StreamCodec.of(
            { buf, payload ->
                buf.writeVarInt(payload.sectionPos.x())
                buf.writeVarInt(payload.sectionPos.y())
                buf.writeVarInt(payload.sectionPos.z())
                buf.writeVarInt(payload.entries.size)
                for (entry in payload.entries) {
                    buf.writeShort(entry.localIndex.toInt())
                    VoxelBitMath.writeCompactMask(buf, entry.trimmedMask)
                }
            },
            { buf ->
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
                SectionVoxelDamagePayload(SectionPos.of(sx, sy, sz), entries)
            }
        )

        @JvmStatic
        val TYPE = CustomPacketPayload.Type<SectionVoxelDamagePayload>(
            ResourceLocation.fromNamespaceAndPath(SparkCore.MOD_ID, "section_voxel_damage")
        )
    }
}
