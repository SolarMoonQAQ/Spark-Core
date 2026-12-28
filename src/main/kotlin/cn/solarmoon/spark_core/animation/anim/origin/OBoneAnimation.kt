package cn.solarmoon.spark_core.animation.anim.origin

import cn.solarmoon.spark_core.animation.anim.AnimInstance
import cn.solarmoon.spark_core.util.toRadians
import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import org.joml.Vector3f
import java.util.Optional

/**
 * 骨骼动画，是一个完整动画的一部分，是动画的最小单位，受animation制约和控制
 */
data class OBoneAnimation @JvmOverloads constructor(
    val rotation: LinkedHashMap<Float, OKeyFrame>,
    val position: LinkedHashMap<Float, OKeyFrame>,
    val scale: LinkedHashMap<Float, OKeyFrame>,
    val ikWeight: OScalarTrack? = null
) {

    /** 保留旧动画中空骨骼条目的默认变换。只有权重的条目不占用变换通道。 */
    val hasTransform: Boolean
        get() = ikWeight == null || rotation.isNotEmpty() || position.isNotEmpty() || scale.isNotEmpty()

    /**
     * 当前骨骼动画所从属的动画，会在动画加载时赋值，因此只要在世界内调用无需担心为null
     */
    var rootAnimation: OAnimation? = null

    /**
     * 播放层已将循环时间折回片段内。按 Blockbench 默认行为，轨道两端保持最近关键帧，
     * 仅空轨道取通道默认值。单帧也要在采样时求值，因为该帧可能包含随时间变化的表达式。
     */
    private fun getPresentAnimValue(
        valueMap: LinkedHashMap<Float, OKeyFrame>,
        time: Float,
        anim: AnimInstance,
        defaultValue: Vector3f
    ): Vector3f {
        val frames = valueMap.entries.iterator()
        if (!frames.hasNext()) return defaultValue

        var left = frames.next()
        // 分离关键帧在命中时取 pre，越过容差后才从 post 出发。
        if (time - left.key < KEY_TIME_EPSILON) return left.value.pre.eval(anim, time)
        var previous = left.value
        while (frames.hasNext()) {
            val right = frames.next()
            if (kotlin.math.abs(time - right.key) < KEY_TIME_EPSILON) return right.value.pre.eval(anim, time)
            if (time < right.key) {
                val progress = (time - left.key) / (right.key - left.key)
                // 一次遍历已找齐插值点，避免从表头再遍历四遍。
                val following = if (frames.hasNext()) frames.next().value else right.value
                return right.value.interpolation.interpolate(
                    progress, previous, left.value, right.value, following, anim, time
                )
            }
            previous = left.value
            left = right
        }
        return left.value.post.eval(anim, time)
    }

    /**
     * 获取当前绑定实体在当前动画的当前tick所对应的旋转值，也就是说该值没有额外加工，仅是代表了动画文件里某一tick的旋转
     * @return 进行过基础偏移后的旋转弧度角
     */
    fun getAnimRotAt(time: Float, anim: AnimInstance): Vector3f {
        return getPresentAnimValue(rotation, time, anim, Vector3f()).mul(-1f,-1f,1f).toRadians()
    }

    /**
     * 获取当前绑定实体在当前动画的当前tick所对应的位移值，也就是说该值没有额外加工，仅是代表了动画文件里某一tick的位移
     * @return 获取指定tick位置的位移数值，首尾区间外保持对应端点的位置
     */
    fun getAnimPosAt(time: Float, anim: AnimInstance): Vector3f {
        return getPresentAnimValue(position, time, anim, Vector3f()).mul(-1/16f,1/16f,1/16f)
    }

    /**
     * 获取当前绑定实体在当前动画的当前tick所对应的缩放值，也就是说该值没有额外加工，仅是代表了动画文件里某一tick的缩放
     * @return 获取指定tick位置的缩放数值，首尾区间外保持对应端点的位置
     */
    fun getAnimScaleAt(time: Float, anim: AnimInstance): Vector3f {
        return getPresentAnimValue(scale, time, anim, Vector3f(1f))
    }

//    fun getKeyAnimDataAt(time: Double): KeyAnimData {
//        return KeyAnimData(
//            getAnimPosAt(time).toVec3(),
//            getAnimRotAt(time).toVec3(),
//            getAnimScaleAt(time).toVec3()
//        )
//    }

    companion object {
        /** Blockbench 判断采样时间命中关键帧的容差，单位为秒。 */
        internal const val KEY_TIME_EPSILON = 1f / 1200f

        @JvmStatic
        val CODEC: Codec<OBoneAnimation> = RecordCodecBuilder.create {
            it.group(
                OKeyFrame.MAP_CODEC.optionalFieldOf("rotation", linkedMapOf()).forGetter { it.rotation },
                OKeyFrame.MAP_CODEC.optionalFieldOf("position", linkedMapOf()).forGetter { it.position },
                OKeyFrame.MAP_CODEC.optionalFieldOf("scale", linkedMapOf()).forGetter { it.scale },
                OScalarTrack.CODEC.optionalFieldOf("ik_weight").forGetter { Optional.ofNullable(it.ikWeight) }
            ).apply(it) { rot, pos, scale, weight -> OBoneAnimation(rot, pos, scale, weight.orElse(null)) }
        }

        @JvmStatic
        val MAP_CODEC = Codec.unboundedMap(Codec.STRING, CODEC).xmap({ LinkedHashMap(it) }, { it })

        @JvmStatic
        val STREAM_CODEC = StreamCodec.composite(
            OKeyFrame.MAP_STREAM_CODEC, OBoneAnimation::rotation,
            OKeyFrame.MAP_STREAM_CODEC, OBoneAnimation::position,
            OKeyFrame.MAP_STREAM_CODEC, OBoneAnimation::scale,
            ByteBufCodecs.optional(OScalarTrack.STREAM_CODEC), { Optional.ofNullable(it.ikWeight) }
        ) { rot, pos, scale, weight -> OBoneAnimation(rot, pos, scale, weight.orElse(null)) }

        @JvmStatic
        val MAP_STREAM_CODEC = ByteBufCodecs.map(
            ::LinkedHashMap,
            ByteBufCodecs.STRING_UTF8,
            STREAM_CODEC
        )
    }

}
