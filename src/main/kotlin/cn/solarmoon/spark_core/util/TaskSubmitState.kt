package cn.solarmoon.spark_core.util

import org.slf4j.LoggerFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TaskSubmitOffice] 的队列与生命周期状态。
 *
 * <p>由 `PhysicsLevel` / `LevelMixin` 各自持有一个实例；普通调用方请使用
 * [TaskSubmitOffice] 的 submit / processTasks / closeTaskOffice 方法。</p>
 *
 * <p>提交与任务认领只在短临界区内进行，任务本体和 future 回调都在锁外执行，
 * 因此任务回调里可以安全地再次提交任务或调用 [close]。</p>
 */
class TaskSubmitState {

    private val lock = Any()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var closeReason: String? = null

    private val taskMap =
        ConcurrentHashMap<PPhase, ConcurrentHashMap<String, SubmittedTask>>()
    private val immediateQueue =
        ConcurrentHashMap<PPhase, ConcurrentLinkedDeque<SubmittedTask>>()
    private val delayedTaskMap =
        ConcurrentHashMap<PPhase, ConcurrentHashMap<String, SubmittedTask>>()
    private val delayedTaskQueue =
        ConcurrentHashMap<PPhase, ConcurrentLinkedDeque<SubmittedTask>>()
    /** 已从队列认领、但尚未开始执行的任务；受 [lock] 保护，[close] 也必须取消它们。 */
    private val inFlight = HashSet<SubmittedTask>()

    val isClosed: Boolean
        get() = closed.get()

    fun submitDeduplicatedTask(
        key: String,
        phase: PPhase,
        task: () -> Unit
    ): CompletableFuture<Unit> {
        val submitted = SubmittedTask(phase, key, executeAtTick = 0, task = task)
        val previous = synchronized(lock) {
            if (closed.get()) return closedFuture(phase, key)
            taskMap.getOrPut(phase) { ConcurrentHashMap() }.put(key, submitted)
        }
        if (previous != null) {
            previous.cancel("Task replaced before execution: phase=$phase, key=$key")
        }
        return submitted.future
    }

    fun submitImmediateTask(
        phase: PPhase,
        task: () -> Unit
    ): CompletableFuture<Unit> {
        val submitted = SubmittedTask(phase, key = null, executeAtTick = 0, task = task)
        synchronized(lock) {
            if (closed.get()) return closedFuture(phase, key = null)
            immediateQueue.getOrPut(phase) { ConcurrentLinkedDeque() }.addLast(submitted)
        }
        return submitted.future
    }

    fun submitDelayedTask(
        now: Int,
        key: String,
        phase: PPhase,
        delayTicks: Int,
        task: () -> Unit
    ): CompletableFuture<Unit> {
        val submitted = SubmittedTask(phase, key, executeAtTick = now + delayTicks, task = task)
        val previous = synchronized(lock) {
            if (closed.get()) return closedFuture(phase, key)
            delayedTaskMap.getOrPut(phase) { ConcurrentHashMap() }.put(key, submitted)
        }
        if (previous != null) {
            previous.cancel("Delayed task replaced before execution: phase=$phase, key=$key")
        }
        return submitted.future
    }

    fun submitDelayedTask(
        now: Int,
        phase: PPhase,
        delayTicks: Int,
        task: () -> Unit
    ): CompletableFuture<Unit> {
        val submitted = SubmittedTask(phase, key = null, executeAtTick = now + delayTicks, task = task)
        synchronized(lock) {
            if (closed.get()) return closedFuture(phase, key = null)
            delayedTaskQueue.getOrPut(phase) { ConcurrentLinkedDeque() }.addLast(submitted)
        }
        return submitted.future
    }

    fun processTasks(phase: PPhase, tickCount: Int) {
        // 去重即时任务：与旧实现一致，本次调用只认领进入方法时已存在的整张 phase 表。
        val deduplicated = synchronized(lock) {
            if (closed.get()) emptyList() else {
                taskMap.remove(phase)?.values?.toList().orEmpty().also { inFlight.addAll(it) }
            }
        }
        runClaimedBatch(deduplicated)

        // 即时任务：执行过程中由回调重新提交到同一 phase 的任务也会在本轮被处理。
        while (true) {
            val next = synchronized(lock) {
                if (closed.get()) null else immediateQueue[phase]?.pollFirst()?.also { inFlight.add(it) }
            } ?: break
            runClaimed(next)
        }

        // 先认领所有已到期的延迟任务，再在锁外执行。
        val due = synchronized(lock) {
            if (closed.get()) emptyList() else {
                val ready = mutableListOf<SubmittedTask>()

                val delayedMap = delayedTaskMap[phase]
                if (delayedMap != null) {
                    for (key in delayedMap.keys.toList()) {
                        val submitted = delayedMap[key] ?: continue
                        if (tickCount >= submitted.executeAtTick) {
                            delayedMap.remove(key, submitted)
                            ready.add(submitted)
                        }
                    }
                }

                val delayedQueue = delayedTaskQueue[phase]
                if (delayedQueue != null) {
                    for (submitted in delayedQueue.toList()) {
                        if (tickCount >= submitted.executeAtTick && delayedQueue.remove(submitted)) {
                            ready.add(submitted)
                        }
                    }
                }
                inFlight.addAll(ready)
                ready
            }
        }
        runClaimedBatch(due)
    }

    /**
     * 在锁内确认办公室仍开启并把任务推进到运行态，任务本体与 future 回调都在锁外执行。
     *
     * [close] 在同一把锁下置关闭标志，因此 close 返回后不会再有已认领的任务开始执行。
     */
    private fun runClaimed(submitted: SubmittedTask) {
        val started = synchronized(lock) {
            if (closed.get()) false else submitted.markRunning()
        }
        try {
            if (started) submitted.execute()
        } finally {
            synchronized(lock) { inFlight.remove(submitted) }
        }
    }

    /**
     * 依次执行一批已认领任务。若某个任务抛出 [Error]，取消批次里剩余尚未开始的任务，
     * 避免它们既不在队列中、future 又永远不完成。
     */
    private fun runClaimedBatch(tasks: List<SubmittedTask>) {
        var next = 0
        try {
            while (next < tasks.size) {
                runClaimed(tasks[next])
                next++
            }
        } catch (fatal: Error) {
            for (index in next + 1 until tasks.size) {
                val skipped = tasks[index]
                skipped.cancel("Task execution aborted after fatal error: ${fatal.javaClass.name}")
                synchronized(lock) { inFlight.remove(skipped) }
            }
            throw fatal
        }
    }

    /**
     * 永久关闭此任务办公室：清空所有待执行任务并以 [CancellationException] 完成它们的 future。
     * 关闭后再次提交会立即得到失败的 future，重复关闭无效果。
     */
    fun close(reason: String = "TaskSubmitOffice closed") {
        val pending = mutableListOf<SubmittedTask>()
        synchronized(lock) {
            if (!closed.compareAndSet(false, true)) return
            closeReason = reason

            taskMap.values.forEach { pending.addAll(it.values); it.clear() }
            taskMap.clear()
            immediateQueue.values.forEach { pending.addAll(it); it.clear() }
            immediateQueue.clear()
            delayedTaskMap.values.forEach { pending.addAll(it.values); it.clear() }
            delayedTaskMap.clear()
            delayedTaskQueue.values.forEach { pending.addAll(it); it.clear() }
            delayedTaskQueue.clear()
            // 已认领但尚未开始的任务同样属于“尚未开始”，必须随 close 一起取消。
            pending.addAll(inFlight)
            inFlight.clear()
        }
        pending.forEach { submitted ->
            val keyPart = submitted.key?.let { ", key=$it" }.orEmpty()
            submitted.cancel("$reason (phase=${submitted.phase}$keyPart)")
        }
    }

    private fun closedFuture(phase: PPhase, key: String?): CompletableFuture<Unit> {
        val keyPart = key?.let { ", key=$it" }.orEmpty()
        return cancelledFuture(
            "TaskSubmitOffice is closed (${closeReason ?: "closed"}): phase=$phase$keyPart"
        )
    }

    private fun cancelledFuture(message: String): CompletableFuture<Unit> =
        CompletableFuture<Unit>().also { it.completeExceptionally(CancellationException(message)) }
}

/**
 * 一条已提交任务及其 future。
 *
 * 状态机确保同一任务最多执行一次：`NEW -> RUNNING -> FINISHED`，或从 `NEW` 直接取消。
 * `future.cancel(...)` 在任务尚未开始时同时取消任务；任务开始后取消失败。
 */
internal class SubmittedTask(
    val phase: PPhase,
    val key: String?,
    val executeAtTick: Int,
    private val task: () -> Unit
) {
    private val state = AtomicInteger(STATE_NEW)

    val future: CompletableFuture<Unit> = object : CompletableFuture<Unit>() {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            if (!state.compareAndSet(STATE_NEW, STATE_CANCELLED)) return false
            return super.cancel(mayInterruptIfRunning)
        }
    }

    fun cancel(reason: String): Boolean {
        if (!state.compareAndSet(STATE_NEW, STATE_CANCELLED)) return false
        future.completeExceptionally(CancellationException(reason))
        return true
    }

    /** 仅把状态从 NEW 推进到 RUNNING；调用方负责保证任务已从队列认领。 */
    fun markRunning(): Boolean = state.compareAndSet(STATE_NEW, STATE_RUNNING)

    /**
     * 执行已经 [markRunning] 成功的任务并完成 future。
     *
     * 普通异常转为 future 的异常完成原因并记录日志；[Error] 在完成 future 后继续抛出，
     * 不吞掉致命错误。
     */
    fun execute() {
        try {
            task()
        } catch (error: Throwable) {
            state.set(STATE_FINISHED)
            future.completeExceptionally(error)
            LOGGER.error("任务执行失败：phase={}, key={}", phase, key ?: "-", error)
            if (error is Error) throw error
            return
        }
        state.set(STATE_FINISHED)
        future.complete(Unit)
    }

    private companion object {
        private const val STATE_NEW = 0
        private const val STATE_RUNNING = 1
        private const val STATE_FINISHED = 2
        private const val STATE_CANCELLED = 3

        private val LOGGER = LoggerFactory.getLogger("星火核心/TaskSubmitOffice")
    }
}
