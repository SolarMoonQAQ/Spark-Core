package cn.solarmoon.spark_core.registry.client

import cn.solarmoon.spark_core.event.ItemInHandModelRegisterEvent
import cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageBakedModel
import cn.solarmoon.spark_core.util.PerspectiveBakedModel
import net.minecraft.client.resources.model.BakedModel
import net.minecraft.client.resources.model.ModelResourceLocation
import net.minecraft.core.registries.Registries
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.ModLoader
import net.neoforged.neoforge.client.event.ModelEvent
import net.neoforged.neoforge.registries.RegisterEvent
import java.util.IdentityHashMap
import kotlin.collections.set

object SparkModelRegister {

    private val PERSPECTIVE_MODEL_LIST = mutableListOf<Pair<ModelResourceLocation, ModelResourceLocation>>()

    private fun reg(event: RegisterEvent) {
        if (event.registryKey.equals(Registries.ITEM)) {
            ModLoader.postEvent(ItemInHandModelRegisterEvent(PERSPECTIVE_MODEL_LIST))
        }
    }

    private fun onBaked(event: ModelEvent.BakingCompleted) {
        val models = event.modelBakery.bakedTopLevelModels
        PERSPECTIVE_MODEL_LIST.forEach {
            val newModel = PerspectiveBakedModel(models[it.first]!!, models[it.second]!!)
            models[it.first] = newModel
        }
    }

    private fun onModifyBakingResult(event: ModelEvent.ModifyBakingResult) {
        val wrapped = IdentityHashMap<BakedModel, VoxelDamageBakedModel>()
        event.models.replaceAll { id, model ->
            if (id.variant == "inventory" || id.variant == "standalone" || model.isCustomRenderer || model is VoxelDamageBakedModel) {
                model
            } else {
                wrapped.computeIfAbsent(model, ::VoxelDamageBakedModel)
            }
        }
    }

    private fun registerModels(event: ModelEvent.RegisterAdditional) {
        PERSPECTIVE_MODEL_LIST.forEach { event.register(it.second) }
    }

    @JvmStatic
    fun register(bus: IEventBus) {
        bus.addListener(::onBaked)
        bus.addListener(::onModifyBakingResult)
        bus.addListener(::registerModels)
        bus.addListener(::reg)
    }

}