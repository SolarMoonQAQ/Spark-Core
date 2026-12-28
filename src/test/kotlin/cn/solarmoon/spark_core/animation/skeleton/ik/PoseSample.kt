package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance
import org.joml.Quaternionf
import org.joml.Vector3f

internal class PoseSample(val position: Vector3f? = null, val rotation: Quaternionf? = null,
                          val influence: Float = 1f)

internal fun SkeletonInstance.submitSample(chain: IKChain, sample: PoseSample) {
    with(sample) {
        when {
            position == null -> submitRotation(chain, rotation!!, influence)
            rotation == null -> submitPosition(chain, position, influence)
            else -> submitPose(chain, position, rotation, influence)
        }
    }
}
