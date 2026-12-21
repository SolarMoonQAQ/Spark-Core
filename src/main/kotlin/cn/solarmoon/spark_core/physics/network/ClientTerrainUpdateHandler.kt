package cn.solarmoon.spark_core.physics.network

import cn.solarmoon.spark_core.physics.terrain.TerrainUpdatePayload
import net.minecraft.client.Minecraft
import net.minecraftforge.fml.loading.FMLEnvironment

/** 客户端收到服务端地形脏 section 列表后，交给本地物理世界的 [PhysicsChunkManager]。 */
object ClientTerrainUpdateHandler {

    fun handle(payload: TerrainUpdatePayload) {
        if (!FMLEnvironment.dist.isClient) return
        val level = Minecraft.getInstance().level ?: return
        val physicsLevel = cn.solarmoon.spark_core.api.SparkLevel.getPhysicsLevelOrNull(level) ?: return
        physicsLevel.terrainManager.markDirtySections(payload.sections)
    }
}
