package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.util.toQuaternionf
import cn.solarmoon.spark_core.util.toVec3
import org.joml.Quaternionf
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

    fun getBoneWeight(boneName: String): Float {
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
        if (boneName !in boneNames) return 0.0f
        if (animations.size == 1) return animations.maxOf { it.currentWeight }
        // 多实例层：层权重必须与 [blendBone] 的层内分母同源，即「含该骨骼的参与实例权重和」，封顶 1。
        // 恒返回 1.0f 时，层内分母（旧实现为全部实例权重和）与层权重不同源，参与实例会被压小或放大。
        var participatingWeight = 0f
        for (anim in animations) {
            if (anim.origin.hasTransform(boneName)) participatingWeight += anim.currentWeight
        }
        return participatingWeight.coerceAtMost(1f)
    }

    /** 同一物理步内判定该层是否正在为骨骼提供变换。 */
    fun hasTransformContribution(boneName: String): Boolean = getBoneWeight(boneName) > 0f

    val isPlaying get() = synchronized(animations) { animations.isNotEmpty() }

    // ==== blendBone 热路径临时对象复用（仅在 physTick 中调用，物理线程串行安全） ====

    /** 骨骼混合累积位移（每帧复用） */
    private val tmpPos = Vector3f()
    /** 骨骼混合累积缩放（每帧复用） */
    private val tmpScale = Vector3f(1f)
    /** 混合基旋转（每帧复用） */
    private val tmpBoneBaseRot = Quaternionf()
    /** 欧拉角结果暂存（每帧复用，避免 getEulerAnglesXYZ 内部分配） */
    private val tmpEulerOut = Vector3f()
    /** 缩放 sub 运算的临时 vec3（每帧复用） */
    private val tmpScaleSub = Vector3f()

    fun blendBone(boneName: String): KeyAnimData {
        val boneBaseRot = tmpBoneBaseRot.identity()

        val pos = tmpPos.zero()
        val rot = boneBaseRot; var participatingWeight = 0f
        // tmpScale 在此充当「缩放增量 Σ((scale_i − 1)·w_i)」的累加器，循环后原地归一化为最终缩放
        val scaleDelta = tmpScale.zero()
        animations.forEach {
            val boneData = it.origin.getBoneAnimation(boneName) ?: return@forEach
            if (!boneData.hasTransform) return@forEach
            val w = it.currentWeight
            val time = it.trackTime(boneName)
            pos.add(boneData.getAnimPosAt(time, it).mul(w))
            scaleDelta.add(boneData.getAnimScaleAt(time, it).mul(w)).sub(tmpScaleSub.set(w, w, w))

            // 旋转按参与实例的原始权重归一（与位置/缩放同源，不变量）
            val origRot = boneData.getAnimRotAt(time, it).toQuaternionf()
            if (participatingWeight == 0f) {
                rot.set(origRot)
            } else {
                val t = w / (participatingWeight + w)
                rot.slerp(origRot, t)
            }
            participatingWeight += w
        }

        // 层内分母 = 含该骨骼的参与实例权重和（不再是「全部实例权重和」）。
        // 进度由 AnimController 取用的层权重 [getBoneWeight] 用同一个和承担，故不与层内归一互相抵消。
        if (participatingWeight <= 0f) {
            return KeyAnimData.IDENTITY
        }
        pos.div(participatingWeight)
        return KeyAnimData(
            pos.toVec3(),
            rot.getEulerAnglesXYZ(tmpEulerOut).toVec3(),
            scaleDelta.div(participatingWeight).add(1f, 1f, 1f).toVec3()
        )
    }

    fun physicsTick(overallSpeed: Float) {
        animations.forEach {
            it.physTick(overallSpeed)
        }

        // 仅当确实有动画被移除时才失效缓存，避免大部分 tick 的无意义重建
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
