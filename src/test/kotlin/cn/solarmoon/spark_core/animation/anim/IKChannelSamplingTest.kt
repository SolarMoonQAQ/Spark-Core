package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.Loop
import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import cn.solarmoon.spark_core.animation.anim.origin.OScalarTrack
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.pack.graph.SparkPackMetaInfo
import cn.solarmoon.spark_core.pack.graph.SparkPackage
import cn.solarmoon.spark_core.pack.modules.ModelModule
import com.google.gson.JsonParser
import com.mojang.serialization.Codec
import com.mojang.serialization.JsonOps
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.network.codec.StreamCodec
import net.minecraft.resources.ResourceLocation
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class IKChannelSamplingTest {
    private fun <T : Any> checkRoundTrip(value: T, codec: Codec<T>, stream: StreamCodec<FriendlyByteBuf, T>) {
        val encoded = codec.encodeStart(JsonOps.INSTANCE, value).result().orElseThrow()
        assertEquals(value, codec.parse(JsonOps.INSTANCE, encoded).result().orElseThrow())
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try {
            stream.encode(buffer, value)
            assertEquals(value, stream.decode(buffer))
            assertEquals(0, buffer.readableBytes())
        } finally {
            buffer.release()
        }
    }

    @Test
    fun modelImportPreservesDefaultAndExplicitWeightsThroughCoordinateConversion() {
        val id = ModelIndex("entity", ResourceLocation.fromNamespaceAndPath("spark_core_test", "ik_bones"))
        val pack = SparkPackage(SparkPackMetaInfo(id.location, "1.0", Component.empty(), Component.empty(),
            Component.empty(), emptyList()), mutableMapOf())
        val content = """
            {"minecraft:geometry":[{"description":{"texture_width":64,"texture_height":64},
             "bones":[{"name":"root"}, {"name":"arm","pivot":[16,0,0],"ik_weight":0.15},
                      {"name":"hand","parent":"arm","ik_weight":0}]}]}
        """.trimIndent().toByteArray()
        val previous = OModel.ORIGINS[id]
        try {
            ModelModule().read(id.location.namespace, listOf(id.type), "${id.location.path}.json",
                content, pack, isClientSide = false, fromServer = true)
            val model = OModel.ORIGINS.getValue(id)
            assertEquals(-1.0, model.bones.getValue("arm").pivot.x)
            assertEquals(1f, model.bones.getValue("root").ikWeight)
            assertEquals(0.15f, model.bones.getValue("arm").ikWeight)
            assertEquals(0f, model.bones.getValue("hand").ikWeight)
            checkRoundTrip(model, OModel.CODEC, OModel.STREAM_CODEC)
        } finally {
            if (previous == null) OModel.ORIGINS.remove(id) else OModel.ORIGINS[id] = previous
        }
        for (bad in listOf("-0.1", "1.01", "1e100")) {
            val json = JsonParser.parseString("""{"name":"arm","ik_weight":$bad}""")
            assertTrue(OBone.CODEC.parse(JsonOps.INSTANCE, json).error().isPresent, bad)
        }
    }

    @Test
    fun animationClockAndMultiKeyTracksRoundTripTogether() {
        for (clock in listOf("1.5", "\"q.anim_time + q.delta_time\"")) {
            val json = JsonParser.parseString("""
                {"animation_length":2,"anim_time_update":$clock,"bones":{
                  "arm":{"rotation":{"0":[0,0,0],"1.5":[1,2,3]}},
                  "head":{"position":{"0":{"pre":[1,2,3],"post":[2,3,4]}}}}}
            """)
            val value = OAnimation.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow()
            checkRoundTrip(value, OAnimation.CODEC, OAnimation.STREAM_CODEC)
            val encoded = OAnimation.CODEC.encodeStart(JsonOps.INSTANCE, value).getOrThrow().asJsonObject
            assertEquals(json.asJsonObject["anim_time_update"], encoded["anim_time_update"])
        }
    }

    @Test
    fun animationCodecsPreserveExpressionsSplitKeysAndLegacyTimelineTogether() {
        val json = JsonParser.parseString("""
            {"animation_length":1,"loop":true,
             "bones":{"body":{"ik_weight":0.15},"arm":{"ik_weight":{"0.8":"query.anim_time",
                      "0.2":{"pre":0.25,"post":0.75,"lerp_mode":"linear"}}},"empty":{}},
             "curves":{"plant":{"0":1,"0.2":0,"1":1},"other":"query.all_animations_finished"},
             "timeline":{"0.1":"variable.test = 1;"}}
        """)
        val animation = OAnimation.CODEC.parse(JsonOps.INSTANCE, json).result().orElseThrow()
        assertFalse(animation.hasTransform("arm"))
        assertTrue(animation.hasTransform("empty"))
        assertNull(animation.bones.getValue("empty").ikWeight)
        assertEquals(setOf("plant", "other"), animation.curves.keys)
        checkRoundTrip(animation, OAnimation.CODEC, OAnimation.STREAM_CODEC)
    }

    @Test
    fun numericTimeOrderSplitBoundaryAndLoopSeamMatchTheAnimationClock() {
        val json = JsonParser.parseString("""{"0.75":{"pre":4,"post":9},"0.25":{"pre":0,"post":2}}""")
        val track = OScalarTrack.CODEC.parse(JsonOps.INSTANCE, json).result().orElseThrow()
        val player = instance(StubAnimatable(), anim().copy(loop = Loop.TRUE, animationLength = 1f))
        for ((time, expected) in listOf(0f to 0f, 0.25f to 0f, 0.2505f to 0f, 0.5f to 3f, 0.75f to 4f,
            0.751f to 9f, 0.99f to 9f, 1f to 0f, 1.5f to 3f)) {
            player.time = time
            assertEquals(expected, track.sample(player), 1e-5f, "time=$time")
        }
    }

    @Test
    fun singleExpressionUsesCurrentInstanceAndIsEvaluatedOncePerStep() {
        val clip = OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(
            """{"curves":{"finished":{"0.4":"query.all_animations_finished"}}}"""
        )).result().orElseThrow()
        val holder = StubAnimatable()
        val layer = layerFor(holder)
        layer.addAnimation(instance(holder, clip))
        val channels = AnimScalars()
        holder.controllerAllAnimationsFinished = false
        channels.sample(listOf(layer))
        assertEquals(0f, channels.curve("finished", 4f))
        holder.controllerAllAnimationsFinished = true
        assertEquals(0f, channels.curve("finished", 5f))
        channels.sample(listOf(layer))
        assertEquals(1f, channels.curve("finished"))
    }

    @Test
    fun invalidScalarTrackFailsTheContainingAnimation() {
        for (bad in listOf(
            """{}""", """{"NaN":0}""", """{"Infinity":1}""", """{"time":0}""",
            """{"0.1":0,"0.100":1}""", """{"0":0,"-0":1}""",
            """{"0":{"post":0,"lerp_mode":"unknown"}}"""
        )) {
            for (json in listOf("""{"bones":{"arm":{"ik_weight":$bad}}}""", """{"curves":{"x":$bad}}""")) {
                assertTrue(OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(json)).error().isPresent, json)
            }
        }
    }
}
