package cn.solarmoon.spark_core.animation.skeleton

import cn.solarmoon.spark_core.animation.skeleton.ik.IKChain
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSettings
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSolveContext
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSolveResult
import cn.solarmoon.spark_core.animation.skeleton.ik.IKStrategy
import cn.solarmoon.spark_core.animation.skeleton.ik.IKTarget

/** 单线程使用的运行时。绑定长期复用，目标在每个子步重新提交。 */
class SkeletonInstance @JvmOverloads constructor(
    val skeleton: Skeleton,
    val settings: IKSettings = IKSettings()
) {
    val basePose = SkeletonPose(skeleton)
    val pose = SkeletonPose(skeleton)
    val ikWeights = FloatArray(skeleton.size) { skeleton.nodes[it].ikWeight }
    private val bindings = LinkedHashSet<IKChain>()
    private val queue = ArrayList<IKChain>()
    private val step = IKSolveContext(basePose, pose, ikWeights, settings)

    /** root 为最高参与节点，含其入关节。省略时一直追溯到当前树根。 */
    @JvmOverloads
    fun bind(
        effector: SkeletonAnchor,
        root: Int = -1,
        positionOnly: Boolean = false,
        strategy: IKStrategy? = null
    ): IKChain = IKChain(skeleton, effector, root, positionOnly, strategy).also { bindings.add(it) }

    fun unbind(chain: IKChain): Boolean {
        if (!bindings.remove(chain)) return false
        queue.remove(chain)
        chain.result.reset()
        return true
    }

    fun clearBindings() {
        beginStep()
        bindings.clear()
        pose.copyFrom(basePose)
    }

    fun beginStep() {
        beginOverwrite()
        basePose.reset()
        for (i in ikWeights.indices) ikWeights[i] = skeleton.nodes[i].ikWeight
    }

    /** 模型适配层会完整覆盖局部 TRS、轴坐标和权重，省略一次参考姿态 FK。 */
    internal fun beginOverwrite() {
        for (i in queue.indices) {
            val chain = queue[i]
            chain.submitted = false
            chain.result.reset()
        }
        queue.clear()
        basePose.root.identity()
        step.nextStep()
    }

    /** 同一任务重复提交时更新参数，保留第一次提交的先后次序。 */
    fun submit(chain: IKChain, target: IKTarget) {
        require(chain in bindings) { "IK binding is stale or belongs to another instance" }
        if (!chain.submitted) queue.add(chain)
        chain.submit(target)
    }

    /** 每次从本步动画输入出发，按显式提交顺序解决互不影响的任务。 */
    fun solve() {
        basePose.fk()
        solvePrepared()
    }

    /** 基础姿态已执行 FK，之后仅提交了目标。 */
    internal fun solvePrepared() {
        step.reset()
        pose.copyFrom(basePose)
        for (i in queue.indices) step.solve(queue[i])
        // 还要更新路径外跟随运动的分支。
        if (queue.isNotEmpty()) pose.fk()
    }

    fun result(chain: IKChain): IKSolveResult {
        require(chain in bindings) { "IK binding is stale or belongs to another instance" }
        return chain.result
    }

    /** 本步 IK 接管的局部通道。位 0..2 为 XYZ 平移，位 3..5 为 XYZ 旋转。 */
    fun contributedAxes(node: Int): Int = step.contributions[node]
    fun hasContribution(node: Int) = contributedAxes(node) != 0

    /** 目标有效时也可能已在目标上，此时有贡献但无需重新编码动画。 */
    fun isChanged(node: Int) = hasContribution(node) &&
        (pose.position(node) != basePose.position(node) || pose.rotation(node) != basePose.rotation(node))
}
