package cn.solarmoon.spark_core.visual_effect.camera_shake

import cn.solarmoon.spark_core.registry.common.SparkVisualEffects
import net.minecraft.network.FriendlyByteBuf

data class CameraShakePayload(
    val time: Int,
    val strength: Float,
    val frequency: Float,
) {

    fun encode(buf: FriendlyByteBuf) {
        buf.writeInt(time)
        buf.writeFloat(strength)
        buf.writeFloat(frequency)
    }

    companion object {
        @JvmStatic
        fun decode(buf: FriendlyByteBuf): CameraShakePayload {
            return CameraShakePayload(buf.readInt(), buf.readFloat(), buf.readFloat())
        }

        @JvmStatic
        fun handleInClient(payload: CameraShakePayload) {
            SparkVisualEffects.CAMERA_SHAKE.shake(payload.time, payload.strength, payload.frequency)
        }
    }

}