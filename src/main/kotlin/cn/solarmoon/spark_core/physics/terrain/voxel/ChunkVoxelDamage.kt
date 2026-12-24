package cn.solarmoon.spark_core.physics.terrain.voxel

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.util.stream.LongStream

/**
 * 挂在 `LevelChunk` 上的稀疏微体素损伤 Attachment 数据。
 * 仅存储存在微体素空洞的方块，未受损区块零序列化开销。
 */
class ChunkVoxelDamage(
    val entries: Long2ObjectOpenHashMap<BlockVoxelDamage> = Long2ObjectOpenHashMap()
) {
    fun isEmpty(): Boolean = entries.isEmpty()

    companion object {
        private data class SerializedEntry(
            val posKey: Long,
            val carvedMask: LongArray,
            val recoverAtGameTime: Long
        )

        private val ENTRY_CODEC: Codec<SerializedEntry> = RecordCodecBuilder.create { instance ->
            instance.group(
                Codec.LONG.fieldOf("p").forGetter { it.posKey },
                Codec.LONG_STREAM.fieldOf("m").forGetter { LongStream.of(*it.carvedMask) },
                Codec.LONG.optionalFieldOf("r", 0L).forGetter { it.recoverAtGameTime }
            ).apply(instance) { pos, stream, recoverAt ->
                SerializedEntry(pos, stream.toArray(), recoverAt)
            }
        }

        @JvmField
        val CODEC: Codec<ChunkVoxelDamage> = ENTRY_CODEC.listOf().xmap(
            { list ->
                val map = Long2ObjectOpenHashMap<BlockVoxelDamage>(list.size)
                for (e in list) {
                    if (e.carvedMask.isEmpty()) continue
                    val fullMask = VoxelBitMath.expandToFull(e.carvedMask)
                    val dmg = BlockVoxelDamage(
                        carvedMask = fullMask,
                        carvedSolidCount = VoxelBitMath.countBits(fullMask),
                        version = 1,
                        recoverAtGameTime = e.recoverAtGameTime
                    )
                    map.put(e.posKey, dmg)
                }
                ChunkVoxelDamage(map)
            },
            { chunkData ->
                val list = ArrayList<SerializedEntry>(chunkData.entries.size)
                val it = chunkData.entries.long2ObjectEntrySet().fastIterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    val trimmed = VoxelBitMath.trimTrailingZeros(entry.value.carvedMask)
                    if (trimmed.isNotEmpty()) {
                        list.add(SerializedEntry(entry.longKey, trimmed, entry.value.recoverAtGameTime))
                    }
                }
                list
            }
        )
    }
}
