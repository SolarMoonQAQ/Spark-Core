package cn.solarmoon.spark_core.port

import cn.solarmoon.spark_core.gas.GameplayTag
import cn.solarmoon.spark_core.sound.SoundData
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundFadePayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundPayload
import cn.solarmoon.spark_core.sound.payload.SpreadingSoundStopPayload
import cn.solarmoon.spark_core.state_machine.graph.StateCondition
import cn.solarmoon.spark_core.state_machine.graph.StateMachineGraph
import cn.solarmoon.spark_core.state_machine.graph.StateNode
import cn.solarmoon.spark_core.state_machine.graph.StateTransition
import cn.solarmoon.spark_core.state_machine.graph.actions.DebugOutputAction
import cn.solarmoon.spark_core.state_machine.graph.conditions.HasTagCondition
import cn.solarmoon.spark_core.util.sound.WaveGenerators
import cn.solarmoon.spark_core.util.toDoubleArray
import cn.solarmoon.spark_core.util.toSoundData
import cn.solarmoon.spark_core.visual_effect.camera_shake.CameraShakePayload
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import io.netty.buffer.Unpooled
import net.minecraft.SharedConstants
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.Bootstrap
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID

class PortedModulesRoundTripTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrap() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @Test
    fun `CameraShakePayload encodes and decodes cleanly`() {
        val original = CameraShakePayload(15, 2.5f, 4.25f)
        val buf = FriendlyByteBuf(Unpooled.buffer())
        original.encode(buf)
        val decoded = CameraShakePayload.decode(buf)
        assertEquals(original, decoded)
        assertEquals(0, buf.readableBytes())
    }

    @Test
    fun `SpreadingSound payloads encode and decode cleanly`() {
        val id = UUID.randomUUID()
        val fixedSound = SoundEvent.createFixedRangeEvent(ResourceLocation("spark_core", "test_boom"), 96f)
        val play = SpreadingSoundPayload(
            id,
            fixedSound,
            SoundSource.BLOCKS,
            Vec3(12.5, 64.0, -33.25),
            Vec3(1.5, -0.5, 2.25),
            1.2f,
            0.85f,
            4,
            10,
            true
        )
        val buf = FriendlyByteBuf(Unpooled.buffer())
        play.encode(buf)
        val decodedPlay = SpreadingSoundPayload.decode(buf)
        assertEquals(id, decodedPlay.uuid())
        assertEquals(fixedSound.location, decodedPlay.soundEvent().location)
        assertEquals(96f, decodedPlay.soundEvent().getRange(1.0f), 1e-4f)
        assertEquals(SoundSource.BLOCKS, decodedPlay.soundSource())
        assertEquals(play.position(), decodedPlay.position())
        assertEquals(play.velocity(), decodedPlay.velocity())
        assertEquals(play.pitch(), decodedPlay.pitch(), 1e-5f)
        assertEquals(play.volume(), decodedPlay.volume(), 1e-5f)
        assertEquals(4, decodedPlay.fadeIn())
        assertEquals(10, decodedPlay.fadeOut())
        assertTrue(decodedPlay.loop())
        assertEquals(100f, decodedPlay.soundSpeed())
        assertEquals(0, buf.readableBytes())

        val fadeBuf = FriendlyByteBuf(Unpooled.buffer())
        SpreadingSoundFadePayload(id).encode(fadeBuf)
        assertEquals(id, SpreadingSoundFadePayload.decode(fadeBuf).uuid())

        val stopBuf = FriendlyByteBuf(Unpooled.buffer())
        SpreadingSoundStopPayload(id).encode(stopBuf)
        assertEquals(id, SpreadingSoundStopPayload.decode(stopBuf).uuid())
    }

    @Test
    fun `SoundData registry and wave generator round trip`() {
        SoundData.clearRegistry()
        val samples = WaveGenerators.sineWave(0.05, 440.0, 0.5)
        val data = samples.toSoundData()
        val loc = ResourceLocation("spark_core", "generated_sine_test")
        data.register(loc)

        val fetched = SoundData.getSound(loc)
        assertNotNull(fetched)
        val restored = fetched!!.toDoubleArray()
        assertEquals(samples.size, restored.size)
        SoundData.clearRegistry()
    }

    @Test
    fun `StateMachineGraph codec round trips built-in conditions and actions`() {
        val graph = StateMachineGraph(
            initialNode = StateNode(
                name = "idle",
                transitions = listOf(
                    StateTransition(
                        event = "move",
                        target = "run",
                        condition = StateCondition.All(
                            listOf(
                                StateCondition.True,
                                StateCondition.Reverse(HasTagCondition(GameplayTag("state.stunned")))
                            )
                        )
                    )
                ),
                onEntry = listOf(DebugOutputAction("enter idle"))
            ),
            nodes = listOf(StateNode(name = "run", transitions = emptyList()))
        )

        val encoded = StateMachineGraph.CODEC.encodeStart(JsonOps.INSTANCE, graph).result()
        assertTrue(encoded.isPresent, "StateMachineGraph should encode to JSON")
        val decoded = StateMachineGraph.CODEC.parse(JsonOps.INSTANCE, encoded.get()).result()
        assertTrue(decoded.isPresent, "StateMachineGraph should decode from JSON")
        assertEquals("idle", decoded.get().initialNode.name)
        assertEquals(1, decoded.get().nodes.size)
        assertEquals("run", decoded.get().nodes[0].name)
        assertEquals(1, decoded.get().initialNode.onEntry.size)
        assertTrue(decoded.get().initialNode.onEntry[0] is DebugOutputAction)
    }

    @Test
    fun `core shaders use Minecraft 1_20_1 three-argument fog_distance`() {
        val shaderPaths = listOf(
            "assets/spark_core/shaders/core/hclip.vsh",
            "assets/spark_core/shaders/core/static_distort.vsh",
            "assets/spark_core/shaders/core/distort.vsh"
        )
        val fogCallPattern = Regex("""fog_distance\(([^)]*)\)""")
        for (path in shaderPaths) {
            val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(path)) {
                "Missing shader resource: $path"
            }
            val source = stream.bufferedReader().use { it.readText() }
            for (match in fogCallPattern.findAll(source)) {
                val args = match.groupValues[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
                assertEquals(
                    3,
                    args.size,
                    "MC 1.20.1 fog.glsl requires 3-arg fog_distance(mat4, vec3, int), found '${match.value}' in $path"
                )
            }
        }
    }

    @Test
    fun `mixin config declares refmap for Forge 1_20_1 SRG runtime`() {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("spark_core.mixins.json")) {
            "Missing spark_core.mixins.json resource"
        }
        val config = stream.bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        assertEquals(
            "spark_core.refmap.json",
            config.get("refmap")?.asString,
            "Forge 1.20.1 production runs in SRG naming domain and requires refmap in spark_core.mixins.json"
        )
    }
}
