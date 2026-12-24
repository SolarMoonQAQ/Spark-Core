package cn.solarmoon.spark_core.physics.terrain.voxel.client

import net.minecraft.client.resources.model.BakedModel
import net.minecraft.client.resources.model.ModelResourceLocation
import net.minecraftforge.client.event.ModelEvent
import net.minecraftforge.eventbus.api.IEventBus
import java.util.IdentityHashMap

/**
 * 1.20.1 Forge 客户端方块模型包装注册：在烘焙完成后将世界内方块模型替换为 [VoxelDamageBakedModel]。
 */
object VoxelDamageModelRegister {

    private fun onModifyBakingResult(event: ModelEvent.ModifyBakingResult) {
        val wrapped = IdentityHashMap<BakedModel, VoxelDamageBakedModel>()
        event.models.replaceAll { id, model ->
            val variant = (id as? ModelResourceLocation)?.variant
            if (variant == "inventory" || variant == "standalone" || model.isCustomRenderer || model is VoxelDamageBakedModel) {
                model
            } else {
                wrapped.computeIfAbsent(model, ::VoxelDamageBakedModel)
            }
        }
    }

    @JvmStatic
    fun register(modBus: IEventBus) {
        modBus.addListener(::onModifyBakingResult)
    }
}
