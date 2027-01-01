package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.util.rotLerp
import net.minecraft.world.phys.Vec3
import org.joml.Quaterniond
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.math.withSign

data class KeyAnimData(
    val position: Vec3 = Vec3.ZERO,
    val rotation: Vec3 = Vec3.ZERO,
    val scale: Vec3 = Vec3(1.0, 1.0, 1.0)
) {

    companion object {
        internal val IDENTITY = KeyAnimData()
    }

    fun lerp(target: KeyAnimData, progress: Double): KeyAnimData {
        return KeyAnimData(
            position.lerp(target.position, progress),
            rotation.rotLerp(target.rotation, progress),
            scale.lerp(target.scale, progress)
        )
    }

    override fun equals(other: Any?): Boolean {
        return other?.let {
            it is KeyAnimData &&
                    position == it.position &&
                    rotation == it.rotation &&
                    scale == it.scale
        } == true
    }

    override fun hashCode(): Int {
        var result = super.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + rotation.hashCode()
        result = 31 * result + scale.hashCode()
        return result
    }

}

/** 物理线程把混合结果写回模型使用的 ZYX 欧拉角。正侧向时 X 与 Z 耦合，令 Z 为零并保留合成角。 */
internal fun Quaterniond.toBoneAngles(): Vec3 {
    val m00 = w * w + x * x - y * y - z * z
    val m10 = 2 * (x * y + w * z)
    val sinY = 2 * (w * y - x * z)
    val cosY = sqrt(m00 * m00 + m10 * m10)
    if (cosY < 1e-6) {
        val coupled = atan2(2 * (w * x - y * z), w * w - x * x + y * y - z * z)
        return Vec3(coupled, (PI / 2).withSign(sinY), 0.0)
    }
    val rx = atan2(2 * (w * x + y * z), w * w - x * x - y * y + z * z)
    return Vec3(rx, atan2(sinY, cosY), atan2(m10, m00))
}
