package cn.solarmoon.spark_core.state_machine.graph.conditions

import cn.solarmoon.spark_core.js.molang.JSMolangValue
import cn.solarmoon.spark_core.js.molang.evalAsBoolean
import cn.solarmoon.spark_core.state_machine.graph.StateCondition
import cn.solarmoon.spark_core.state_machine.graph.StateGraphController
import com.mojang.serialization.MapCodec
import com.mojang.serialization.codecs.RecordCodecBuilder

/** 图可由多个控制器共享，每次求值读取当前控制器的 [StateGraphController.molangContext]。 */
class MoLangCondition(
    val expression: JSMolangValue
): StateCondition {

    override val codec = CODEC

    override fun check(controller: StateGraphController): Boolean {
        val context = controller.molangContext ?: return false
        return expression.evalAsBoolean(context)
    }

    companion object {
        val CODEC: MapCodec<MoLangCondition> = RecordCodecBuilder.mapCodec {
            it.group(
                JSMolangValue.CODEC.fieldOf("expression").forGetter(MoLangCondition::expression)
            ).apply(it, ::MoLangCondition)
        }
    }

}
