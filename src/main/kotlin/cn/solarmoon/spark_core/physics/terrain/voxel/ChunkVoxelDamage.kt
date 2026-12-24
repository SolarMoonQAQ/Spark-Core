package cn.solarmoon.spark_core.physics.terrain.voxel

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import java.util.stream.LongStream

/**
 * 按 `LevelChunk` 存储的稀疏微体素损伤数据（1.20.1 Forge 随区块 NBT `ChunkDataEvent` 持久化）。
 * 仅存储存在微体素空洞的方块，未受损区块零序列化开销。
 */
class ChunkVoxelDamage(
    val entries: Long2ObjectOpenHashMap<BlockVoxelDamage> = Long2ObjectOpenHashMap()
) {
    fun isEmpty(): Boolean = entries.isEmpty()

    fun writeToNbt(): ListTag {
        val list = ListTag()
        val it = entries.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val trimmed = VoxelBitMath.trimTrailingZeros(entry.value.carvedMask)
            if (trimmed.isEmpty()) continue
            val tag = CompoundTag()
            tag.putLong("p", entry.longKey)
            tag.putLongArray("m", trimmed)
            if (entry.value.recoverAtGameTime > 0L) {
                tag.putLong("r", entry.value.recoverAtGameTime)
            }
            list.add(tag)
        }
        return list
    }

    companion object {
        const val NBT_KEY = "spark_core_voxel_damage"

        fun readFromNbt(list: ListTag): ChunkVoxelDamage {
            val map = Long2ObjectOpenHashMap<BlockVoxelDamage>(list.size)
            for (i in 0 until list.size) {
                val tag = list.getCompound(i)
                val trimmed = tag.getLongArray("m")
                if (trimmed.isEmpty()) continue
                val fullMask = VoxelBitMath.expandToFull(trimmed)
                val dmg = BlockVoxelDamage(
                    carvedMask = fullMask,
                    carvedSolidCount = VoxelBitMath.countBits(fullMask),
                    version = 1,
                    recoverAtGameTime = tag.getLong("r")
                )
                map.put(tag.getLong("p"), dmg)
            }
            return ChunkVoxelDamage(map)
        }

        fun readFromChunkTag(chunkTag: CompoundTag): ChunkVoxelDamage? {
            if (!chunkTag.contains(NBT_KEY, Tag.TAG_LIST.toInt())) return null
            val list = chunkTag.getList(NBT_KEY, Tag.TAG_COMPOUND.toInt())
            if (list.isEmpty()) return null
            val data = readFromNbt(list)
            return if (data.isEmpty()) null else data
        }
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
