package cn.solarmoon.spark_core.physics.network

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundFadePayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundStopPayload
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakePayload
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.network.NetworkEvent
import net.minecraftforge.network.NetworkRegistry
import net.minecraftforge.network.PacketDistributor
import net.minecraftforge.network.simple.SimpleChannel
import java.util.function.Supplier

/**
 * Spark-Core 1.20.1 的 Forge `SimpleChannel` 网络层。
 *
 * 承载物理地形更新、相机震动与声速传播音频的 S2C 同步包。
 */
object PhysicsNetwork {

    // 从协议 2 起，定点声音包末尾增加波面发出时的音速。旧版读写格式不兼容。
    private const val PROTOCOL_VERSION = "2"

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
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handle(payload) } }
        )

        CHANNEL.registerMessage(
            1,
            CameraShakePayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> CameraShakePayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleCameraShake(payload) } }
        )

        CHANNEL.registerMessage(
            2,
            SpreadingSoundPayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> SpreadingSoundPayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleSpreadingSound(payload) } }
        )

        CHANNEL.registerMessage(
            3,
            SpreadingSoundFadePayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> SpreadingSoundFadePayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleSpreadingSoundFade(payload) } }
        )

        CHANNEL.registerMessage(
            4,
            SpreadingSoundStopPayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> SpreadingSoundStopPayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleSpreadingSoundStop(payload) } }
        )
    }

    private fun handleClientWork(
        contextSupplier: Supplier<NetworkEvent.Context>,
        action: () -> Unit
    ) {
        val context = contextSupplier.get()
        context.enqueueWork(action)
        context.setPacketHandled(true)
    }

    /** 把服务端实际发生过变化的 section 通知给该维度的所有客户端。 */
    @JvmStatic
    fun sendTerrainUpdate(level: ServerLevel, payload: TerrainUpdatePayload) {
        CHANNEL.send(PacketDistributor.DIMENSION.with { level.dimension() }, payload)
    }

    /** 发送相机震动包给指定玩家客户端。 */
    @JvmStatic
    fun sendCameraShake(player: ServerPlayer, payload: CameraShakePayload) {
        CHANNEL.send(PacketDistributor.PLAYER.with { player }, payload)
    }

    /** 向指定坐标附近的玩家广播声速传播音效。 */
    @JvmStatic
    fun sendSpreadingSoundNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        payload: SpreadingSoundPayload
    ) {
        CHANNEL.send(
            PacketDistributor.NEAR.with { PacketDistributor.TargetPoint(x, y, z, radius, level.dimension()) },
            payload
        )
    }

    /** 向维度内所有客户端发送音效淡出包。 */
    @JvmStatic
    fun sendSpreadingSoundFade(level: ServerLevel, payload: SpreadingSoundFadePayload) {
        CHANNEL.send(PacketDistributor.DIMENSION.with { level.dimension() }, payload)
    }

    /** 向维度内所有客户端发送音效立即停止包。 */
    @JvmStatic
    fun sendSpreadingSoundStop(level: ServerLevel, payload: SpreadingSoundStopPayload) {
        CHANNEL.send(PacketDistributor.DIMENSION.with { level.dimension() }, payload)
    }
}
