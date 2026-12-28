package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TrackTimeTest {
    private val holder = StubAnimatable()
    private val layer = layerFor(holder)
    private val clip = OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("""
        {"animation_length":1,"loop":true,"bones":{
          "leg":{"position":{"0":[0,0,0],"1":[0,16,0]},
                 "rotation":[0,0,"90 * query.anim_time"],"scale":["1 + query.anim_time",1,1],
                 "ik_weight":"query.anim_time"},
          "other":{"ik_weight":{"0":0,"1":1}},
          "body":{"position":[0,"16 * query.anim_time",0]}
        },"curves":{"leg":"query.anim_time"}}
    """)).getOrThrow()

    @Test
    fun onePlaybackWithSeparateBoneTimesAndSharedCurves() {
        val anim = instance(holder, clip).also(layer::addAnimation)
        anim.time = 2.25f
        var events = 0
        anim.registerNotify(AnimNotify.Point("marker", 0.5f)).onEnter { events++ }
        val groups = mutableMapOf("leg" to 0, "other" to 1)
        val seconds = floatArrayOf(1.75f, -0.5f)
        anim.bindTrackTimes(groups, seconds)
        groups.clear()
        val scalars = AnimScalars()
        repeat(3) {
            scalars.sample(listOf(layer))
            val leg = layer.blendBone("leg")
            assertEquals(0.75, leg.position.y, 1e-6)
            assertEquals(Math.toRadians(67.5), leg.rotation.z, 1e-6)
            assertEquals(1.75, leg.scale.x, 1e-6)
            assertEquals(0.25, layer.blendBone("body").position.y, 1e-6)
            assertEquals(0.75f, scalars.ikWeight("leg"))
            assertEquals(0.5f, scalars.ikWeight("other"))
            assertEquals(0.25f, scalars.curve("leg"))
        }
        seconds[0] = Float.NaN
        assertEquals(0.25, layer.blendBone("leg").position.y, 1e-6)
        seconds[0] = 0f
        assertEquals(0.0, layer.blendBone("leg").position.y)
        assertEquals(0, events)
        assertEquals(2.25f, anim.time)
        assertEquals(1f, anim.currentWeight)
        assertThrows(IllegalArgumentException::class.java) { anim.bindTrackTimes(mapOf("leg" to 2), seconds) }
        anim.clearTrackTimes()
        assertEquals(0.25, layer.blendBone("leg").position.y, 1e-6)
        assertEquals(2.25 / anim.tps, layer.blendBone("body").position.y, 1e-6)
    }

    @Test
    fun onlyCommittedSharedTimeCrossesPointMarkers() {
        val anim = instance(holder, clip).also(layer::addAnimation)
        val seconds = floatArrayOf(7.9f)
        anim.bindTrackTimes(mapOf("leg" to 0), seconds)
        var zero = 0
        var mid = 0
        anim.registerNotify(AnimNotify.Point("zero", 0f)).onEnter { zero++ }
        anim.registerNotify(AnimNotify.Point("mid", 0.5f)).onEnter { mid++ }
        anim.tick()
        anim.tick()
        assertEquals(1, zero)
        anim.time = 2.5f
        anim.tick()
        assertEquals(3, zero)
        assertEquals(3, mid)
        seconds[0] = 100f
        layer.blendBone("leg")
        anim.tick()
        anim.seek(8.75f)
        anim.tick()
        assertEquals(3, mid)
        assertEquals(3, zero)
        anim.time = 9f
        anim.tick()
        assertEquals(4, zero)
        assertEquals(3, mid)
    }

    @Test
    fun fadingInstancesOwnIndependentMappingsAndCanUseIdenticalTimes() {
        val a = instance(holder, clip, 0.25f).also(layer::addAnimation)
        val b = instance(holder, clip, 0.75f).also(layer::addAnimation)
        a.time = 0.25f
        b.time = a.time
        val times = floatArrayOf(0.25f)
        val original = layer.blendBone("leg").position
        a.bindTrackTimes(mapOf("leg" to 0), times)
        b.bindTrackTimes(mapOf("leg" to 0), floatArrayOf(0.25f))
        assertEquals(original, layer.blendBone("leg").position)
        times[0] = 0.75f
        assertEquals(0.375, layer.blendBone("leg").position.y, 1e-6)
        assertEquals(0.25f, b.trackTime("leg"))
    }
}
