package cn.solarmoon.spark_core.animation.anim.origin

import cn.solarmoon.spark_core.animation.anim.AnimInstance
import cn.solarmoon.spark_core.js.molang.JSMolangValue
import cn.solarmoon.spark_core.js.molang.evalAsDouble
import com.mojang.datafixers.util.Either
import com.mojang.serialization.Codec
import com.mojang.serialization.DataResult
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.network.codec.ByteBufCodecs
import java.util.Optional

/** 模型无关的单值动画轨道。时间为片段内秒数，采样不做坐标或角度转换。 */
class OScalarTrack private constructor(private val keys: List<Key>) {
    private data class Key(val time: Float, val value: Value)

    private data class Value(val pre: JSMolangValue, val post: JSMolangValue)

    /** 使用片段折回后的时间。即使只有一个关键帧，其表达式也要按当前实例重新求值。 */
    fun sample(anim: AnimInstance): Float = sample(anim, anim.sharedSampleTime)

    fun sample(anim: AnimInstance, time: Float): Float {
        if (!time.isFinite()) return Float.NaN
        val index = keys.binarySearchBy(time) { it.time }
        if (index >= 0) return keys[index].value.pre.evalAsDouble(anim, time).toFloat()
        val next = -index - 1
        if (next == 0) return keys.first().value.pre.evalAsDouble(anim, time).toFloat()
        val left = keys[next - 1]
        if (time - left.time < OBoneAnimation.KEY_TIME_EPSILON) return left.value.pre.evalAsDouble(anim, time).toFloat()
        if (next == keys.size) return left.value.post.evalAsDouble(anim, time).toFloat()
        val right = keys[next]
        if (right.time - time < OBoneAnimation.KEY_TIME_EPSILON) return right.value.pre.evalAsDouble(anim, time).toFloat()
        val t = (time.toDouble() - left.time) / (right.time.toDouble() - left.time)
        val from = left.value.post.evalAsDouble(anim, time)
        val to = right.value.pre.evalAsDouble(anim, time)
        return (from + (to - from) * t).toFloat()
    }

    override fun equals(other: Any?): Boolean = other is OScalarTrack && keys == other.keys

    override fun hashCode(): Int = keys.hashCode()

    companion object {
        private val linearMode = Codec.STRING.validate { mode ->
            if (mode.equals("linear", ignoreCase = true)) DataResult.success(mode)
            else DataResult.error { "Unsupported scalar lerp_mode '$mode'" }
        }

        private val split: Codec<Value> = RecordCodecBuilder.create { instance ->
            instance.group(
                JSMolangValue.CODEC.optionalFieldOf("pre").forGetter { Optional.of(it.pre) },
                JSMolangValue.CODEC.fieldOf("post").forGetter { it.post },
                linearMode.optionalFieldOf("lerp_mode", "linear").forGetter { "linear" }
            ).apply(instance) { pre, post, _ -> Value(pre.orElse(post), post) }
        }

        private val valueCodec: Codec<Value> = Codec.either(JSMolangValue.CODEC, split).xmap(
            { value -> value.map({ Value(it, it) }, { it }) },
            { if (it.pre == it.post) Either.left(it.pre) else Either.right(it) }
        )

        private fun decodeKeys(raw: Map<String, Value>): DataResult<OScalarTrack> {
            if (raw.isEmpty()) return DataResult.error { "Empty scalar track" }
            val keys = ArrayList<Key>(raw.size)
            for ((text, value) in raw) {
                val time = text.toFloatOrNull()
                if (time == null || !time.isFinite()) return DataResult.error { "Invalid scalar key time '$text'" }
                keys.add(Key(time, value))
            }
            keys.sortBy { it.time }
            for (i in 1 until keys.size) {
                if (keys[i - 1].time == keys[i].time) return DataResult.error { "Duplicate scalar key time ${keys[i].time}" }
            }
            return DataResult.success(OScalarTrack(keys))
        }

        private val timed: Codec<OScalarTrack> = Codec.unboundedMap(Codec.STRING, valueCodec)
            .comapFlatMap(::decodeKeys) { track -> track.keys.associate { it.time.toString() to it.value } }

        @JvmStatic
        val CODEC: Codec<OScalarTrack> = Codec.either(JSMolangValue.CODEC, timed).xmap(
            { track -> track.map({ OScalarTrack(listOf(Key(0f, Value(it, it)))) }, { it }) },
            { track ->
                val key = track.keys.singleOrNull()
                if (key != null && key.time == 0f && key.value.pre == key.value.post) Either.left(key.value.pre)
                else Either.right(track)
            }
        )

        @JvmStatic
        val STREAM_CODEC = ByteBufCodecs.fromCodec(CODEC)
    }
}
