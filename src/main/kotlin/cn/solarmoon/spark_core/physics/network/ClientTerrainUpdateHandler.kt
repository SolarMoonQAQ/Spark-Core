package cn.solarmoon.spark_core.physics.network

import cn.solarmoon.spark_core.api.SpreadingSoundHelper
import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelDamagePayload
import cn.solarmoon.spark_core.physics.terrain.voxel.SectionVoxelOpsPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundFadePayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundStopPayload
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakePayload
import net.minecraft.client.Minecraft
import net.minecraftforge.fml.loading.FMLEnvironment

/** 客户端 S2C 网络包统一分派，避免服务端加载 `net.minecraft.client.*`。 */
object ClientTerrainUpdateHandler {

    fun handle(payload: TerrainUpdatePayload) {
        if (!FMLEnvironment.dist.isClient) return
        val level = Minecraft.getInstance().level ?: return
        val physicsLevel = cn.solarmoon.spark_core.api.SparkLevel.getPhysicsLevelOrNull(level) ?: return
        physicsLevel.terrainManager.markDirtySections(payload.sections)
    }

    fun handleCameraShake(payload: CameraShakePayload) {
        if (!FMLEnvironment.dist.isClient) return
        CameraShakePayload.handleInClient(payload)
    }

    fun handleSpreadingSound(payload: SpreadingSoundPayload) {
        if (!FMLEnvironment.dist.isClient) return
        val level = Minecraft.getInstance().level ?: return
        SpreadingSoundHelper.playSpreadingSoundFromPacket(
            level,
            payload.uuid(),
            payload.soundEvent(),
            payload.soundSource(),
            payload.position(),
            payload.velocity(),
            payload.pitch(),
            payload.volume(),
            payload.fadeIn(),
            payload.fadeOut(),
            payload.loop()
        )
    }

    fun handleSpreadingSoundFade(payload: SpreadingSoundFadePayload) {
        if (!FMLEnvironment.dist.isClient) return
        val level = Minecraft.getInstance().level ?: return
        SpreadingSoundHelper.fadeSound(level, payload.uuid())
    }

    fun handleSpreadingSoundStop(payload: SpreadingSoundStopPayload) {
        if (!FMLEnvironment.dist.isClient) return
        val level = Minecraft.getInstance().level ?: return
        SpreadingSoundHelper.stopSound(level, payload.uuid())
    }

    fun handleVoxelDamage(payload: SectionVoxelDamagePayload) {
        if (!FMLEnvironment.dist.isClient) return
        SectionVoxelDamagePayload.clientHandler?.invoke(payload)
    }

    fun handleVoxelOps(payload: SectionVoxelOpsPayload) {
        if (!FMLEnvironment.dist.isClient) return
        SectionVoxelOpsPayload.clientHandler?.invoke(payload)
    }
}
