package cn.solarmoon.spark_core.registry.common

import cn.solarmoon.spark_core.SparkCore
import net.minecraft.resources.ResourceLocation
import net.minecraft.sounds.SoundEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.registries.DeferredRegister
import net.minecraftforge.registries.ForgeRegistries
import net.minecraftforge.registries.RegistryObject

object SparkSounds {

    private val SOUND_EVENTS: DeferredRegister<SoundEvent> =
        DeferredRegister.create(ForgeRegistries.SOUND_EVENTS, SparkCore.MOD_ID)

    @JvmStatic
    val CUSTOM_SOUND: RegistryObject<SoundEvent> = SOUND_EVENTS.register("custom_sound") {
        SoundEvent.createVariableRangeEvent(ResourceLocation(SparkCore.MOD_ID, "custom_sound"))
    }

    @JvmStatic
    fun register(modBus: IEventBus) {
        SOUND_EVENTS.register(modBus)
    }
}