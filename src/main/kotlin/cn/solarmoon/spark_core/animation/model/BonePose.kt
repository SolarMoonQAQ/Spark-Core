package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.util.rotLerp
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.math.abs

internal fun Vec3.hidesBone() = abs(x) < 0.001 && abs(y) < 0.001 && abs(z) < 0.001

class BonePose(
    val model: ModelInstance,
    val name: String
) {

    // 同一 ModelInstance 可以有多份姿态快照，变更只通知实际持有这根骨骼的姿态。
    private var owner: ModelPose? = null

    internal constructor(owner: ModelPose, name: String) : this(owner.model, name) {
        this.owner = owner
    }

    internal var physicsTransform = KeyAnimData.IDENTITY
        private set

    internal var oLocalTransform = KeyAnimData.IDENTITY
        set(value) {
            field = value
            owner?.invalidateRenderPose()
        }
    internal var localTransform = KeyAnimData.IDENTITY
        set(value) {
            field = value
            owner?.invalidateRenderPose()
        }

    /**
     * 物理线程写入当前混合姿态，供同一步读取。渲染样本由主线程通过 [setChanged] 发布。
     */
    internal fun updateInternal(newData: KeyAnimData) {
        physicsTransform = newData
    }

    /**
     * 主线程调用，将物理线程写入的动画数据发布到本地变换（双缓冲，供渲染插值）。
     */
    internal fun setChanged() {
        oLocalTransform = localTransform
        localTransform = physicsTransform
    }

    fun getLocalPosition(partialTicks: Number = 1.0) = oLocalTransform.position.lerp(localTransform.position, partialTicks.toDouble())

    fun getLocalRotation(partialTicks: Number = 1.0) = oLocalTransform.rotation.rotLerp(localTransform.rotation, partialTicks.toDouble())

    fun getLocalScale(partialTicks: Number = 1.0) = oLocalTransform.scale.lerp(localTransform.scale, partialTicks.toDouble())
    
    fun getLocalTransform(partialTicks: Number = 1.0) = oLocalTransform.lerp(localTransform, partialTicks.toDouble())
    
    /** 计算当前骨骼的局部变换；默认取最新姿态采样，找不到骨骼定义时返回单位矩阵。 */
    @JvmOverloads
    fun getLocalTransformMatrix(partialTicks: Number = 1.0): Matrix4f {
        val bone = model.origin.getBone(name) ?: return Matrix4f()
        return getLocalTransformMatrix(bone, partialTicks)
    }

    /** 使用调用方已校验的骨骼定义，避免与采样期间换代的模型资源混用。 */
    internal fun getLocalTransformMatrix(bone: OBone, partialTicks: Number) =
        writeLocalTransform(bone, partialTicks, getLocalScale(partialTicks), Matrix4f())

    internal fun writeLocalTransform(bone: OBone, partialTicks: Number, scale: Vec3, dest: Matrix4f) = dest.apply {
        identity()
        translate(bone.pivot.toVector3f())
        translate(getLocalPosition(partialTicks).toVector3f())
        rotateZYX(getLocalRotation(partialTicks).add(bone.rotation).toVector3f())
        scale(scale.x.toFloat(), scale.y.toFloat(), scale.z.toFloat())
        translate(bone.pivot.toVector3f().negate())
    }

    fun getSpaceBoneMatrix(partialTick: Number = 1f): Matrix4f {
        val ma = Matrix4f()
        val bone = model.origin.getBone(name)
        bone?.applyTransformWithParents(model.pose, ma, partialTick.toFloat())
        return ma
    }

    fun getSpaceBonePivotMatrix(partialTicks: Number = 1f): Matrix4f {
        val ma = getSpaceBoneMatrix(partialTicks)
        val bone = model.origin.getBone(name) ?: return ma
        ma.translate(bone.pivot.toVector3f())
        return ma
    }

    fun getSpaceBonePivot(offset: Vec3 = Vec3.ZERO, partialTick: Number = 1f): Vector3f {
        val bone = model.origin.getBone(name) ?: return Vector3f()
        val spaceMatrix = getSpaceBoneMatrix(partialTick)
        return spaceMatrix.transformPosition(bone.pivot.add(offset).toVector3f())
    }

    /**
     * 获取骨骼在世界位置的变换矩阵
     */
    fun getWorldBoneMatrix(partialTick: Number = 1f): Matrix4f {
        val ma = model.animatable.getWorldPositionMatrix(partialTick.toFloat())
        return ma.mul(getSpaceBoneMatrix(partialTick))
    }

    fun getWorldBonePivotMatrix(partialTicks: Number = 1f): Matrix4f {
        return model.animatable.getWorldPositionMatrix(partialTicks.toFloat()).mul(getSpaceBonePivotMatrix(partialTicks))
    }

    fun getWorldBonePivot(offset: Vec3 = Vec3.ZERO, partialTicks: Number = 1f): Vector3f {
        return model.animatable.getWorldPositionMatrix(partialTicks.toFloat()).transformPosition(getSpaceBonePivot(offset, partialTicks))
    }

    internal fun copyFrom(source: BonePose) {
        physicsTransform = source.physicsTransform
        oLocalTransform = source.oLocalTransform
        localTransform = source.localTransform
    }

    fun copy() = BonePose(model, name).also { it.copyFrom(this) }

}
