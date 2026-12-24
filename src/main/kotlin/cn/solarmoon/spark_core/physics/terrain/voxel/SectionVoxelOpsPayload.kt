package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.SparkCore
import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.ResourceLocation
import net.neoforged.neoforge.network.handling.IPayloadContext

/**
 * 按 Section 批量下发的**确定性微体素雕刻原语包**（服务端 → 客户端实时同步）。
 *
 * 与全量位图快照 [SectionVoxelDamagePayload]（用于区块首次加载/重连自愈）分工互补：
 * 实时破坏时仅传输几何参数、随机种子与服务端核准（经掩体遮挡校验、未整块崩塌）的方块局部索引，
 * 客户端在收到后对列出的方块回放完全相同的 [VoxelCarveMath] 算法，将单发高爆弹或连射的实时网络带宽
 * 压缩 10～80 倍。
 */
class SectionVoxelOpsPayload(
    val sectionPos: SectionPos,
    val ops: List<Op>
) : CustomPacketPayload {

    sealed interface Op {
        /** 清除若干方块的微体素损伤（方块被替换、整块崩塌或自动恢复），每块仅 2 字节。 */
        class ClearBlocks(val localIndices: ShortArray) : Op

        /**
         * 批量逐块球壳雕刻原语（适用于爆炸掩体遮挡壳层、混合材质弹坑与单点球挖）：
         * 统一爆心 `origin`、毛刺 `roughness` 与随机种子 `seed`，每块独立携带 16 位定点半径（0.5mm 精度），
         * 每块仅 4 字节。
         */
        class PerBlockSphere(
            val originX: Double,
            val originY: Double,
            val originZ: Double,
            val roughness: Float,
            val seed: Int,
            val localIndices: ShortArray,
            val quantizedRadii: ShortArray
        ) : Op

        /**
         * 线段圆台雕刻原语（适用于动能弹穿孔、跳弹擦痕与光束切割）：
         * 仅列出服务端核准且未崩塌的方块局部索引，每块仅 2 字节。
         */
        class ConeCarve(
            val startX: Double,
            val startY: Double,
            val startZ: Double,
            val endX: Double,
            val endY: Double,
            val endZ: Double,
            val startRadius: Float,
            val endRadius: Float,
            val roughness: Float,
            val seed: Int,
            val localIndices: ShortArray
        ) : Op
    }

    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        private const val KIND_CLEAR = 0
        private const val KIND_PER_BLOCK_SPHERE = 1
        private const val KIND_CONE = 2

        /** 客户端接收处理器，由客户端模块在启动时注入。 */
        @Volatile
        var clientHandler: ((SectionVoxelOpsPayload) -> Unit)? = null

        @JvmStatic
        fun handleInClient(payload: SectionVoxelOpsPayload, context: IPayloadContext) {
            context.enqueueWork {
                clientHandler?.invoke(payload)
            }
        }

        @JvmStatic
        val STREAM_CODEC: StreamCodec<FriendlyByteBuf, SectionVoxelOpsPayload> = StreamCodec.of(
            { buf, payload ->
                buf.writeVarInt(payload.sectionPos.x())
                buf.writeVarInt(payload.sectionPos.y())
                buf.writeVarInt(payload.sectionPos.z())
                buf.writeVarInt(payload.ops.size)
                for (op in payload.ops) {
                    when (op) {
                        is Op.ClearBlocks -> {
                            buf.writeByte(KIND_CLEAR)
                            buf.writeVarInt(op.localIndices.size)
                            for (idx in op.localIndices) {
                                buf.writeShort(idx.toInt())
                            }
                        }

                        is Op.PerBlockSphere -> {
                            buf.writeByte(KIND_PER_BLOCK_SPHERE)
                            buf.writeDouble(op.originX)
                            buf.writeDouble(op.originY)
                            buf.writeDouble(op.originZ)
                            buf.writeFloat(op.roughness)
                            buf.writeInt(op.seed)
                            val n = minOf(op.localIndices.size, op.quantizedRadii.size)
                            buf.writeVarInt(n)
                            for (i in 0 until n) {
                                buf.writeShort(op.localIndices[i].toInt())
                                buf.writeShort(op.quantizedRadii[i].toInt())
                            }
                        }

                        is Op.ConeCarve -> {
                            buf.writeByte(KIND_CONE)
                            buf.writeDouble(op.startX)
                            buf.writeDouble(op.startY)
                            buf.writeDouble(op.startZ)
                            buf.writeDouble(op.endX)
                            buf.writeDouble(op.endY)
                            buf.writeDouble(op.endZ)
                            buf.writeFloat(op.startRadius)
                            buf.writeFloat(op.endRadius)
                            buf.writeFloat(op.roughness)
                            buf.writeInt(op.seed)
                            buf.writeVarInt(op.localIndices.size)
                            for (idx in op.localIndices) {
                                buf.writeShort(idx.toInt())
                            }
                        }
                    }
                }
            },
            { buf ->
                val sx = buf.readVarInt()
                val sy = buf.readVarInt()
                val sz = buf.readVarInt()
                val opCount = buf.readVarInt().coerceIn(0, 4096)
                val ops = ArrayList<Op>(opCount)
                repeat(opCount) {
                    when (buf.readUnsignedByte().toInt()) {
                        KIND_CLEAR -> {
                            val n = buf.readVarInt().coerceIn(0, VoxelBitMath.VOXEL_COUNT)
                            val indices = ShortArray(n) { buf.readShort() }
                            ops.add(Op.ClearBlocks(indices))
                        }

                        KIND_PER_BLOCK_SPHERE -> {
                            val ox = buf.readDouble()
                            val oy = buf.readDouble()
                            val oz = buf.readDouble()
                            val roughness = buf.readFloat()
                            val seed = buf.readInt()
                            val n = buf.readVarInt().coerceIn(0, VoxelBitMath.VOXEL_COUNT)
                            val indices = ShortArray(n)
                            val radii = ShortArray(n)
                            for (i in 0 until n) {
                                indices[i] = buf.readShort()
                                radii[i] = buf.readShort()
                            }
                            ops.add(Op.PerBlockSphere(ox, oy, oz, roughness, seed, indices, radii))
                        }

                        KIND_CONE -> {
                            val sxp = buf.readDouble()
                            val syp = buf.readDouble()
                            val szp = buf.readDouble()
                            val exp = buf.readDouble()
                            val eyp = buf.readDouble()
                            val ezp = buf.readDouble()
                            val sr = buf.readFloat()
                            val er = buf.readFloat()
                            val roughness = buf.readFloat()
                            val seed = buf.readInt()
                            val n = buf.readVarInt().coerceIn(0, VoxelBitMath.VOXEL_COUNT)
                            val indices = ShortArray(n) { buf.readShort() }
                            ops.add(Op.ConeCarve(sxp, syp, szp, exp, eyp, ezp, sr, er, roughness, seed, indices))
                        }
                    }
                }
                SectionVoxelOpsPayload(SectionPos.of(sx, sy, sz), ops)
            }
        )

        @JvmStatic
        val TYPE = CustomPacketPayload.Type<SectionVoxelOpsPayload>(
            ResourceLocation.fromNamespaceAndPath(SparkCore.MOD_ID, "section_voxel_ops")
        )
    }
}
