package cn.solarmoon.spark_core.state_machine.pseudo

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.event.StartEvent
import ru.nsk.kstatemachine.event.WrappedEvent
import ru.nsk.kstatemachine.state.DefaultState
import ru.nsk.kstatemachine.state.HistoryState
import ru.nsk.kstatemachine.state.HistoryType
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.activeStates
import ru.nsk.kstatemachine.state.findState
import ru.nsk.kstatemachine.state.historyState
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.onTransitionComplete
import ru.nsk.kstatemachine.statemachine.processEventBlocking
import ru.nsk.kstatemachine.statemachine.startBlocking
import ru.nsk.kstatemachine.statemachine.stopBlocking
import ru.nsk.kstatemachine.statemachine.undoBlocking

/**
 * `UndoState` 与 `DefaultHistoryState` 的语义安全网：锁定两者覆写 `recursiveAfterTransitionComplete`
 * 时的核心行为与“伪状态无子状态”的结构性前提。
 */
class PseudoStateSemanticsTest {

    private object Go : Event
    private object Step : Event
    private object Probe : Event
    private object Resume : Event

    private fun undoMachine(): StateMachine =
        createStdLibStateMachine(
            start = false,
            creationArguments = buildCreationArguments { isUndoEnabled = true }
        ) {
            val a = initialState("a")
            val b = state("b")
            val c = state("c")
            a.transition<Go>("a->b") { targetState = b }
            b.transition<Go>("b->c") { targetState = c }
        }

    private fun shallowHistoryMachine(): StateMachine =
        createStdLibStateMachine(start = false) {
            val off = initialState("off")
            val on = state("on") {
                val sub1 = initialState("sub1")
                val sub2 = state("sub2")
                historyState("hist", historyType = HistoryType.SHALLOW)
                sub1.transition<Step>("sub1->sub2") { targetState = sub2 }
            }
            off.transition<Resume>("off->on") { targetState = on }
            on.transition<Probe>("on->off") { targetState = off }
        }

    private fun deepHistoryMachine(): StateMachine =
        createStdLibStateMachine(start = false) {
            val off = initialState("off")
            val on = state("on") {
                initialState("level2") {
                    val l3a = initialState("level3a")
                    val l3b = state("level3b")
                    historyState("hist", historyType = HistoryType.DEEP)
                    l3a.transition<Step>("l3a->l3b") { targetState = l3b }
                }
            }
            off.transition<Resume>("off->on") { targetState = on }
            on.transition<Probe>("on->off") { targetState = off }
        }

    @Test
    fun `undo 逐级回退，栈空后忽略且不记录自身 WrappedEvent`() {
        val m = undoMachine()
        m.startBlocking()
        assertEquals(ProcessingResult.IGNORED, m.undoBlocking())
        assertEquals("a", m.activeStateName())

        m.processEventBlocking(Go) // a -> b
        m.processEventBlocking(Go) // b -> c
        assertEquals("c", m.activeStateName())

        assertEquals(ProcessingResult.PROCESSED, m.undoBlocking()) // c -> b
        assertEquals("b", m.activeStateName())
        assertEquals(ProcessingResult.PROCESSED, m.undoBlocking()) // b -> a
        assertEquals("a", m.activeStateName())
        // 若首次 undo 的 WrappedEvent 被重新压栈，此次会误弹回 b
        assertEquals(ProcessingResult.IGNORED, m.undoBlocking())
        assertEquals("a", m.activeStateName())

        m.processEventBlocking(Go)
        assertEquals("b", m.activeStateName())
    }

    @Test
    fun `未启用 undo 时调用 undo 抛异常`() {
        val m = createStdLibStateMachine(start = false) { initialState("a") }
        m.startBlocking()
        assertTrue(m.findState("undoState") == null)
        assertThrows<IllegalStateException> { m.undoBlocking() }
    }

    @Test
    fun `undo 转移的事件来自倒数第二条历史记录`() {
        val seen = mutableListOf<Event>()
        val m = undoMachine()
        m.onTransitionComplete { _, params -> seen += params.event }
        m.startBlocking()

        seen.clear()
        m.processEventBlocking(Go)
        assertEquals(listOf<Event>(Go), seen)

        seen.clear()
        m.undoBlocking()
        assertEquals(1, seen.size)
        val wrapped = seen.single() as? WrappedEvent
        assertTrue(wrapped != null && wrapped.event is StartEvent)
    }

    @Test
    fun `SHALLOW 历史记录父状态最后所处的子状态并在停止后回落默认态`() {
        val m = shallowHistoryMachine()
        m.startBlocking()
        val hist = m.findState<HistoryState>()!!
        assertEquals("sub1", hist.defaultState.name)

        m.processEventBlocking(Resume) // off -> on (sub1)
        m.processEventBlocking(Step)   // sub1 -> sub2
        assertEquals("sub2", hist.storedState.name)

        m.processEventBlocking(Probe)  // on -> off
        assertEquals("off", m.activeStateName())
        assertEquals("sub2", hist.storedState.name)

        m.stopBlocking()
        assertEquals("sub1", hist.storedState.name)
    }

    @Test
    fun `DEEP 历史记录下探到最深活跃叶`() {
        val m = deepHistoryMachine()
        m.startBlocking()
        val hist = m.findState<HistoryState>()!!
        assertEquals(HistoryType.DEEP, hist.historyType)

        m.processEventBlocking(Resume) // off -> on -> level2 -> level3a
        m.processEventBlocking(Step)   // level3a -> level3b
        assertEquals("level3b", m.activeStateName())
        assertEquals("level3b", hist.storedState.name)
    }

    @Test
    fun `DEEP 历史在停止后被停止转移重新记录`() {
        val m = deepHistoryMachine()
        m.startBlocking()
        m.processEventBlocking(Resume)
        m.processEventBlocking(Step)

        val hist = m.findState<HistoryState>()!!
        assertEquals("level3b", hist.storedState.name)

        m.stopBlocking()
        assertEquals("level3a", hist.storedState.name)
    }

    @Test
    fun `伪状态不含子状态且禁止添加子状态`() {
        val undoM = undoMachine().also { it.startBlocking() }
        val undo = undoM.findState("undoState")
        assertTrue(undo != null && undo.states.isEmpty())

        val histM = shallowHistoryMachine().also { it.startBlocking() }
        val hist = histM.findState<HistoryState>()!! as IState
        assertTrue(hist.states.isEmpty())
        assertThrows<UnsupportedOperationException> {
            hist.addState(DefaultState("illegal_child"))
        }
    }
}

private fun StateMachine.activeStateName(): String? =
    activeStates()
        .firstOrNull { state -> state.states.none { it.isActive } }
        ?.name
