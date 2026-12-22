package cn.solarmoon.spark_core.state_machine.perf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.onEntry
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transitionConditionally
import ru.nsk.kstatemachine.statemachine.InternalStateMachine
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.onTransitionComplete
import ru.nsk.kstatemachine.statemachine.processEventBlocking
import ru.nsk.kstatemachine.statemachine.startBlocking
import ru.nsk.kstatemachine.transition.TransitionType
import ru.nsk.kstatemachine.transition.noTransition
import ru.nsk.kstatemachine.transition.targetState

/**
 * 针对 `InternalState.findUniqueResolvedTransition` 单遍扫描与相关解析语义的行为回归测试。
 */
class KStateMachineOptimizationGuardTest {

    @Test
    fun `每个匹配转移的 direction 只求值一次`() {
        var evaluations = 0
        val machine = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            a.transitionConditionally<ProbeEvent>("probe") {
                type = TransitionType.EXTERNAL
                direction = {
                    evaluations++
                    targetState(a)
                }
            }
        }
        machine.startBlocking()

        machine.processEventBlocking(ProbeEvent)
        assertEquals(1, evaluations)
        machine.processEventBlocking(ProbeEvent)
        assertEquals(2, evaluations)
    }

    @Test
    fun `LOCAL 自转移仍然求值 direction`() {
        var evaluations = 0
        val machine = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            a.transitionConditionally<ProbeEvent>("self") {
                direction = {
                    evaluations++
                    targetState(a)
                }
            }
        }
        machine.startBlocking()

        machine.processEventBlocking(ProbeEvent)
        machine.processEventBlocking(ProbeEvent)
        assertEquals(2, evaluations)
    }

    @Test
    fun `noTransition 的转移被正确跳过`() {
        var reached = false
        val machine = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            val b = state("b")
            a.transitionConditionally<ProbeEvent>("never") { direction = { noTransition() } }
            a.transitionConditionally<ProbeEvent>("always") { direction = { targetState(b) } }
            b.onEntry { reached = true }
        }
        machine.startBlocking()

        machine.processEventBlocking(ProbeEvent)
        assertTrue(reached)
    }

    @Test
    fun `未匹配事件的转移不求值 direction 且无转移时返回 IGNORED`() {
        var matchedEvaluations = 0
        var unmatchedEvaluations = 0
        val machine = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            val b = state("b")
            val c = state("c")
            a.transitionConditionally<OtherEvent>("other") {
                direction = { unmatchedEvaluations++; targetState(c) }
            }
            a.transitionConditionally<ProbeEvent>("probe") {
                direction = { matchedEvaluations++; targetState(b) }
            }
        }
        machine.startBlocking()

        machine.processEventBlocking(ProbeEvent)
        assertEquals(1, matchedEvaluations)
        assertEquals(0, unmatchedEvaluations)

        assertEquals(ProcessingResult.IGNORED, machine.processEventBlocking(OtherEvent))
        assertEquals(0, unmatchedEvaluations)
        assertEquals(1, matchedEvaluations)
    }

    @Test
    fun `多个转移匹配时默认抛异常，允许多转移匹配时取第一条并短路`() {
        val strict = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            val b = state("b")
            a.transitionConditionally<ProbeEvent>("t1") { direction = { targetState(b) } }
            a.transitionConditionally<ProbeEvent>("t2") { direction = { targetState(b) } }
        }
        strict.startBlocking()
        val e = assertThrows<IllegalStateException> { strict.processEventBlocking(ProbeEvent) }
        assertTrue(e.message!!.contains("Multiple transitions match"))

        var firstHit = false
        var secondHit = false
        val permissive = createStdLibStateMachine(
            start = false,
            creationArguments = buildCreationArguments { doNotThrowOnMultipleTransitionsMatch = true }
        ) {
            val a = initialState("a")
            val b = state("b")
            val c = state("c")
            a.transitionConditionally<ProbeEvent>("t1") { direction = { firstHit = true; targetState(b) } }
            a.transitionConditionally<ProbeEvent>("t2") { direction = { secondHit = true; targetState(c) } }
        }
        permissive.startBlocking()
        permissive.processEventBlocking(ProbeEvent)
        assertTrue(firstHit)
        assertFalse(secondHit)
    }

    @Test
    fun `doNotThrow 模式下中间层无转移时仍能命中深层转移`() {
        var triggered = false
        val machine = createStdLibStateMachine(
            start = false,
            creationArguments = buildCreationArguments { doNotThrowOnMultipleTransitionsMatch = true }
        ) {
            val top = initialState("top")
            val mid = top.state("mid")
            top.setInitialState(mid)
            val leaf = mid.state("leaf")
            mid.setInitialState(leaf)

            leaf.transitionConditionally<ProbeEvent>("leafT") {
                direction = {
                    triggered = true
                    targetState(leaf)
                }
            }
        }
        machine.startBlocking()

        assertEquals(ProcessingResult.PROCESSED, machine.processEventBlocking(ProbeEvent))
        assertTrue(triggered)
    }

    @Test
    fun `监听器静默段内转移不通知外部，关闭后恢复通知`() {
        var notified = 0
        val machine = createStdLibStateMachine(start = false) {
            val a = initialState("a")
            val b = state("b")
            a.transitionConditionally<ProbeEvent>("go") { direction = { targetState(b) } }
            b.transitionConditionally<ProbeEvent>("back") { direction = { targetState(a) } }
        }
        machine.startBlocking()

        machine.onTransitionComplete { _, _ -> notified++ }

        val section = (machine as InternalStateMachine).openListenersMutationSection()
        assertEquals(ProcessingResult.PROCESSED, machine.processEventBlocking(ProbeEvent))
        section.close()
        assertEquals(0, notified, "监听器静默段内不应发出通知")

        assertEquals(ProcessingResult.PROCESSED, machine.processEventBlocking(ProbeEvent))
        assertEquals(1, notified, "关闭静默段后的真实转移应恢复通知")
    }

    private object ProbeEvent : Event
    private object OtherEvent : Event
}
