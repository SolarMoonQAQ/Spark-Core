package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.AnimResourceKey
import cn.solarmoon.spark_core.animation.CameraHelper
import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.anim.origin.OAnimationSet
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.state.AnimStateMachine
import cn.solarmoon.spark_core.animation.state.origin.OAnimStateMachineSet
import cn.solarmoon.spark_core.state_machine.graph.StateGraphController
import cn.solarmoon.spark_core.util.toVec3
import net.minecraft.resources.ResourceLocation
import org.joml.Quaterniond
import org.joml.Vector3f
import java.util.SortedMap
import java.util.concurrent.ConcurrentSkipListMap

class AnimController(
    val animatable: IAnimatable<*>
) {
    /**
     * 当前 LOD 等级（0-3），由 [physTick] 每 tick 计算更新。
     * Molang 查询 `query.lod` 通过此字段获取。
     */
    var lodLevel: Int = 0
        internal set

    /**
     * LOD 降频跳帧计数器，在 [physTick] 中递增使用。
     */
    var skipCounter: Int = 0
        internal set

    /**
     * 一次资源绑定：解析出的动画集、控制器集及其根状态机。
     *
     * @property modelType 绑定时模型索引的类型
     * @property modelLocation 绑定时模型索引的位置
     * @property animationKey 绑定时使用的动画集键
     * @property controllerKey 绑定时使用的控制器集键
     * @property animations 动画集解析结果；没有绑定时为 {@code null}
     * @property controllers 控制器集解析结果；没有绑定时为 {@code null}
     * @property controllerAnimations 控制器集引用的片段名；没有控制器集时为空
     * @property rootStateMachines 由控制器集构建的根状态机；没有控制器集时为空
     */
    private class Binding(
        val modelType: String?,
        val modelLocation: ResourceLocation?,
        val animationKey: AnimResourceKey?,
        val controllerKey: AnimResourceKey?,
        val animations: OAnimationSet?,
        val controllers: OAnimStateMachineSet?,
        val controllerAnimations: Set<String>,
        val rootStateMachines: Map<String, AnimStateMachine>,
    )

    /** 当前绑定；首次访问前为 null。游戏线程独占读写。 */
    private var binding: Binding? = null

    /**
     * 当前绑定选定的动画集。未绑定时返回共享空集。
     *
     * 查找按动画体的 [IAnimatable.animationSetKey] 进行：默认键由当前模型索引派生，
     * 覆写该键的动画体可以指向与模型不同名的集合。
     */
    val originAnimations: OAnimationSet
        get() = ensureBinding().animations ?: OAnimationSet.EMPTY

    /**
     * 当前绑定选定的控制器集。未绑定时返回共享空集。
     */
    val originStateMachines: OAnimStateMachineSet
        get() = ensureBinding().controllers ?: OAnimStateMachineSet.EMPTY

    /** 根状态机表；绑定变化时整表替换。 */
    val stateMachines: Map<String, AnimStateMachine>
        get() = ensureBinding().rootStateMachines

    /**
     * 当前绑定的控制器集所拥有的动画片段名（绑定变化时随表重算）。
     *
     * <p>判据与状态机构建同源，见 [OAnimStateMachineSet.referencedAnimationNames]：这些片段由控制器状态
     * 启动与结束，动画体不应对它们做自动播放；其余 `loop:true` 片段归动画体自己播放。
     * 归属只看名字，不看当前有没有控制器在播它——空闲态里没播的片段同一 tick 也可能被状态启动。
     */
    val controllerAnimations: Set<String>
        get() = ensureBinding().controllerAnimations

    // 物理线程可在主线程 tick 遍历时创建层，保留组号顺序并允许并发迭代。
    val layers: SortedMap<Int, AnimLayer> = ConcurrentSkipListMap()

    /** 按请求发布倍率和时长。物理线程只扣除本步开始时选中的请求，回调提交的请求从下一步开始。 */
    private class SpeedChange(steps: Int, private val speed: Float) {
        @Volatile var remaining = steps
            private set
        val multiplier get() = if (remaining > 0) speed else 1f

        fun finishStep() {
            if (remaining > 0) remaining--
        }
    }

    @Volatile private var speedChange = SpeedChange(0, 1f)
    val speedChangeTime get() = speedChange.remaining
    val overallSpeed get() = speedChange.multiplier

    val isPlayingAnim get() = layers.values.any { it.isPlaying }

    /** 整体播放倍率恰好作用于接下来的 [time] 个物理步。非正时长或非有限倍率恢复正常播放。 */
    fun changeSpeed(time: Int, speed: Float) {
        speedChange = SpeedChange(if (speed.isFinite()) time.coerceAtLeast(0) else 0, speed)
    }

    fun playAnimation(anim: AnimInstance) {
        layers.computeIfAbsent(anim.group) { AnimLayer() }.addAnimation(anim)
    }

    fun stopAnimation(group: Int) {
        layers[group]?.snapshotAnimations()?.forEach { it.exit() }
    }

    fun stopAllAnimation() {
        layers.values.forEach {
            it.snapshotAnimations().forEach { it.exit() }
        }
    }

    /**
     * 将一次性事件广播给当前绑定的全部根控制器及其激活子控制器。
     *
     * 投递前先做一次绑定检查，因此资源已发布时第一次点击即可被接住，不必先等一个 tick。
     *
     * @param type 事件名
     */
    fun triggerEvent(type: String) {
        ensureBinding().rootStateMachines.values.forEach { it.broadcastEvent(type) }
    }

    /**
     * 游戏线程：确保 [binding] 与模型、两个资源键及其解析结果一致，必要时重建根状态机。
     *
     * 判据是三组值：模型索引的类型与位置、两个资源键、两个已解析定义的对象引用。
     * 只换贴图或 LOD 距离不会重建；加载器整表发布后同一键的新对象会触发重建。
     */
    private fun ensureBinding(): Binding {
        val previous = binding
        if (previous != null && isCurrent(previous)) return previous
        return rebind(previous)
    }

    /**
     * 判断绑定是否对应当前模型与已发布资源。
     */
    private fun isCurrent(previous: Binding): Boolean {
        val index = animatable.modelController.model?.index
        if (previous.modelType != index?.type || previous.modelLocation != index?.location) return false
        val animationKey = animatable.animationSetKey
        val controllerKey = animatable.controllerSetKey
        if (previous.animationKey != animationKey || previous.controllerKey != controllerKey) return false
        return OAnimationSet.getOrNull(animationKey) === previous.animations &&
            OAnimStateMachineSet.getOrNull(controllerKey) === previous.controllers
    }

    /**
     * 按当前模型与资源键重新绑定，并从控制器集初态重建根状态机。
     *
     * 先停旧根状态机，让它按正常的退出路径回收自己播放的动画；手动动作和外部控制的层不受影响。
     * 控制器集不可用时不启动任何根状态机。
     *
     * 新绑定先以空状态机表发布，构建完成后再补上状态机表。原因：构建根状态机会同步启动它，
     * `start()` 立即进入初态并执行入口动作，入口动作播放动画时会回头读本控制器的 [originAnimations]。
     * 若此时 [binding] 未发布，那次读取会判定为「需要重绑」并再次构建，
     * 形成无限递归（栈溢出）。以空表先行发布后，嵌套读取看到的就是本次绑定，直接返回。
     */
    private fun rebind(previous: Binding?): Binding {
        val index = animatable.modelController.model?.index
        val animationKey = animatable.animationSetKey
        val controllerKey = animatable.controllerSetKey
        val animations = OAnimationSet.getOrNull(animationKey)
        val controllers = OAnimStateMachineSet.getOrNull(controllerKey)
        val controllerAnimations = controllers?.referencedAnimationNames() ?: emptySet()

        val pending = Binding(
            index?.type, index?.location,
            animationKey, controllerKey,
            animations, controllers, controllerAnimations, emptyMap(),
        )
        binding = pending

        previous?.rootStateMachines?.values?.forEach { it.stop() }
        val rootStateMachines = controllers?.buildRootMachines(animatable) ?: emptyMap()
        val next = Binding(
            index?.type, index?.location,
            animationKey, controllerKey,
            animations, controllers, controllerAnimations, rootStateMachines,
        )
        binding = next
        return next
    }

    // ==== blendBone 热路径临时对象复用（仅在 physTick 中调用，物理线程串行安全） ====

    /** 骨骼混合累积位移（每帧复用，避免每骨骼分配 Vector3f） */
    private val tmpPos = Vector3f()
    /** 骨骼混合累积旋转（每帧复用） */
    private val tmpRot = Quaterniond()
    /** 骨骼混合累积缩放（每帧复用） */
    private val tmpScale = Vector3f(1f)
    /** 层内采样与层间混合共用同一组缓冲区。 */
    private val tmpLayerPos = Vector3f()
    private val tmpLayerScale = Vector3f()
    private val tmpLayerRot = Quaterniond()
    private val tmpDeltaRot = Quaterniond()
    private val tmpDeltaScale = Vector3f()

    fun blendBone(boneName: String): KeyAnimData {
        val pos = tmpPos.zero()
        val rot = tmpRot.identity()
        val scale = tmpScale.set(1f, 1f, 1f)
        var contributed = false
        layers.values.forEach { layer ->
            val weight = layer.sampleBone(boneName, tmpLayerPos, tmpLayerRot, tmpLayerScale)
            if (weight == 0f) return@forEach
            contributed = true
            when(layer.blendMode) {
                BlendMode.OVERRIDE -> {
                    pos.lerp(tmpLayerPos, weight)
                    rot.slerp(tmpLayerRot, weight.toDouble())
                    scale.lerp(tmpLayerScale, weight)
                }
                BlendMode.ADDITIVE -> {
                    // 增量从零位移、单位旋转和单位缩放插值，再合成到下层姿态。
                    pos.fma(weight, tmpLayerPos)
                    rot.mul(if (weight == 1f) tmpLayerRot else tmpDeltaRot.identity().slerp(tmpLayerRot, weight.toDouble()))
                    scale.mul(tmpDeltaScale.set(1f).lerp(tmpLayerScale, weight))
                }
            }
        }
        if (!contributed) return KeyAnimData.IDENTITY
        return KeyAnimData(pos.toVec3(), rot.toBoneAngles(), scale.toVec3())
    }

    /** 可选的整姿态处理器。物理线程在子步开始时读取，解绑会再提交一次原动画。 */
    @Volatile var poseModifier: PoseModifier? = null

    /** 物理控制器依赖本步混合姿态时开启。每步采样，视觉 LOD 保留查询能力。 */
    @Volatile var requireFullPose = false

    private var frame: PoseFrame? = null
    private var subscribed: AnimScalars? = null

    /** 首次读取即订阅标量轨道。物理线程按子步复用，同一步多次查询不会反复执行表达式。 */
    val scalars: AnimScalars
        get() = subscribed ?: (frame?.scalars ?: AnimScalars().also { it.sample(layers.values) })
            .also { subscribed = it }

    /** 装配方可按 locator 所属骨骼取本步权重，直接使用模型默认值，无需创建单件的 IK 骨架。 */
    fun ikWeight(name: String): Float {
        val bone = animatable.modelController.model?.pose?.sourceOrigin?.getBone(name)
        return scalars.ikWeight(name, bone?.ikWeight ?: 1f)
    }

    /** 查询实际的片段变换贡献，只有标量的条目不占用骨骼。 */
    fun hasTransformContribution(name: String) = layers.values.any { it.hasTransformContribution(name) }

    /** 本步模型 IK 接管的通道。位 0..2 表示 XYZ 平移，位 3..5 表示 XYZ 旋转。 */
    fun ikContribution(name: String): Int {
        val current = frame ?: return 0
        val rig = current.ik?.rig ?: return 0
        if (name !in current.model.pose.sourceOrigin.bones) return 0
        return rig.contributedAxes(rig.skeleton.index(name))
    }

    fun physTick() = advancePose(null)

    /** 同一子步只推进一次片段。无世界的宿主可传入已有的 LOD 等级。 */
    internal fun advancePose(lod: Int?) {
        val rate = speedChange
        try {
            val modifier = poseModifier
            val previous = frame
            val playing = isPlayingAnim
            if (!playing && modifier == null && previous == null) return
            if (playing) {
                val multiplier = rate.multiplier
                layers.values.forEach { it.physicsTick(multiplier) }
            }

            val model = animatable.modelController.model
            lodLevel = lod ?: animatable.animLevel?.let { level ->
                CameraHelper.getLodLevel(level, animatable.getRenderPosition(0), model?.index?.fullDetailDistance ?: 24.0)
            } ?: 0

            val animations = if (modifier != null) OAnimationSet.getOrNull(animatable.animationSetKey) else null
            val stale = modifier != null && model != null && OModel.ORIGINS[model.index] !== model.pose.sourceOrigin
            val rebind = previous?.modifier !== modifier ||
                previous != null && (previous.model !== model || previous.animations !== animations || stale)
            if (rebind) {
                previous?.release()
                frame = null
                subscribed?.clear()
            }
            val skip = lodSkipIntervals[lodLevel.coerceIn(0, 3)]
            if (skip > 0 && !requireFullPose && !rebind) {
                skipCounter = (skipCounter + 1) % (skip + 1)
                // 最后一个片段退出时立即清理上次的增量和标量，避免休眠期间残留。
                if (skipCounter != 0 && (!playing || isPlayingAnim)) return
            }

            subscribed?.sample(layers.values)
            if (model == null) return
            if (stale) {
                // 原始模型已换代，旧实例在主线程重建前也不能继续提供上一步的物理目标。
                if (previous != null && previous.model === model) {
                    previous.samples.fill(KeyAnimData.IDENTITY)
                    model.pose.commit(previous.samples)
                }
                return
            }
            val pose = model.pose
            val bones = pose.bonePoseList
            val work = if (modifier != null) {
                val current = frame ?: PoseFrame(model, subscribed ?: AnimScalars(), modifier, animations)
                    .also { frame = it }
                if (subscribed == null) current.scalars.sample(layers.values)
                current
            } else if (previous != null && previous.model === model) {
                // 解绑后即使没有片段，也要用干净的基础姿态覆盖上一份修正。
                previous
            } else {
                // 普通动画不创建骨架、工作区或标量容器。
                if (playing) for (bone in bones) bone.updateInternal(blendBone(bone.name))
                return
            }
            for (i in bones.indices) {
                work.samples[i] = if (playing) blendBone(bones[i].name) else KeyAnimData.IDENTITY
            }
            modifier?.modify(work)
            if (model === animatable.modelController.model && model.pose.sourceOrigin === OModel.ORIGINS[model.index]) {
                pose.commit(work.samples)
            }
        } finally {
            rate.finishStep()
        }
    }

    companion object {
        /**
         * LOD 降频跳帧间隔表。
         * 索引为 LOD 等级，值为跳过的 tick 数：
         * - LOD 0: 跳过 0 tick（每 tick 混合，60Hz）
         * - LOD 1: 跳过 1 tick（每 2 tick 混合，30Hz）
         * - LOD 2: 跳过 11 tick（每 12 tick 混合，5Hz）
         * - LOD 3: 跳过 29 tick（每 30 tick 混合，2Hz）
         */
        val lodSkipIntervals = intArrayOf(0, 1, 11, 29)
    }

    fun tick() {
        // 主线程先检查绑定再推进状态机，确保本步能使用已发布的资源。
        val models = animatable.modelController
        if (poseModifier != null) {
            val model = models.model
            val origin = model?.let { OModel.ORIGINS[it.index] }
            if (origin != null && model.pose.sourceOrigin !== origin) models.setModel(model.reloaded())
        }
        val current = ensureBinding()
        models.model?.pose?.let { pose ->
            pose.publish()
            for (bonePose in pose.bonePoseList) animatable.onBoneUpdate(bonePose)
        }

        layers.values.forEach { it.tick() }

        current.rootStateMachines.values.forEach { it.progress(StateGraphController.DEFAULT_DT) }
    }

}
