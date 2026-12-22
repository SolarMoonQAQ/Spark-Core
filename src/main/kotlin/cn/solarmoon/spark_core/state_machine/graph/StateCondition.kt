package cn.solarmoon.spark_core.state_machine.graph

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.state_machine.graph.StateCondition.Reverse
import cn.solarmoon.spark_core.state_machine.graph.conditions.HasTagCondition
import com.mojang.serialization.Codec
import com.mojang.serialization.DataResult
import com.mojang.serialization.MapCodec
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.resources.ResourceLocation
import java.util.concurrent.ConcurrentHashMap

interface StateCondition {

    val codec: MapCodec<out StateCondition>

    fun check(controller: StateGraphController): Boolean

    // 逻辑非
    operator fun not() = Reverse(this)

    // 逻辑或
    infix fun or(other: StateCondition) = Any(listOf(this, other))

    // 逻辑与
    infix fun and(other: StateCondition) = All(listOf(this, other))

    companion object {
        private val idToCodec = ConcurrentHashMap<ResourceLocation, MapCodec<out StateCondition>>()
        private val codecToId = ConcurrentHashMap<MapCodec<out StateCondition>, ResourceLocation>()

        @Volatile
        private var builtinsRegistered = false

        private fun ensureBuiltinsRegistered() {
            if (builtinsRegistered) return
            synchronized(this) {
                if (builtinsRegistered) return
                builtinsRegistered = true
                register(ResourceLocation(SparkCore.MOD_ID, "true"), True.codec)
                register(ResourceLocation(SparkCore.MOD_ID, "false"), False.codec)
                register(ResourceLocation(SparkCore.MOD_ID, "reverse"), Reverse.CODEC)
                register(ResourceLocation(SparkCore.MOD_ID, "any"), Any.CODEC)
                register(ResourceLocation(SparkCore.MOD_ID, "all"), All.CODEC)
                register(ResourceLocation(SparkCore.MOD_ID, "has_tag"), HasTagCondition.CODEC)
            }
        }

        @JvmStatic
        fun register(id: ResourceLocation, codec: MapCodec<out StateCondition>) {
            idToCodec[id] = codec
            codecToId[codec] = id
        }

        private val TYPE_CODEC: Codec<MapCodec<out StateCondition>> = ResourceLocation.CODEC.comapFlatMap(
            { id ->
                ensureBuiltinsRegistered()
                idToCodec[id]?.let { DataResult.success(it) } ?: DataResult.error { "Unknown StateCondition codec: $id" }
            },
            { codec ->
                ensureBuiltinsRegistered()
                codecToId[codec] ?: error("Unregistered StateCondition codec: $codec")
            }
        )

        val CODEC: Codec<StateCondition> = TYPE_CODEC.dispatch(
            StateCondition::codec
        ) { it.codec() }
    }

    object True : StateCondition {
        override val codec: MapCodec<out StateCondition> = MapCodec.unit(True)

        override fun check(controller: StateGraphController): Boolean = true
    }

    object False : StateCondition {
        override val codec: MapCodec<out StateCondition> = MapCodec.unit(False)

        override fun check(controller: StateGraphController): Boolean = false
    }

    class Reverse(
        val condition: StateCondition
    ): StateCondition {

        override val codec: MapCodec<out StateCondition> = CODEC

        override fun check(controller: StateGraphController): Boolean = !condition.check(controller)

        companion object {
            val CODEC = RecordCodecBuilder.mapCodec {
                it.group(
                    StateCondition.CODEC.fieldOf("condition").forGetter(Reverse::condition)
                ).apply(it, ::Reverse)
            }
        }
    }

    class Any(
        val conditions: List<StateCondition>
    ): StateCondition {
        override val codec: MapCodec<out StateCondition> = CODEC

        override fun check(controller: StateGraphController): Boolean = conditions.any { it.check(controller) }

        companion object {
            val CODEC = RecordCodecBuilder.mapCodec {
                it.group(
                    StateCondition.CODEC.listOf().fieldOf("conditions").forGetter(Any::conditions)
                ).apply(it, ::Any)
            }
        }
    }

    class All(
        val conditions: List<StateCondition>
    ) : StateCondition {
        override val codec: MapCodec<out StateCondition> = CODEC

        override fun check(controller: StateGraphController): Boolean =
            conditions.all { it.check(controller) }

        companion object {
            val CODEC = RecordCodecBuilder.mapCodec {
                it.group(
                    StateCondition.CODEC.listOf().fieldOf("conditions").forGetter(All::conditions)
                ).apply(it, ::All)
            }
        }
    }

}

