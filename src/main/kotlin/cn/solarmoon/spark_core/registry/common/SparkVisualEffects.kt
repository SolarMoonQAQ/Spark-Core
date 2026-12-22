package cn.solarmoon.spark_core.registry.common

import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShaker
import cn.solarmoon.spark_core.visual_effect.shape.ShapeRenderer
import cn.solarmoon.spark_core.visual_effect.trail.TrailRenderer

object SparkVisualEffects {

    @JvmStatic
    val TRAIL: TrailRenderer by lazy { TrailRenderer() }

    @JvmStatic
    val CAMERA_SHAKE: CameraShaker by lazy { CameraShaker() }

    @JvmStatic
    val SPORT: ShapeRenderer by lazy { ShapeRenderer() }

    @JvmStatic
    fun register() {
        TRAIL
        CAMERA_SHAKE
        SPORT
    }

}