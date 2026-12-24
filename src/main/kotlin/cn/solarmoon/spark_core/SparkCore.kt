package cn.solarmoon.spark_core

import cn.solarmoon.spark_core.entry_builder.ObjectRegister
import cn.solarmoon.spark_core.pack.NativeLoader
import cn.solarmoon.spark_core.physics.terrain.voxel.PhysicsTerrainVoxels
import cn.solarmoon.spark_core.registry.client.SparkClientEventRegister
import cn.solarmoon.spark_core.registry.client.SparkModelRegister
import cn.solarmoon.spark_core.registry.client.SparkParticleProviderRegister
import cn.solarmoon.spark_core.registry.client.SparkShaders
import cn.solarmoon.spark_core.registry.common.*
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.ModContainer
import net.neoforged.fml.common.Mod
import net.neoforged.fml.config.ModConfig
import net.neoforged.fml.loading.FMLEnvironment
import org.slf4j.Logger
import org.slf4j.LoggerFactory

@Mod(SparkCore.MOD_ID)
class SparkCore(modEventBus: IEventBus, modContainer: ModContainer) {

    companion object {
        const val MOD_ID = "spark_core"
        @JvmField
        val LOGGER = logger()
        val REGISTER = ObjectRegister(MOD_ID)
        lateinit var EVENT_BUS: IEventBus
            private set

        fun logger(suffix: String = ""): Logger = LoggerFactory.getLogger("星火核心/$suffix")
    }

    init {
        EVENT_BUS = modEventBus
        NativeLoader.load(MOD_ID)
        REGISTER.register(modEventBus)

        // 注册 Common Config（本地独立配置）
        modContainer.registerConfig(ModConfig.Type.COMMON, SparkCoreConfig.SPEC)
        // 注册 VoxelCarve 脏 Section 监听，桥接 Bullet 物理地形同步与半格碰撞重建
        PhysicsTerrainVoxels.registerVoxelDamageListener()

        if (FMLEnvironment.dist.isClient) {
            SparkClientEventRegister.register()
            SparkModelRegister.register(modEventBus)
            SparkShaders.register(modEventBus)
            SparkParticleProviderRegister.register(modEventBus)
            SparkVisualEffects.register()
        }

        SparkRegistries.register()
        SparkAttachments.register()
        SparkCommonEventRegister.register(modEventBus)
        SparkPayloadRegister.register(modEventBus)
        SparkDataComponents.register()
        SparkCodeRegister.register(modEventBus)
        SparkCommandRegister.register()
        SparkSyncerTypes.register()
        SparkCapabilities.register()
        SparkParticles.register()
        SparkPackModuleRegister.register(modEventBus)
        SparkStateMachineRegister.register()
        SparkSounds.register()
    }

}
