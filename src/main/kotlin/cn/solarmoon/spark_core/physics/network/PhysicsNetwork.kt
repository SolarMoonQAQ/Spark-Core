package cn.solarmoon.spark_core.physics.network

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelDamagePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelOpsPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundFadePayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundStopPayload
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakePayload
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.chunk.LevelChunk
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

        CHANNEL.registerMessage(
            5,
            SectionVoxelDamagePayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> SectionVoxelDamagePayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleVoxelDamage(payload) } }
        )

        CHANNEL.registerMessage(
            6,
            SectionVoxelOpsPayload::class.java,
            { payload, buf -> payload.encode(buf) },
            { buf -> SectionVoxelOpsPayload.decode(buf) },
            { payload, contextSupplier -> handleClientWork(contextSupplier) { ClientTerrainUpdateHandler.handleVoxelOps(payload) } }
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

    /** 向追踪指定区块的所有客户端发送微体素损伤快照包。 */
    @JvmStatic
    fun sendVoxelDamageToTrackingChunk(chunk: LevelChunk, payload: SectionVoxelDamagePayload) {
        CHANNEL.send(PacketDistributor.TRACKING_CHUNK.with { chunk }, payload)
    }

    /** 向追踪指定区块的所有客户端发送确定性微体素雕刻原语包。 */
    @JvmStatic
    fun sendVoxelOpsToTrackingChunk(chunk: LevelChunk, payload: SectionVoxelOpsPayload) {
        CHANNEL.send(PacketDistributor.TRACKING_CHUNK.with { chunk }, payload)
    }

    /** 向单个玩家发送区块已有微体素损伤快照包。 */
    @JvmStatic
    fun sendVoxelDamageToPlayer(player: ServerPlayer, payload: SectionVoxelDamagePayload) {
        CHANNEL.send(PacketDistributor.PLAYER.with { player }, payload)
    }
}
