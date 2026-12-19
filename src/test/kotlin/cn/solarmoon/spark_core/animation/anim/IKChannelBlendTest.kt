package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class IKChannelBlendTest {
    private val holder = StubAnimatable()
    private val channels = AnimScalars()

    private fun AnimLayer.play(json: String, weight: Float = 1f): AnimInstance {
        val clip = OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(json)).result().orElseThrow()
        return instance(holder, clip, weight).also(::addAnimation)
    }

    private fun sample() = channels.sample(holder.animController.layers.values)

    @Test
    fun weightOnlyClipDoesNotOverrideOrDiluteMixedTransforms() {
        val lower = layerFor(holder, 1)
        val upper = layerFor(holder, 2)
        lower.play("""{"bones":{"arm":{"position":[-64,0,0],"rotation":[30,0,0],"scale":[2,2,2]}}}""", 0.25f)
        val before = holder.animController.blendBone("arm")
        lower.play("""{"bones":{"arm":{"ik_weight":0.6}}}""")
        upper.play("""{"bones":{"arm":{"ik_weight":0.2}}}""", 0.5f)
        sample()
        assertEquals(0.25f, lower.getBoneWeight("arm"))
        assertTrue(lower.hasTransformContribution("arm"))
        assertFalse(upper.hasTransformContribution("arm"))
        assertEquals(before, holder.animController.blendBone("arm"))
        assertEquals(0.4f, channels.ikWeight("arm"), 1e-6f)

        upper.play("""{"bones":{"arm":{"ik_weight":1,"position":[-16,0,0]}}}""")
        assertTrue(upper.hasTransformContribution("arm"))
        assertEquals(1f, upper.getBoneWeight("arm"))
    }

    @Test
    fun missingZeroAndFadedOutChannelsKeepDistinctMeanings() {
        val layer = layerFor(holder)
        val aim = layer.play("""{"bones":{"body":{"ik_weight":0.7}}}""", 0.5f)
        layer.play("""{"bones":{"body":{"rotation":[0,45,0]}}}""")
        sample()
        assertTrue(channels.hasIkWeight("body"))
        assertEquals(0.425f, channels.ikWeight("body", 0.15f), 1e-6f)

        aim.currentWeight = 0f
        val lock = layer.play("""{"bones":{"body":{"ik_weight":0}},"curves":{"plant":0}}""", 0.5f)
        sample()
        assertEquals(0.075f, channels.ikWeight("body", 0.15f), 1e-6f)
        assertTrue(channels.hasCurve("plant"))
        assertEquals(0.5f, channels.curve("plant", 1f))
        assertEquals(0f, channels.curve("plant", 0f))
        lock.currentWeight = 0f
        sample()
        assertFalse(channels.hasIkWeight("body"))
        assertFalse(channels.hasCurve("plant"))
        assertEquals(0.15f, channels.ikWeight("body", 0.15f))
        assertEquals(1f, channels.curve("plant", 1f))
    }

    @Test
    fun independentChannelsUseOnlyTheirOwnDenominatorsAcrossAdditiveLayers() {
        val lower = layerFor(holder, 0)
        lower.play("""{"curves":{"arm":-2,"stance":2},"bones":{"arm":{"ik_weight":0}}}""", 0.75f)
        lower.play("""{"curves":{"arm":4},"bones":{"arm":{"ik_weight":1}}}""", 0.75f)
        val upper = layerFor(holder, 1)
        upper.blendMode = BlendMode.ADDITIVE
        upper.play("""{"curves":{"arm":3},"bones":{"arm":{"ik_weight":0}}}""", 0.25f)
        sample()
        assertEquals(1.5f, channels.curve("arm"), 1e-6f)
        assertEquals(0.375f, channels.ikWeight("arm"), 1e-6f)
        assertEquals(0.5f, channels.curve("stance", -4f), 1e-6f)
        assertFalse(channels.hasIkWeight("stance"))
        channels.clear()
        assertFalse(channels.hasCurve("arm"))
        assertEquals(1f, channels.ikWeight("arm"))
    }

    @Test
    fun nonFiniteSamplesDoNotDiluteOtherClipsAndOnlyIkWeightsAreClamped() {
        val layer = layerFor(holder)
        layer.play("""{"bones":{"arm":{"ik_weight":"NaN"}},"curves":{"x":"Infinity","bad":"NaN"}}""")
        layer.play("""{"bones":{"arm":{"ik_weight":0.25},"leg":{"ik_weight":2}},"curves":{"x":-3}}""")
        sample()
        assertEquals(0.25f, channels.ikWeight("arm"))
        assertEquals(1f, channels.ikWeight("leg"))
        assertEquals(-3f, channels.curve("x"))
        assertFalse(channels.hasCurve("bad"))
    }
}
