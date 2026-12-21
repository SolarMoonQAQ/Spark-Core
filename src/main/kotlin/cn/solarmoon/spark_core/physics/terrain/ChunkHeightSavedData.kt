package cn.solarmoon.spark_core.physics.terrain

import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData
import java.util.concurrent.ConcurrentHashMap

/**
 * 1.20.1 Forge 下的区块实体方块高程索引持久化替代品。
 *
 * 1.21.1 NeoForge 使用 Attachment 随 ServerLevel 保存；1.20.1 改用每个 ServerLevel 的
 * [SavedData]，数据格式为 `keys: long[]` 加上每个 chunk 的 `int[]`（存储时由 ShortArray 扩宽）。
 */
class ChunkHeightSavedData : SavedData() {

    private val intervals = ConcurrentHashMap<Long, ShortArray>()

    fun replace(data: Map<Long, ShortArray>) {
        intervals.clear()
        data.forEach { (key, value) -> intervals[key] = value.copyOf() }
        isDirty = true
    }

    fun toMap(): MutableMap<Long, ShortArray> {
        val result = linkedMapOf<Long, ShortArray>()
        intervals.forEach { (key, value) -> result[key] = value.copyOf() }
        return result
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val keys = intervals.keys.toLongArray()
        tag.putLongArray(KEY_IDS, keys)
        val values = CompoundTag()
        for (key in keys) {
            val arr = intervals[key] ?: continue
            values.putIntArray(key.toString(), IntArray(arr.size) { arr[it].toInt() })
        }
        tag.put(KEY_VALUES, values)
        return tag
    }

    companion object {
        private const val DATA_NAME = "spark_core_chunk_solid_intervals"
        private const val KEY_IDS = "keys"
        private const val KEY_VALUES = "values"

        @JvmStatic
        fun get(level: ServerLevel): ChunkHeightSavedData {
            return level.dataStorage.computeIfAbsent(
                { tag -> load(tag) },
                { ChunkHeightSavedData() },
                DATA_NAME
            )
        }

        private fun load(tag: CompoundTag): ChunkHeightSavedData {
            val data = ChunkHeightSavedData()
            val keys = tag.getLongArray(KEY_IDS)
            val values = tag.getCompound(KEY_VALUES)
            for (key in keys) {
                val arr = values.getIntArray(key.toString())
                if (arr.isNotEmpty()) {
                    data.intervals[key] = ShortArray(arr.size) { arr[it].toShort() }
                }
            }
            return data
        }
    }
}
