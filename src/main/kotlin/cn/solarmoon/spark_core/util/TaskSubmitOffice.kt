package cn.solarmoon.spark_core.util

import java.util.concurrent.CompletableFuture

interface TaskSubmitOffice {

    /** 任务队列与关闭状态；由宿主（PhysicsLevel / LevelMixin）提供实例。 */
    val taskState: TaskSubmitState

    /** 是否已通过 [closeTaskOffice] 永久关闭。 */
    val isTaskOfficeClosed: Boolean
        get() = taskState.isClosed

    /**
     * 获取当前 tick 计数（单调递增）。
     * <p>
     * 用于延迟任务调度：提交时记录 {@code getTickCount() + delayTicks}，
     * {@link #processTasks} 在 {@code getTickCount() >= executeAtTick} 时执行。
     * <p>
     * 实现者应提供与游戏逻辑 tick 相关的计数：
     * <ul>
     *   <li>{@link cn.solarmoon.spark_core.physics.level.PhysicsLevel} — 物理 tick 数</li>
     *   <li>{@code ServerLevel}（通过 {@code LevelMixin}）— {@code Level#getGameTime()}</li>
     * </ul>
     */
    val tickCount: Int

    /* ------------------------------------------------------------ */
    /* 兼容入口：只提交，不返回 future（fire-and-forget）             */
    /* ------------------------------------------------------------ */

    /**
     * 提交一个去重即时任务，不返回 future。
     *
     * 任务被覆盖、执行失败或被关闭取消时不会向调用方抛出，只记录日志；
     * 需要观察完成、取消或异常请使用 [submitDeduplicatedTaskFuture]。
     */
    fun submitDeduplicatedTask(key: String, phase: PPhase, task: () -> Unit) {
        taskState.submitDeduplicatedTask(key, phase, task)
    }

    /**
     * 提交一个即时任务，不返回 future。
     *
     * 任务执行失败或被关闭取消时不会向调用方抛出，只记录日志；
     * 需要观察完成、取消或异常请使用 [submitImmediateTaskFuture]。
     */
    fun submitImmediateTask(phase: PPhase = PPhase.ALL, task: () -> Unit) {
        taskState.submitImmediateTask(phase, task)
    }

    /**
     * 提交一个去重延迟任务，不返回 future。
     *
     * 同一 phase + key 会覆盖旧的延迟任务（去重）。
     * 需要观察完成、取消或异常请使用 [submitDelayedTaskFuture]。
     */
    fun submitDelayedTask(key: String, phase: PPhase, delayTicks: Int, task: () -> Unit) {
        taskState.submitDelayedTask(tickCount, key, phase, delayTicks, task)
    }

    /**
     * 提交一个非去重延迟任务，不返回 future；每次调用均会新增一个独立任务。
     *
     * 需要观察完成、取消或异常请使用 [submitDelayedTaskFuture]。
     */
    fun submitDelayedTask(phase: PPhase, delayTicks: Int, task: () -> Unit) {
        taskState.submitDelayedTask(tickCount, phase, delayTicks, task)
    }

    /* ------------------------------------------------------------ */
    /* Future 入口：可观察完成、取消与异常                            */
    /* ------------------------------------------------------------ */

    /**
     * 提交一个去重即时任务，返回在任务执行完成时完成的 future。
     *
     * 若同一 phase + key 的旧任务尚未开始，它会被取消：旧 future 以
     * [java.util.concurrent.CancellationException] 异常完成，任务本体不会执行。
     * 旧任务一旦已开始执行则不会被中断，其 future 正常反映执行结果。
     */
    fun submitDeduplicatedTaskFuture(
        key: String,
        phase: PPhase,
        task: () -> Unit
    ): CompletableFuture<Unit> = taskState.submitDeduplicatedTask(key, phase, task)

    /**
     * 提交一个即时任务，返回在任务执行完成时完成的 future。
     *
     * 取消尚未开始的 future 会跳过任务；任务开始后 `cancel` 返回 false。
     * 任务抛出的普通异常会原样作为 future 的异常完成原因，并记录日志，不会中断本轮其它任务；
     * [Error] 在完成 future 后继续向调用方抛出。
     */
    fun submitImmediateTaskFuture(
        phase: PPhase = PPhase.ALL,
        task: () -> Unit
    ): CompletableFuture<Unit> = taskState.submitImmediateTask(phase, task)

    /**
     * 提交一个去重延迟任务，将在 [delayTicks] tick 后执行，返回任务完成时完成的 future。
     * 同一 phase + key 会覆盖旧的延迟任务（去重，类似 [submitDeduplicatedTaskFuture]）。
     * <p>
     * 使用绝对 tick 计数（[tickCount] + delayTicks），
     * 不依赖 PPhase 语义——无论使用 ALL / PRE / POST 均一致。
     *
     * @param key 任务唯一标识，用于去重
     * @param phase 任务执行阶段
     * @param delayTicks 延迟 tick 数（0 = 立即，1 = 至少一次 processTasks 后）
     * @param task 要执行的任务
     * @return 在任务执行完成时完成的 future；被覆盖的旧任务若尚未开始，其 future
     * 以 [java.util.concurrent.CancellationException] 异常完成
     */
    fun submitDelayedTaskFuture(
        key: String,
        phase: PPhase,
        delayTicks: Int,
        task: () -> Unit
    ): CompletableFuture<Unit> = taskState.submitDelayedTask(tickCount, key, phase, delayTicks, task)

    /**
     * 提交一个非去重延迟任务，每次调用均会新增一个独立延迟任务，互不覆盖。
     *
     * @param phase 任务执行阶段
     * @param delayTicks 延迟 tick 数（0 = 立即，1 = 至少一次 processTasks 后）
     * @param task 要执行的任务
     * @return 在任务执行完成时完成的 future
     */
    fun submitDelayedTaskFuture(
        phase: PPhase,
        delayTicks: Int,
        task: () -> Unit
    ): CompletableFuture<Unit> = taskState.submitDelayedTask(tickCount, phase, delayTicks, task)

    /**
     * 处理指定阶段当前所有可执行任务。
     *
     * 任务体和 future 的同步回调都在调用此方法的线程上内联执行；单个任务抛出普通异常时
     * 该任务的 future 异常完成并记录日志，随后继续处理其余任务。
     */
    fun processTasks(phase: PPhase) {
        taskState.processTasks(phase, tickCount)
    }

    /**
     * 永久关闭任务办公室并取消所有尚未开始的任务，包括已被 [processTasks] 认领但还没开始执行的。
     *
     * 待执行任务的 future 以 [java.util.concurrent.CancellationException] 异常完成；
     * 关闭后再次提交任务会立即返回已异常完成的 future。重复调用无效果。
     */
    fun closeTaskOffice(reason: String = "TaskSubmitOffice closed") {
        taskState.close(reason)
    }

}
