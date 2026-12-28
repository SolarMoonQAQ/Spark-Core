package cn.solarmoon.spark_core.animation.skeleton

import cn.solarmoon.spark_core.animation.skeleton.ik.IKChain
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSettings
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSolveContext
import cn.solarmoon.spark_core.animation.skeleton.ik.IKSolveResult
import cn.solarmoon.spark_core.animation.skeleton.ik.IKStrategy
import cn.solarmoon.spark_core.animation.skeleton.ik.IKTarget

/**
 * 单线程使用的骨架运行时。用 [bind] 创建可复用的任务，每个采样步依次调用
 * [beginStep]、填写 [basePose] 及可选的 [ikWeights]、[submit]、[solve]，再读 [pose] 和 [result]。
 *
 * [basePose] 应来自本步动画或宿主给出的参考姿态。将上次 [pose] 复制回来会改变本步的优化目标。
 * 热启动由 [IKChain.warmStart] 管理，宿主无需保存关节修正。
 */
class SkeletonInstance @JvmOverloads constructor(
    val skeleton: Skeleton,
    val settings: IKSettings = IKSettings()
) {
    /** 求解输入。填写显式关节的 [SkeletonPose.coordinates] 后，对该节点调用 [SkeletonPose.compose]。 */
    val basePose = SkeletonPose(skeleton)
    /** 最近一次 [solve] 的输出。待下一步仍需使用时，先用 [SkeletonPose.copyFrom] 留存。 */
    val pose = SkeletonPose(skeleton)
    /**
     * 按骨架节点索引设置的本步参与权重。零保持动画局部姿态，中间值惩罚偏离，1 允许充分参与。
     * 满权重的冗余旋转链使用 DLS 时，在末端容差内优先减少相对 [basePose] 的关节修正。
     * 末端任务的淡入淡出使用 [IKTarget.positionWeight] 和 [IKTarget.rotationWeight]。
     */
    val ikWeights = FloatArray(skeleton.size) { skeleton.nodes[it].ikWeight }
    private val bindings = LinkedHashSet<IKChain>()
    private val queue = ArrayList<IKChain>()
    private val step = IKSolveContext(basePose, pose, ikWeights, settings)

    /**
     * 绑定从 [root] 到 [effector] 的路径，包含根的入关节。根索引 -1 表示追溯到所属树根。
     * [positionOnly] 为 true 时仅接受位置任务。[strategy] 留空按骨架自动选择，见 [IKStrategy]。
     * 返回的任务只能在本实例使用，直至 [unbind] 或 [clearBindings]。
     */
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

    /** 清空本步提交和结果，将 [basePose] 与 [ikWeights] 恢复到骨架定义的初值。保留绑定。 */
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

    /** 提交时复制目标数值，可复用目标和向量。同一任务重复提交时更新参数，保留第一次提交的先后次序。 */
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
