package cn.solarmoon.spark_core.state_machine.graph

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.state_machine.graph.actions.DebugOutputAction
import com.mojang.serialization.Codec
import com.mojang.serialization.DataResult
import com.mojang.serialization.MapCodec
import net.minecraft.resources.ResourceLocation
import java.util.concurrent.ConcurrentHashMap

interface StateAction {

    fun execute(controller: StateGraphController)

    val codec: MapCodec<out StateAction>

    companion object {
        private val idToCodec = ConcurrentHashMap<ResourceLocation, MapCodec<out StateAction>>()
        private val codecToId = ConcurrentHashMap<MapCodec<out StateAction>, ResourceLocation>()

        @Volatile
        private var builtinsRegistered = false

        private fun ensureBuiltinsRegistered() {
            if (builtinsRegistered) return
            synchronized(this) {
                if (builtinsRegistered) return
                builtinsRegistered = true
                register(ResourceLocation(SparkCore.MOD_ID, "debug_output"), DebugOutputAction.CODEC)
            }
        }

        @JvmStatic
        fun register(id: ResourceLocation, codec: MapCodec<out StateAction>) {
            idToCodec[id] = codec
            codecToId[codec] = id
        }

        private val TYPE_CODEC: Codec<MapCodec<out StateAction>> = ResourceLocation.CODEC.comapFlatMap(
            { id ->
                ensureBuiltinsRegistered()
                idToCodec[id]?.let { DataResult.success(it) } ?: DataResult.error { "Unknown StateAction codec: $id" }
            },
            { codec ->
                ensureBuiltinsRegistered()
                codecToId[codec] ?: error("Unregistered StateAction codec: $codec")
            }
        )

        val CODEC: Codec<StateAction> = TYPE_CODEC.dispatch(
            StateAction::codec
        ) { it.codec() }
    }

}