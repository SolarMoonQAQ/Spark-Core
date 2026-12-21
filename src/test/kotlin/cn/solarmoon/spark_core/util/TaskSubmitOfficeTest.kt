package cn.solarmoon.spark_core.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TaskSubmitOfficeTest {

    private class TestOffice(initialTick: Int = 0) : TaskSubmitOffice {
        override val taskState = TaskSubmitState()
        override var tickCount: Int = initialTick
    }

    private class FatalTaskError(message: String) : Error(message)

    @Test
    fun `immediate task completes future on processing thread`() {
        val office = TestOffice()
        val callerThread = Thread.currentThread()
        var runs = 0
        var callbackResult: Unit? = null
        var callbackError: Throwable? = null
        var callbackThread: Thread? = null

        val future = office.submitImmediateTaskFuture {
            runs++
            assertSame(callerThread, Thread.currentThread())
        }
        future.whenComplete { result, error ->
            callbackResult = result
            callbackError = error
            callbackThread = Thread.currentThread()
        }

        assertFalse(future.isDone)
        assertEquals(0, runs)

        office.processTasks(PPhase.ALL)

        assertEquals(1, runs)
        assertTrue(future.isDone)
        assertFalse(future.isCompletedExceptionally)
        assertNull(callbackError)
        assertSame(Unit, callbackResult)
        assertSame(callerThread, callbackThread)
        assertSame(Unit, future.get(0, TimeUnit.MILLISECONDS))
        assertEquals(1, runs)
    }

    @Test
    fun `phase is respected and immediate tasks run in fifo order`() {
        val office = TestOffice()
        val order = mutableListOf<String>()
        val all = office.submitImmediateTaskFuture(PPhase.ALL) { order += "all" }
        val pre = office.submitImmediateTaskFuture(PPhase.PRE) { order += "pre" }
        val post = office.submitImmediateTaskFuture(PPhase.POST) { order += "post" }

        office.processTasks(PPhase.PRE)

        assertEquals(listOf("pre"), order)
        assertTrue(pre.isDone)
        assertFalse(all.isDone)
        assertFalse(post.isDone)

        office.processTasks(PPhase.ALL)
        office.processTasks(PPhase.POST)

        assertEquals(listOf("pre", "all", "post"), order)
        assertSame(Unit, all.join())
        assertSame(Unit, post.join())
    }

    @Test
    fun `reentrant immediate submission runs in same drain`() {
        val office = TestOffice()
        val order = mutableListOf<String>()
        val nestedFutureRef = arrayOfNulls<CompletableFuture<Unit>>(1)

        val outer = office.submitImmediateTaskFuture {
            order += "outer-start"
            val nested = office.submitImmediateTaskFuture {
                order += "nested"
            }
            nestedFutureRef[0] = nested
            nested.whenComplete { _, _ -> order += "nested-done" }
            order += "outer-end"
        }

        office.processTasks(PPhase.ALL)

        assertEquals(listOf("outer-start", "outer-end", "nested", "nested-done"), order)
        assertSame(Unit, outer.join())
        assertSame(Unit, nestedFutureRef[0]!!.join())
    }

    @Test
    fun `failing task completes exceptionally logs and continues`() {
        val office = TestOffice()
        val boom = IllegalStateException("boom")
        val order = mutableListOf<String>()
        var observedError: Throwable? = null

        val failed = office.submitImmediateTaskFuture { throw boom }
        val after = office.submitImmediateTaskFuture { order += "after" }
        failed.whenComplete { _, error -> observedError = error }

        office.processTasks(PPhase.ALL)

        assertTrue(failed.isCompletedExceptionally)
        assertSame(boom, observedError)
        val executionError = assertThrows(ExecutionException::class.java) { failed.get() }
        assertSame(boom, executionError.cause)
        assertTrue(after.isDone)
        assertFalse(after.isCompletedExceptionally)
        assertSame(Unit, after.join())
        assertEquals(listOf("after"), order)
    }

    @Test
    fun `replacing deduplicated task cancels old future and runs only replacement`() {
        val office = TestOffice()
        val order = mutableListOf<String>()

        val old = office.submitDeduplicatedTaskFuture("same-key", PPhase.ALL) { order += "old" }
        val replacement = office.submitDeduplicatedTaskFuture("same-key", PPhase.ALL) { order += "new" }

        assertTrue(old.isDone)
        assertTrue(old.isCompletedExceptionally)
        val cancellation = assertThrows(CancellationException::class.java) { old.join() }
        assertTrue(cancellation.message!!.contains("replaced"))

        office.processTasks(PPhase.ALL)

        assertEquals(listOf("new"), order)
        assertSame(Unit, replacement.join())
    }

    @Test
    fun `deduplicated and non deduplicated delayed tasks follow tick deadlines`() {
        val office = TestOffice(initialTick = 5)
        val order = mutableListOf<String>()

        val replaced = office.submitDelayedTaskFuture("terrain", PPhase.ALL, delayTicks = 3) {
            order += "replaced"
        }
        val dedupBeforeDue = office.submitDelayedTaskFuture("terrain", PPhase.ALL, delayTicks = 3) {
            order += "dedup-at-8"
        }
        assertTrue(replaced.isCompletedExceptionally)
        val dedupReplaced = office.submitDelayedTaskFuture("terrain", PPhase.ALL, delayTicks = 5) {
            order += "dedup-at-10"
        }
        assertTrue(dedupBeforeDue.isCompletedExceptionally)

        val zero = office.submitDelayedTaskFuture(PPhase.ALL, delayTicks = 0) { order += "zero-at-5" }
        val one = office.submitDelayedTaskFuture(PPhase.ALL, delayTicks = 2) { order += "one-at-7" }
        val two = office.submitDelayedTaskFuture(PPhase.ALL, delayTicks = 2) { order += "two-at-7" }

        office.tickCount = 5
        office.processTasks(PPhase.ALL)
        assertEquals(listOf("zero-at-5"), order)
        assertSame(Unit, zero.join())
        assertFalse(one.isDone)
        assertFalse(two.isDone)
        assertFalse(dedupReplaced.isDone)

        office.tickCount = 7
        office.processTasks(PPhase.ALL)
        assertEquals(listOf("zero-at-5", "one-at-7", "two-at-7"), order)
        assertSame(Unit, one.join())
        assertSame(Unit, two.join())
        assertFalse(dedupReplaced.isDone)

        office.tickCount = 9
        office.processTasks(PPhase.ALL)
        assertFalse(dedupReplaced.isDone)

        office.tickCount = 10
        office.processTasks(PPhase.ALL)
        assertEquals(listOf("zero-at-5", "one-at-7", "two-at-7", "dedup-at-10"), order)
        assertSame(Unit, dedupReplaced.join())
    }

    @Test
    fun `cancelling pending future skips task and cancelling running task fails`() {
        val office = TestOffice()
        var runs = 0

        val skipped = office.submitImmediateTaskFuture { runs++ }
        assertTrue(skipped.cancel(false))
        assertTrue(skipped.isCancelled)

        var runningFuture: CompletableFuture<Unit>? = null
        val running = office.submitImmediateTaskFuture {
            runs++
            assertFalse(runningFuture!!.cancel(false))
        }
        runningFuture = running

        office.processTasks(PPhase.ALL)

        assertEquals(1, runs)
        assertSame(Unit, running.join())
        assertFalse(running.isCancelled)
    }

    @Test
    fun `close cancels pending tasks and rejects later submissions`() {
        val office = TestOffice(initialTick = 20)
        val order = mutableListOf<String>()

        val completed = office.submitImmediateTaskFuture(PPhase.PRE) { order += "completed" }
        office.processTasks(PPhase.PRE)
        assertSame(Unit, completed.join())

        val pending = listOf(
            office.submitImmediateTaskFuture(PPhase.ALL) { order += "immediate" },
            office.submitDeduplicatedTaskFuture("k", PPhase.ALL) { order += "dedup" },
            office.submitDelayedTaskFuture("dk", PPhase.ALL, 0) { order += "dedup-delayed" },
            office.submitDelayedTaskFuture(PPhase.POST, 0) { order += "delayed" }
        )
        val noCallback = pending[0].exceptionally { error ->
            order += error.javaClass.simpleName
            null
        }

        office.closeTaskOffice("unit-test shutdown")

        assertTrue(office.isTaskOfficeClosed)
        assertSame(Unit, completed.join())
        pending.forEach { future ->
            assertTrue(future.isDone)
            assertTrue(future.isCompletedExceptionally)
            val cancellation = assertThrows(CancellationException::class.java) { future.join() }
            assertTrue(cancellation.message!!.contains("unit-test shutdown"))
        }
        noCallback.join()

        office.processTasks(PPhase.ALL)
        office.processTasks(PPhase.POST)
        assertEquals(listOf("completed", "CancellationException"), order)

        val rejected = office.submitImmediateTaskFuture(PPhase.ALL) { order += "rejected" }
        assertTrue(rejected.isDone)
        assertTrue(rejected.isCompletedExceptionally)
        val rejection = assertThrows(CancellationException::class.java) { rejected.join() }
        assertTrue(rejection.message!!.contains("closed"))

        office.closeTaskOffice("second close")
        office.processTasks(PPhase.ALL)
        assertEquals(listOf("completed", "CancellationException"), order)
    }

    @Test
    fun `close from running deduplicated task cancels the other claimed task`() {
        val office = TestOffice()
        val order = mutableListOf<String>()

        val first = office.submitDeduplicatedTaskFuture("first", PPhase.ALL) {
            order += "first"
            office.closeTaskOffice("closed during dedup batch")
        }
        val second = office.submitDeduplicatedTaskFuture("second", PPhase.ALL) {
            order += "second"
            office.closeTaskOffice("closed during dedup batch")
        }

        office.processTasks(PPhase.ALL)

        assertEquals(1, order.size)
        val ran = if (order.single() == "first") first else second
        val skipped = if (ran === first) second else first
        assertSame(Unit, ran.join())
        assertTrue(skipped.isCancelled)
        val cancellation = assertThrows(CancellationException::class.java) { skipped.join() }
        assertTrue(cancellation.message!!.contains("closed during dedup batch"))
    }

    @Test
    fun `close from running delayed task cancels other due tasks claimed in same batch`() {
        val office = TestOffice(initialTick = 5)
        val order = mutableListOf<String>()

        val first = office.submitDelayedTaskFuture(PPhase.ALL, 0) {
            order += "first"
            office.closeTaskOffice("closed during delayed batch")
        }
        val second = office.submitDelayedTaskFuture(PPhase.ALL, 0) {
            order += "second"
        }

        office.processTasks(PPhase.ALL)

        assertEquals(listOf("first"), order)
        assertSame(Unit, first.join())
        assertTrue(second.isCancelled)
        val cancellation = assertThrows(CancellationException::class.java) { second.join() }
        assertTrue(cancellation.message!!.contains("closed during delayed batch"))
    }

    @Test
    fun `close from another thread cancels claimed task not started and lets running task finish`() {
        val office = TestOffice()
        val order = mutableListOf<String>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        val running = office.submitDelayedTaskFuture(PPhase.ALL, 0) {
            order += "running-start"
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            order += "running-end"
        }
        val claimedNotStarted = office.submitDelayedTaskFuture(PPhase.ALL, 0) {
            order += "next"
        }

        val processor = thread(name = "task-office-test") { office.processTasks(PPhase.ALL) }
        val didStart = started.await(5, TimeUnit.SECONDS)
        try {
            if (didStart) office.closeTaskOffice("closed while batch running")
        } finally {
            release.countDown()
        }
        processor.join(5_000)

        assertTrue(didStart)
        assertFalse(processor.isAlive)
        assertSame(Unit, running.join())
        assertTrue(claimedNotStarted.isCancelled)
        val cancellation = assertThrows(CancellationException::class.java) { claimedNotStarted.join() }
        assertTrue(cancellation.message!!.contains("closed while batch running"))
        assertEquals(listOf("running-start", "running-end"), order)
    }

    @Test
    fun `fatal error completes future propagates and leaves later immediate tasks queued`() {
        val office = TestOffice()
        val fatal = FatalTaskError("boom")
        val order = mutableListOf<String>()
        var observed: Throwable? = null

        val failed = office.submitImmediateTaskFuture(PPhase.ALL) { throw fatal }
        val after = office.submitImmediateTaskFuture(PPhase.ALL) { order += "after" }
        failed.whenComplete { _, error -> observed = error }

        val thrown = assertThrows(FatalTaskError::class.java) { office.processTasks(PPhase.ALL) }

        assertSame(fatal, thrown)
        assertSame(fatal, observed)
        assertTrue(failed.isCompletedExceptionally)
        assertFalse(after.isDone)
        assertTrue(order.isEmpty())

        office.processTasks(PPhase.ALL)
        assertSame(Unit, after.join())
        assertEquals(listOf("after"), order)
    }

    @Test
    fun `fatal error cancels remaining tasks claimed in same deduplicated batch`() {
        val office = TestOffice()
        val fatal = FatalTaskError("boom")
        var executions = 0

        val first = office.submitDeduplicatedTaskFuture("first", PPhase.ALL) {
            executions++
            throw fatal
        }
        val second = office.submitDeduplicatedTaskFuture("second", PPhase.ALL) {
            executions++
            throw fatal
        }

        val thrown = assertThrows(FatalTaskError::class.java) { office.processTasks(PPhase.ALL) }

        assertSame(fatal, thrown)
        assertEquals(1, executions)
        val futures = listOf(first, second)
        val failed = futures.single { it.isCompletedExceptionally && !it.isCancelled }
        val cancelled = futures.single { it.isCancelled }
        val executionError = assertThrows(ExecutionException::class.java) { failed.get() }
        assertSame(fatal, executionError.cause)
        val cancellation = assertThrows(CancellationException::class.java) { cancelled.join() }
        assertTrue(cancellation.message!!.contains("FatalTaskError"))
        office.processTasks(PPhase.ALL)
        assertEquals(1, executions)
    }
}
