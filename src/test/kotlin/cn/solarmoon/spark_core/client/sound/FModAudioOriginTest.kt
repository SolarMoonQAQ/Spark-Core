package cn.solarmoon.spark_core.client.sound

import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** 验证共用坐标原点的稳定性与大坐标精度，不需要 FMOD native。 */
class FModAudioOriginTest {
    @Test
    fun `局部移动保留原点 超出范围后统一迁移`() {
        val camera = Vec3(29_999_000.125, 64.0, -29_999_000.25)
        val point = camera.add(3.25, 2.0, -5.5)
        val origin = FModSoundPlayer.selectAudioOrigin(null, camera, false)
        val nearby = camera.add(90.125, -1.0, 10.0)
        val sameOrigin = FModSoundPlayer.selectAudioOrigin(origin, nearby, true)
        assertSame(origin, sameOrigin)
        assertEquals(point.subtract(nearby), point.subtract(sameOrigin).subtract(nearby.subtract(sameOrigin)))

        val distant = camera.add(513.0, 0.0, 0.0)
        assertSame(origin, FModSoundPlayer.selectAudioOrigin(origin, distant, false))
        val movedOrigin = FModSoundPlayer.selectAudioOrigin(origin, distant, true)
        assertSame(distant, movedOrigin)
        assertEquals(point.subtract(distant), point.subtract(movedOrigin).subtract(distant.subtract(movedOrigin)))
    }

    @Test
    fun `没有原点时立即使用当前相机坐标`() {
        val position = Vec3(-10.0, 20.0, 30.0)
        assertSame(position, FModSoundPlayer.selectAudioOrigin(null, position, false))
        assertSame(position, FModSoundPlayer.selectAudioOrigin(null, position, true))
    }
}
