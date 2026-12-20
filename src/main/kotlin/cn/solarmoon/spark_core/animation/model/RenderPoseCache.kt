package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.model.origin.OBone
import org.joml.Matrix3f
import org.joml.Matrix4f
import java.util.IdentityHashMap

/** 每份姿态只保留最近一次插值的模型空间变换。外部刚体、相机和 HUD 矩阵由每次绘制另行组合。 */
internal class RenderPoseCache {
    private var generation = 0L
    private var lastPartialTick = Float.NaN
    private val entries = IdentityHashMap<OBone, Transform>()
    private val pending = ArrayList<Transform>()

    /** 合并一次 publish 和后续 onBoneUpdate 的所有写入，下次取样时统一换代。 */
    fun invalidate() {
        lastPartialTick = Float.NaN
    }

    /** 返回值由缓存持有，调用方只读。隐藏骨骼、缺失姿态及循环父链均不可绘制。 */
    fun resolve(pose: ModelPose, bone: OBone, partialTick: Float): Transform? {
        if (lastPartialTick != partialTick) {
            generation++
            lastPartialTick = partialTick
        }

        // 从请求的骨骼上行到最近的已求值祖先，再按父子顺序补齐。避免依赖文件顺序或递归深度。
        pending.clear()
        var current: OBone? = bone
        var parent: Transform? = null
        while (current != null) {
            if (pending.size >= pose.bonePoses.size) return null
            val entry = entries[current] ?: Transform(current).also { entries[it.bone] = it }
            if (entry.generation == generation) {
                parent = entry
                break
            }
            pending.add(entry)
            current = current.getParent()
        }
        for (i in pending.lastIndex downTo 0) {
            val entry = pending[i]
            val sample = pose.bonePoses[entry.bone.name] ?: return null
            entry.visible = parent?.visible != false && entry.update(sample, partialTick, parent)
            entry.generation = generation
            parent = entry
        }
        return parent?.takeIf { it.visible }
    }

    class Transform(val bone: OBone) {
        var generation = 0L
        var visible = false
        val position = Matrix4f()
        val normal = Matrix3f()

        fun update(sample: BonePose, partialTick: Float, parent: Transform?): Boolean {
            val scale = sample.getLocalScale(partialTick)
            if (scale.hidesBone()) return false
            sample.writeLocalTransform(bone, partialTick, scale, position)
            normal.set(position).invert().transpose()
            if (parent != null) {
                parent.position.mul(position, position)
                parent.normal.mul(normal, normal)
            }
            return true
        }
    }
}
