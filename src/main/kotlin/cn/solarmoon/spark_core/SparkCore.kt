package cn.solarmoon.spark_core

import cn.solarmoon.spark_core.physics.NativeLoader
import cn.solarmoon.spark_core.physics.body.CollisionFuncApplier
import cn.solarmoon.spark_core.physics.level.PhysicsLevelApplier
import cn.solarmoon.spark_core.physics.level.ClientPhysicsLevelApplier
import cn.solarmoon.spark_core.physics.network.PhysicsNetwork
import cn.solarmoon.spark_core.physics.terrain.BlockPhysicsDataMaps
import cn.solarmoon.spark_core.physics.terrain.FluidPhysicsDataMaps
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.loading.FMLEnvironment
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Spark Core 1.20.1 Forge 入口。
 *
 * 里程碑 1 只注册物理核心（物理世界生命周期、默认实体刚体、Bullet native 与通用配置）。
 * 动画、粒子、状态机、内容包等模块的源码仍保留在仓库中，待后续模块迁移完成后重新接入。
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
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SparkCoreConfig.SPEC)

        MinecraftForge.EVENT_BUS.register(PhysicsLevelApplier)
        MinecraftForge.EVENT_BUS.register(CollisionFuncApplier)
        MinecraftForge.EVENT_BUS.register(BlockPhysicsDataMaps)
        MinecraftForge.EVENT_BUS.register(FluidPhysicsDataMaps)
        if (FMLEnvironment.dist.isClient) {
            MinecraftForge.EVENT_BUS.register(ClientPhysicsLevelApplier)
        }
    }
}
