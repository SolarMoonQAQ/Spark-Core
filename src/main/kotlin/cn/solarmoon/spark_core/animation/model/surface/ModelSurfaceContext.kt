package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.OBone
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * 单模型、单次操作的内部姿态采样。沿线段生成贴花时，求交和裁剪复用骨骼逆矩阵。
 *
 * @property partialTick 与绘制时一致的有限插值进度。
 */
internal class ModelSurfaceContext(
    val model: ModelInstance, private val partialTick: Float, modelToReference: Matrix4dc = Matrix4d()
) {
    /** 本次采样跳过候选骨骼的原因。 */
    enum class SkipReason {
        /** 骨骼或其父链不可见，或者缺少对应姿态。 */
        HIDDEN_OR_MISSING_POSE,
        /** 当前模型资源与姿态创建时使用的资源不是同一份。 */
        STALE_POSE,
        /** 骨骼到参考空间的变换无有效仿射逆矩阵。 */
        NON_INVERTIBLE
    }

    init { require(partialTick.isFinite()) }

    val origin = model.origin
    private val root = Matrix4d(modelToReference)
    private val inverses = mutableMapOf<String, Matrix4d?>()
    private val skipped = mutableMapOf<String, SkipReason>()

    /** 本次操作各被跳过骨骼的原因，供内部诊断。 */
    fun diagnostics(): Map<String, SkipReason> = skipped.toMap()

    /** 返回参考空间到骨骼局部空间的缓存矩阵，调用方不得原地修改。 */
    fun referenceToBone(bone: OBone): Matrix4d? {
        if (inverses.containsKey(bone.name)) return inverses[bone.name]
        val inverse = when {
            origin !== model.pose.sourceOrigin -> skip(bone, SkipReason.STALE_POSE)
            !bone.isVisibleAt(model.pose, partialTick) -> skip(bone, SkipReason.HIDDEN_OR_MISSING_POSE)
            else -> inverseInBone(bone) ?: skip(bone, SkipReason.NON_INVERTIBLE)
        }
        inverses[bone.name] = inverse
        return inverse
    }

    private fun inverseInBone(bone: OBone): Matrix4d? {
        val chain = mutableListOf<OBone>()
        var current: OBone? = bone
        while (current != null) {
            chain += current
            current = current.getParent()
        }
        val transform = Matrix4d(root)
        for (i in chain.indices.reversed()) {
            val node = chain[i]
            transform.mul(Matrix4d(model.pose.getBonePose(node.name).getLocalTransformMatrix(node, partialTick)))
        }
        return transform.inverseSurfaceAffine()
    }

    private fun skip(bone: OBone, reason: SkipReason): Nothing? {
        skipped[bone.name] = reason
        if (reason != SkipReason.HIDDEN_OR_MISSING_POSE && logger.isDebugEnabled) {
            val now = System.nanoTime()
            val last = lastLog.get()
            if ((last == 0L || now - last >= 5_000_000_000L) && lastLog.compareAndSet(last, now)) {
                logger.debug("表面操作跳过模型 {} 的骨骼 {}：{}", model.index, bone.name, reason)
            }
        }
        return null
    }

    private companion object {
        val logger = LoggerFactory.getLogger(ModelSurfaceContext::class.java)
        val lastLog = AtomicLong()
    }
}
