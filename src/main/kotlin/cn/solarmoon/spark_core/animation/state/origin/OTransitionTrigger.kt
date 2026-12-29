package cn.solarmoon.spark_core.animation.state.origin

import cn.solarmoon.spark_core.js.molang.JSMolangValue
import cn.solarmoon.spark_core.state_machine.graph.StateCondition
import cn.solarmoon.spark_core.state_machine.graph.StateTransition
import cn.solarmoon.spark_core.state_machine.graph.conditions.MoLangCondition
import com.mojang.serialization.Codec
import com.mojang.serialization.DataResult

/**
 * 将 Blockbench 状态转移条件解析为一次性事件或 MoLang 表达式。
 *
 * 以 {@code event.} 开头的条件会被解析为事件名，其余条件仍按 MoLang 表达式处理。
 */
sealed interface OTransitionTrigger {
    fun toTransition(target: String): StateTransition

    data class Event(val name: String) : OTransitionTrigger {
        override fun toTransition(target: String) = StateTransition(name, target, StateCondition.True)
    }

    data class Expression(val source: JSMolangValue) : OTransitionTrigger {
        override fun toTransition(target: String) = StateTransition(null, target, MoLangCondition(source))
    }

    data class Invalid(val source: JSMolangValue) : OTransitionTrigger {
        override fun toTransition(target: String): StateTransition = error(source.value)
    }

    companion object {
        /** 按声明顺序展平 Bedrock 的 transitions，允许多条边指向同一目标。 */
        val LIST_CODEC: Codec<List<Pair<String, JSMolangValue>>> =
            Codec.unboundedMap(Codec.STRING, JSMolangValue.CODEC).listOf().xmap(
                { groups -> groups.flatMap { it.toList() } },
                { entries -> entries.map { mapOf(it) } }
            )

        /** 供直接使用状态图的配置复用。简写无法保存带附加条件的事件边。 */
        val compiledCodec: Codec<List<StateTransition>> = LIST_CODEC.flatXmap(::compile) { edges ->
            val entries = edges.map { edge ->
                val condition = edge.condition
                val source = when {
                    edge.event != null && condition === StateCondition.True -> JSMolangValue(PREFIX + edge.event)
                    edge.event == null && condition is MoLangCondition -> condition.expression
                    else -> return@flatXmap DataResult.error { "Cannot encode shorthand transition to ${edge.target}" }
                }
                edge.target to source
            }
            DataResult.success(entries)
        }

        /** 逻辑图与动画图共用事件标记语法，非法事件在加载期报告。 */
        fun compile(entries: List<Pair<String, JSMolangValue>>): DataResult<List<StateTransition>> {
            val edges = entries.map { (target, source) ->
                val trigger = from(source)
                if (trigger is Invalid) return DataResult.error { "Invalid transition to $target: ${source.value}" }
                trigger.toTransition(target)
            }
            return DataResult.success(edges)
        }

        private const val PREFIX = "event."
        private fun isValidName(name: String): Boolean = name.isNotEmpty() && name.split('.').all { part ->
            part.isNotEmpty() && (part.first().isLetter() || part.first() == '_') &&
                part.drop(1).all { it.isLetterOrDigit() || it == '_' }
        }
        fun from(source: JSMolangValue): OTransitionTrigger {
            val text = source.value.trim()
            if (!text.startsWith(PREFIX)) return Expression(source)
            val name = text.removePrefix(PREFIX)
            return if (isValidName(name)) Event(name) else Invalid(source)
        }
    }
}
