package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f

class ModelPose private constructor(
    val model: ModelInstance,
    internal val sourceOrigin: OModel
) {

    /** 固定本份姿态的原始模型，避免资源重载时混用两套骨骼。 */
    constructor(model: ModelInstance) : this(model, model.origin)

    val bonePoses = hashMapOf<String, BonePose>()

    /**
     * 骨骼姿态预缓存列表，与 [bonePoses] 存储相同的 BonePose 实例（同一引用），
     * 顺序与 origin.bones 一致。热路径直接 for 循环遍历，消除双重映射开销。
     */
    val bonePoseList: List<BonePose>

    // 仅渲染线程按需创建。服务端、物理采样和姿态副本不共享渲染矩阵。
    private var renderCache: RenderPoseCache? = null

    internal fun renderTransform(bone: OBone, partialTick: Float): RenderPoseCache.Transform? {
        val cache = renderCache ?: RenderPoseCache().also { renderCache = it }
        return cache.resolve(this, bone, partialTick)
    }

    internal fun invalidateRenderPose() {
        renderCache?.invalidate()
    }

    init {
        val entries = ArrayList<BonePose>(sourceOrigin.bones.size)
        for (bone in sourceOrigin.bones.values) {
            val pose = BonePose(this, bone.name)
            bonePoses[bone.name] = pose
            entries.add(pose)
        }
        this.bonePoseList = entries
    }

    fun getBonePose(name: String) = bonePoses[name]!! // 理论上骨骼组创建时已经根据当前origin获取了所有骨骼，所以不存在不存在的骨骼

    fun getBonePoseOrCreateEmpty(name: String) = bonePoses.getOrPut(name) { BonePose(this, name) }

    /** 物理线程读取本子步最终的局部动画增量，已包含整姿态处理。 */
    fun getPhysicsLocalTransform(name: String): KeyAnimData? = bonePoses[name]?.physicsTransform

    /** 只在提交引用时互斥，确保主线程读取完整的一帧。求解和用户回调都在锁外。 */
    @Synchronized
    internal fun commit(samples: Array<KeyAnimData>) {
        for (i in bonePoseList.indices) bonePoseList[i].updateInternal(samples[i])
    }

    @Synchronized
    internal fun publish() {
        for (bone in bonePoseList) bone.setChanged()
    }

    /** 在同一物理线程按名共享源的最终姿态，不重复运行源处理器。固定、缺失骨骼清除旧增量。 */
    @Synchronized
    fun copyPhysicsAnimationFrom(source: ModelPose, fixedBones: Set<String>) {
        for (bone in bonePoseList) {
            val sourceTransform = if (bone.name in fixedBones) null else source.getPhysicsLocalTransform(bone.name)
            val transform = sourceTransform ?: KeyAnimData.IDENTITY
            if (bone.physicsTransform !== transform) bone.updateInternal(transform)
        }
    }

    fun getSpaceBoneLocatorMatrix(name: String, partialTicks: Number = 1.0): Matrix4f {
        val locator = model.origin.locators[name] ?: return Matrix4f()
        val spaceMatrix = getBonePose(locator.bone.name).getSpaceBoneMatrix(partialTicks)
        return spaceMatrix
            .translate(locator.offset.toVector3f())
            .rotateZYX(locator.rotation.toVector3f())
    }

    fun getSpaceLocator(name: String, offset: Vec3 = Vec3.ZERO, partialTicks: Number = 1.0): Vector3f {
        val locatorMatrix = getSpaceBoneLocatorMatrix(name, partialTicks)
        return locatorMatrix.transformPosition(offset.toVector3f())
    }

    fun getWorldBoneLocatorMatrix(name: String, partialTicks: Number = 1.0): Matrix4f {
        return model.animatable.getWorldPositionMatrix(partialTicks.toFloat()).mul(getSpaceBoneLocatorMatrix(name, partialTicks))
    }

    fun getWorldLocator(name: String, offset: Vec3 = Vec3.ZERO, partialTicks: Number = 1.0): Vector3f {
        return model.animatable.getWorldPositionMatrix(partialTicks.toFloat()).transformPosition(getSpaceLocator(name, offset, partialTicks))
    }

    @Synchronized
    fun copy(): ModelPose {
        val copy = ModelPose(model, sourceOrigin)
        for ((key, value) in bonePoses) {
            copy.getBonePoseOrCreateEmpty(key).copyFrom(value)
        }
        return copy
    }
    
}
