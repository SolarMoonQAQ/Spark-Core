package cn.solarmoon.spark_core.animation.anim.origin

import cn.solarmoon.spark_core.animation.anim.AnimInstance
import com.mojang.serialization.Codec
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.util.Mth
import org.joml.Vector3f
import kotlin.math.max
import kotlin.math.min

enum class InterpolationType {
    LINEAR, CATMULLROM;

    fun lerp(
        progress: Float,
        keyFrames: LinkedHashMap<Float, OKeyFrame>,
        presentIndex: Int,
        anim: AnimInstance,
    ): Vector3f {
        val keys = keyFrames.values
        if (presentIndex == keys.size - 1) return keys.last().post.eval(anim)
        return interpolate(
            min(progress, 1f), keys.elementAt(max(presentIndex - 1, 0)), keys.elementAt(presentIndex),
            keys.elementAt(presentIndex + 1), keys.elementAt(min(presentIndex + 2, keys.size - 1)),
            anim, anim.sharedSampleTime
        )
    }

    internal fun interpolate(
        progress: Float, previous: OKeyFrame, left: OKeyFrame, right: OKeyFrame, following: OKeyFrame,
        anim: AnimInstance, time: Float
    ): Vector3f {
        // 未映射素材的控制点可能写变量或消耗随机数，保留原求值顺序。
        val legacy = !anim.hasTrackTimes
        return when (this) {
            LINEAR -> {
                if (legacy && !previous.pre.numeric) previous.pre.eval(anim, time)
                val kNow = left.post.eval(anim, time)
                val kTarget = right.pre.eval(anim, time)
                if (legacy && !following.post.numeric) following.post.eval(anim, time)
                val x = Mth.lerp(progress.toDouble(), kNow.x.toDouble(), kTarget.x.toDouble())
                val y = Mth.lerp(progress.toDouble(), kNow.y.toDouble(), kTarget.y.toDouble())
                val z = Mth.lerp(progress.toDouble(), kNow.z.toDouble(), kTarget.z.toDouble())
                kNow.set(x.toFloat(), y.toFloat(), z.toFloat())
            }

            CATMULLROM -> {
                val kPre = previous.pre.eval(anim, time)
                val kNow = left.post.eval(anim, time)
                val kTarget = right.pre.eval(anim, time)
                val kPost = following.post.eval(anim, time)
                val x =
                    Mth.catmullrom(progress, kPre.x, kNow.x, kTarget.x, kPost.x)
                val y =
                    Mth.catmullrom(progress, kPre.y, kNow.y, kTarget.y, kPost.y)
                val z =
                    Mth.catmullrom(progress, kPre.z, kNow.z, kTarget.z, kPost.z)
                kNow.set(x, y, z)
            }
        }
    }

    companion object {
        @JvmStatic
        val CODEC: Codec<InterpolationType> = Codec.STRING.xmap(
            { name -> valueOf(name.uppercase()) },
            { type -> type.name.lowercase() }
        )

        @JvmStatic
        val STREAM_CODEC = object : StreamCodec<FriendlyByteBuf, InterpolationType> {
            override fun decode(buffer: FriendlyByteBuf): InterpolationType {
                return buffer.readEnum(InterpolationType::class.java)
            }

            override fun encode(buffer: FriendlyByteBuf, value: InterpolationType) {
                buffer.writeEnum(value)
            }
        }
    }

}