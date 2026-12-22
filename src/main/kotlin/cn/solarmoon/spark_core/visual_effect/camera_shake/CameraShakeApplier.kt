package cn.solarmoon.spark_core.visual_effect.camera_shake

import cn.solarmoon.spark_core.registry.common.SparkVisualEffects
import net.minecraftforge.client.event.ViewportEvent
import net.minecraftforge.eventbus.api.SubscribeEvent

object CameraShakeApplier {

    @SubscribeEvent
    fun cameraSetup(event: ViewportEvent.ComputeCameraAngles) {
        SparkVisualEffects.CAMERA_SHAKE.setupCamera(event)
    }

}