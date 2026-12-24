package cn.solarmoon.spark_core

import cn.solarmoon.spark_core.physics.NativeLoader
import cn.solarmoon.spark_core.physics.body.CollisionFuncApplier
import cn.solarmoon.spark_core.physics.level.ClientPhysicsLevelApplier
import cn.solarmoon.spark_core.physics.level.PhysicsLevelApplier
import cn.solarmoon.spark_core.physics.network.PhysicsNetwork
import cn.solarmoon.spark_core.physics.terrain.BlockPhysicsDataMaps
import cn.solarmoon.spark_core.physics.terrain.FluidPhysicsDataMaps
import cn.solarmoon.spark_core.physics.terrain.voxel.TerrainVoxelDamageEvents
import cn.solarmoon.spark_core.physics.terrain.voxel.client.ClientVoxelDamage
import cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageModelRegister
import cn.solarmoon.spark_core.registry.client.SparkShaders
import cn.solarmoon.spark_core.registry.common.SparkSounds
import cn.solarmoon.spark_core.registry.common.SparkVisualEffects
import cn.solarmoon.spark_core.visual_effect.VisualEffectTicker
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakeApplier
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.loading.FMLEnvironment
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import thedarkcolour.kotlinforforge.forge.MOD_BUS

/**
 * Spark Core 1.20.1 Forge 入口。
 *
 * 已接入物理核心、物理可视化、声速传播音频、`visual_effect`（相机震动/拖尾/形状调试）、
 * 通用状态图引擎与纯数学骨骼/IK 求解器。
 */
@Mod(SparkCore.MOD_ID)
class SparkCore {

    companion object {
        const val MOD_ID = "spark_core"

        @JvmField
        val LOGGER: Logger = logger()

        fun logger(suffix: String = ""): Logger = LoggerFactory.getLogger("星火核心/$suffix")
    }

    init {
        NativeLoader.load(MOD_ID)
        PhysicsNetwork.register()
        SparkSounds.register(MOD_BUS)
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SparkCoreConfig.SPEC)
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, SparkCoreServerConfig.SPEC)

        MinecraftForge.EVENT_BUS.register(PhysicsLevelApplier)
        MinecraftForge.EVENT_BUS.register(CollisionFuncApplier)
        MinecraftForge.EVENT_BUS.register(BlockPhysicsDataMaps)
        MinecraftForge.EVENT_BUS.register(FluidPhysicsDataMaps)
        MinecraftForge.EVENT_BUS.register(TerrainVoxelDamageEvents)
        if (FMLEnvironment.dist.isClient) {
            SparkShaders.register(MOD_BUS)
            VoxelDamageModelRegister.register(MOD_BUS)
            SparkVisualEffects.register()
            ClientVoxelDamage.init()
            MinecraftForge.EVENT_BUS.register(ClientPhysicsLevelApplier)
            MinecraftForge.EVENT_BUS.register(ClientVoxelDamage)
            MinecraftForge.EVENT_BUS.register(VisualEffectTicker)
            MinecraftForge.EVENT_BUS.register(CameraShakeApplier)
        }
    }
}
