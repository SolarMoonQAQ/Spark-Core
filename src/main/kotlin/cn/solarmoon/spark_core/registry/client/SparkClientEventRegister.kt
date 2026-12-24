package cn.solarmoon.spark_core.registry.client

import cn.solarmoon.spark_core.client.sound.FModSoundPlayer
import cn.solarmoon.spark_core.entity.player.PlayerApplier
import cn.solarmoon.spark_core.local_control.LocalController
import cn.solarmoon.spark_core.pack.diagnostic.client.PackIssueNotifier
import cn.solarmoon.spark_core.pack.modules.FModModule
import cn.solarmoon.spark_core.physics.level.ClientPhysicsLevelApplier
import cn.solarmoon.spark_core.physics.terrain.voxel.client.ClientVoxelDamage
import cn.solarmoon.spark_core.visual_effect.VisualEffectTicker
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakeApplier
import net.neoforged.neoforge.common.NeoForge

object SparkClientEventRegister {

    @JvmStatic
    fun register() {
        add(ClientPhysicsLevelApplier)
        ClientVoxelDamage.init()
        add(ClientVoxelDamage)
        add(PlayerApplier.Client)
        add(VisualEffectTicker)
        add(CameraShakeApplier)
        add(LocalController)
        add(PackIssueNotifier)
        add(FModModule)
        add(FModSoundPlayer)
    }

    private fun add(event: Any) {
        NeoForge.EVENT_BUS.register(event)
    }

}
