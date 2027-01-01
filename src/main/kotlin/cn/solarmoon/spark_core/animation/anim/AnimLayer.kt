package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.util.toVec3
import org.joml.Quaterniond
import org.joml.Vector3f

class AnimLayer {

    /** 物理线程拥有的集合；跨线程读取请使用 [snapshotAnimations]。 */
    val animations = LinkedHashSet<AnimInstance>()

    /** 把复制本身和增删互斥；回调在锁外执行。 */
    fun snapshotAnimations(): List<AnimInstance> = synchronized(animations) { animations.toList() }

    internal fun addAnimation(anim: AnimInstance) = synchronized(animations) {
        if (animations.add(anim)) cachedBoneNames = null
    }

    var blendMode = BlendMode.OVERRIDE

    /**
     * 本层有变换贡献的骨骼名缓存，忽略只提供 IK 权重的条目。
     * <p>
     * null 表示缓存已失效，下次 getBoneWeight 调用时重建。
     * 由物理线程读写，动画加入或离开层时失效。
     */
    private var cachedBoneNames: Set<String>? = null

    private fun containsBone(boneName: String): Boolean {
        // 惰性重建：避免每帧 O(n×m) 扫描 animations.all { bones.contains }
        var boneNames = cachedBoneNames
        if (boneNames == null) {
            boneNames = HashSet(animations.size * 16)  // 预估容量减少 resize
            for (anim in animations) {
                for ((name, track) in anim.origin.bones) {
                    if (track.hasTransform) boneNames.add(name)
                }
            }
            cachedBoneNames = boneNames
        }
        return boneName in boneNames
    }

    fun getBoneWeight(boneName: String): Float {
        if (!containsBone(boneName)) return 0.0f
        if (animations.size == 1) return animations.first().currentWeight.coerceAtMost(1f)
        // 层间权重对参与该骨骼的实例求和并封顶，层内归一化保留各实例的相对权重。
        var participatingWeight = 0f
        for (anim in animations) {
            if (anim.origin.hasTransform(boneName)) participatingWeight += anim.currentWeight
        }
        return participatingWeight.coerceAtMost(1f)
    }

    /** 同一物理步内判定该层是否正在为骨骼提供变换。 */
    fun hasTransformContribution(boneName: String): Boolean = getBoneWeight(boneName) > 0f

    val isPlaying get() = synchronized(animations) { animations.isNotEmpty() }

    private val tmpClipRot = Quaterniond()

    fun blendBone(boneName: String): KeyAnimData {
        val pos = Vector3f()
        val rot = Quaterniond()
        val scale = Vector3f()
        if (sampleBone(boneName, pos, rot, scale) == 0f) return KeyAnimData.IDENTITY
        return KeyAnimData(pos.toVec3(), rot.toBoneAngles(), scale.toVec3())
    }

    /**
     * 物理线程将层内姿态写入调用方复用的缓冲区。各片段在模型的 ZYX 旋转顺序下混合，层间直接传递四元数。
     * @return 参与该骨骼的权重和，上限为 1。零表示本层没有贡献，调用方忽略缓冲区。
     */
    internal fun sampleBone(boneName: String, pos: Vector3f, rot: Quaterniond, scale: Vector3f): Float {
        if (!containsBone(boneName)) return 0f
        var participatingWeight = 0f
        pos.zero()
        scale.zero()
        animations.forEach {
            val w = it.currentWeight
            if (w == 0f) return@forEach
            val boneData = it.origin.getBoneAnimation(boneName) ?: return@forEach
            if (!boneData.hasTransform) return@forEach
            val time = it.trackTime(boneName)
            pos.fma(w, boneData.getAnimPosAt(time, it))
            scale.fma(w, boneData.getAnimScaleAt(time, it))

            // 旋转按参与实例的原始权重归一（与位置/缩放同源，不变量）
            val angles = boneData.getAnimRotAt(time, it)
            val origRot = tmpClipRot.rotationZYX(angles.z.toDouble(), angles.y.toDouble(), angles.x.toDouble())
            if (participatingWeight == 0f) {
                rot.set(origRot)
            } else {
                val t = w.toDouble() / (participatingWeight + w)
                rot.slerp(origRot, t)
            }
            participatingWeight += w
        }

        if (participatingWeight <= 0f) return 0f
        pos.div(participatingWeight)
        scale.div(participatingWeight)
        return participatingWeight.coerceAtMost(1f)
    }

    fun physicsTick(overallSpeed: Float) {
        animations.forEach {
            it.physTick(overallSpeed)
        }

        // 仅在实例离开本层时使骨骼名缓存失效。
        synchronized(animations) {
            if (animations.removeIf { it.state == AnimState.IDLE }) {
                cachedBoneNames = null
            }
        }
    }

    fun tick() {
        snapshotAnimations().forEach {
            it.tick()
        }
    }

}
