package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.Loop
import cn.solarmoon.spark_core.animation.anim.origin.OBoneAnimation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 检查骨骼各通道在首尾关键帧之外的取值，以及播放时间回绕时的姿态。 */
class OBoneAnimationSamplingTest {

    @Test
    fun delayedSingleKeyAppliesThroughoutEveryPlaybackMode() {
        val track = OBoneAnimation(
            linkedMapOf(0.125f to keyFrame(120f)),
            linkedMapOf(0.25f to keyFrame(32f)),
            linkedMapOf(0.5f to keyFrame(2f))
        )
        for (mode in Loop.entries) {
            val player = instance(StubAnimatable(), anim("leg" to track).copy(loop = mode, animationLength = 1f))
            for (time in listOf(0f, 0.125f, 0.5f, 0.99f, 1f, 1.01f)) {
                player.time = time
                val t = player.typedTime
                assertEquals(-2.094395f, track.getAnimRotAt(t, player).x, 1e-5f)
                assertEquals(2f, track.getAnimPosAt(t, player).y)
                assertEquals(2f, track.getAnimScaleAt(t, player).z)
            }
        }
    }

    @Test
    fun loopHoldsTheNearestEndpointOutsideTheKeyedInterval() {
        val track = OBoneAnimation(linkedMapOf(), linkedMapOf(0.25f to keyFrame(16f), 0.75f to keyFrame(48f)), linkedMapOf())
        val player = instance(StubAnimatable(), anim("leg" to track).copy(loop = Loop.TRUE, animationLength = 1f))
        for ((time, expected) in listOf(0f to 1f, 0.5f to 2f, 0.9f to 3f, 1f to 1f, 1.1f to 1f)) {
            player.time = time
            assertEquals(expected, track.getAnimPosAt(player.typedTime, player).y, 1e-5f)
        }
    }

    @Test
    fun splitKeyUsesPreAtTheKeyAndPostAfterIt() {
        val split = keyFrame(2f).copy(post = keyFrame(4f).post)
        val track = OBoneAnimation(linkedMapOf(), linkedMapOf(), linkedMapOf(0.5f to split))
        val player = instance(StubAnimatable(), anim("leg" to track))
        assertEquals(2f, track.getAnimScaleAt(0f, player).x)
        assertEquals(2f, track.getAnimScaleAt(0.5f, player).x)
        assertEquals(2f, track.getAnimScaleAt(0.5005f, player).x)
        assertEquals(4f, track.getAnimScaleAt(0.501f, player).x)
    }

    @Test
    fun missingChannelsKeepTheirNeutralValues() {
        val track = bone()
        val player = instance(StubAnimatable(), anim("leg" to track))
        assertEquals(0f, track.getAnimPosAt(0f, player).length())
        assertEquals(0f, track.getAnimRotAt(0f, player).length())
        assertEquals(1f, track.getAnimScaleAt(0f, player).x)
    }
}
