package cn.solarmoon.spark_core.physics.network

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.network.NetworkEvent
import net.minecraftforge.network.NetworkRegistry
import net.minecraftforge.network.PacketDistributor
import net.minecraftforge.network.simple.SimpleChannel
import java.util.function.Supplier

/**
 * Spark-Core 1.20.1 的 Forge `SimpleChannel` 网络层。
 *
 * 当前只注册物理地形更新包；后续内容包同步、动画同步等迁移时在这里继续追加 message id。
 */
object PhysicsNetwork {

    private const val PROTOCOL_VERSION = "1"

    @JvmField
    val CHANNEL: SimpleChannel = NetworkRegistry.newSimpleChannel(
        ResourceLocation(SparkCore.MOD_ID, "physics"),
        Supplier { PROTOCOL_VERSION },
        { it == PROTOCOL_VERSION },
        { it == PROTOCOL_VERSION }
    )

    private var registered = false

    @JvmStatic
    fun register() {
        if (registered) return
        registered = true

        CHANNEL.registerMessage(
            0,
            TerrainUpdatePayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> TerrainUpdatePayload.decode(buf) },
            { payload, contextSupplier ->
                handleTerrainUpdate(payload, contextSupplier)
            }
        )
    }

    private fun handleTerrainUpdate(
        payload: TerrainUpdatePayload,
        contextSupplier: Supplier<NetworkEvent.Context>
    ) {
        val context = contextSupplier.get()
        context.enqueueWork {
            ClientTerrainUpdateHandler.handle(payload)
        }
        context.setPacketHandled(true)
    }

    /** 把服务端实际发生过变化的 section 通知给该维度的所有客户端。 */
    @JvmStatic
    fun sendTerrainUpdate(level: ServerLevel, payload: TerrainUpdatePayload) {
        CHANNEL.send(PacketDistributor.DIMENSION.with { level.dimension() }, payload)
    }
}
