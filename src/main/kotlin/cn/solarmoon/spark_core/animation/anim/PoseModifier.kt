package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.OAnimationSet
import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.ModelSkeletonBinding
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance

/** 物理线程每次混合整份姿态后调用一次。只在回调内读写本次 [PoseFrame]。 */
fun interface PoseModifier {
    fun modify(frame: PoseFrame)
}

/**
 * 与 [model] 的骨骼列表同序的物理线程工作区。每次从本步混合增量填充，
 * 未改动的节点保留原始 [KeyAnimData]，回调结束后整帧提交。
 */
class PoseFrame internal constructor(
    val model: ModelInstance,
    val scalars: AnimScalars,
    internal val modifier: PoseModifier,
    internal val animations: OAnimationSet?
) {
    private val indices = model.pose.bonePoseList.mapIndexed { i, bone -> bone.name to i }.toMap()
    internal val samples = Array(indices.size) { KeyAnimData.IDENTITY }
    internal var ik: IKPoseModifier.Session? = null

    operator fun get(name: String): KeyAnimData? = indices[name]?.let { samples[it] }

    operator fun set(name: String, transform: KeyAnimData) {
        samples[indices.getValue(name)] = transform
    }

    internal fun release() {
        ik?.rig?.clearBindings()
        ik = null
    }
}

/**
 * 普通模型的 IK 处理器。按模型和动画集绑定一次，之后在 [Targets.submit] 中更新目标。
 * 同一处理器可供不同动画体使用，绑定和弯曲历史归各自的物理工作区所有。
 */
class IKPoseModifier @JvmOverloads constructor(
    joints: Map<String, JointDefinition> = emptyMap(),
    private val binding: Binding
) : PoseModifier {
    private val joints = joints.toMap()

    fun interface Binding {
        fun bind(rig: SkeletonInstance): Targets
    }

    fun interface Targets {
        /** 本步标量和基础姿态（含 FK）只读。在这里查询原动画挂点并提交目标。 */
        fun submit(frame: PoseFrame)

        /** 已完成求解，写回模型之前只读观察 rig.pose 和 rig.result。禁止递归求解。 */
        fun afterSolve(frame: PoseFrame) {}
    }

    internal class Session(
        val adapter: ModelSkeletonBinding,
        val rig: SkeletonInstance,
        val targets: Targets
    )

    private fun bind(model: ModelInstance): Session {
        val adapter = if (joints.isEmpty()) model.skeletonBinding
            else ModelSkeletonBinding(model.pose.sourceOrigin, joints)
        val rig = if (joints.isEmpty()) model.skeleton else SkeletonInstance(adapter.skeleton)
        return Session(adapter, rig, binding.bind(rig))
    }

    override fun modify(frame: PoseFrame) {
        val session = frame.ik ?: bind(frame.model).also { frame.ik = it }
        val rig = session.rig
        rig.beginOverwrite()
        session.adapter.readBasePose(rig.basePose, frame::get)
        rig.basePose.fk()
        for (i in rig.ikWeights.indices) {
            val node = rig.skeleton.nodes[i]
            rig.ikWeights[i] = frame.scalars.ikWeight(node.name, node.ikWeight)
        }
        session.targets.submit(frame)
        rig.solvePrepared()
        session.targets.afterSolve(frame)
        session.adapter.writeChanges(rig.basePose, rig.pose, frame::get, frame::set)
    }
}
