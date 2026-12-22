package cn.solarmoon.spark_core.state_machine.perf

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.HistoryType
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.InternalState
import ru.nsk.kstatemachine.state.historyState
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transitionConditionally
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.processEventBlocking
import ru.nsk.kstatemachine.statemachine.startBlocking
import ru.nsk.kstatemachine.transition.TransitionType
import ru.nsk.kstatemachine.transition.targetState
import java.lang.management.ManagementFactory

/**
 * `recursiveAfterTransitionComplete` 剪枝传播与相对分配缩放守卫。
 *
 * 覆写者由类层次自动探测：无覆写者时整棵子树被剪枝，覆写者藏在深层时整条祖先链被标记而旁支仍可剪枝；
 * 性能标签用例用小树 vs 宽树的相对分配比例（而非脆弱的绝对字节阈值）检测整树遍历退化。
 */
class KStateMachineAfterCompletePruningGuardTest {

    private object Go : Event

    private fun IState.needsCompletionCallback(): Boolean = (this as InternalState).needsAfterTransitionComplete

    @Test
    fun `没有覆写者的子树被剪枝`() {
        var nested: IState? = null
        val machine = createStdLibStateMachine(start = false) {
            initialState("a")
            nested = state("nested") {
                initialState("inner")
            }
        }

        assertFalse(machine.needsCompletionCallback())
        assertFalse(nested!!.needsCompletionCallback())
    }

    @Test
    fun `启用 undo 的机器不被剪枝`() {
        val machine = createStdLibStateMachine(
            start = false,
            creationArguments = buildCreationArguments { isUndoEnabled = true }
        ) {
            initialState("a")
        }

        assertTrue(machine.needsCompletionCallback())
    }

    @Test
    fun `深层覆写者让整条祖先链都不被剪枝`() {
        var on: IState? = null
        var sub1: IState? = null
        var hist: IState? = null
        val machine = createStdLibStateMachine(start = false) {
            initialState("off")
            on = state("on") {
                sub1 = initialState("sub1")
                hist = historyState("hist", historyType = HistoryType.SHALLOW)
            }
        }

        assertTrue(machine.needsCompletionCallback())
        assertTrue(on!!.needsCompletionCallback())
        assertTrue(hist!!.needsCompletionCallback())
        assertFalse(sub1!!.needsCompletionCallback())
    }

    @Test
    @Tag("performance")
    fun `宽树相对小树的单次转移分配量不随兄弟状态数线性膨胀`() {
        val bean = allocBean()
        assumeTrue(bean != null, "本 JVM 不支持线程分配量统计")

        val small = siblingMachine(SMALL_SIBLING_STATES).also { it.startBlocking() }
        val wide = siblingMachine(WIDE_SIBLING_STATES).also { it.startBlocking() }
        assertFalse(small.needsCompletionCallback())
        assertFalse(wide.needsCompletionCallback())

        val smallBytes = measureBytesPerOp(bean!!) { small.processEventBlocking(Go) }
        val wideBytes = measureBytesPerOp(bean) { wide.processEventBlocking(Go) }
        val ratio = wideBytes / smallBytes.coerceAtLeast(1.0)

        assertTrue(
            ratio < MAX_WIDE_TO_SMALL_RATIO,
            "宽树(%d 状态)与小树(%d 状态)单次转移分配比 %.2fx (%.0f vs %.0f B/op) 过高，整树遍历可能回归"
                .format(WIDE_SIBLING_STATES, SMALL_SIBLING_STATES, ratio, wideBytes, smallBytes)
        )
    }

    private fun siblingMachine(siblingCount: Int): StateMachine = createStdLibStateMachine(start = false) {
        val a = initialState("a")
        for (i in 1 until siblingCount) state("x$i")
        a.transitionConditionally<Go>("self") {
            type = TransitionType.EXTERNAL
            direction = { targetState(a) }
        }
    }

    @Suppress("DEPRECATION")
    private fun measureBytesPerOp(bean: com.sun.management.ThreadMXBean, op: () -> Unit): Double {
        val threadId = Thread.currentThread().id
        repeat(WARMUP_OPERATIONS) { op() }
        val before = bean.getThreadAllocatedBytes(threadId)
        repeat(MEASURED_OPERATIONS) { op() }
        return (bean.getThreadAllocatedBytes(threadId) - before).toDouble() / MEASURED_OPERATIONS
    }

    private fun allocBean(): com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported }
            ?.also { if (!it.isThreadAllocatedMemoryEnabled) it.isThreadAllocatedMemoryEnabled = true }

    private companion object {
        const val SMALL_SIBLING_STATES = 5
        const val WIDE_SIBLING_STATES = 150
        const val WARMUP_OPERATIONS = 20_000
        const val MEASURED_OPERATIONS = 100_000
        const val MAX_WIDE_TO_SMALL_RATIO = 2.5
    }
}
