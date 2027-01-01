package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import cn.solarmoon.spark_core.animation.anim.origin.OAnimationSet
import cn.solarmoon.spark_core.animation.state.MultiAnimStateMachine
import cn.solarmoon.spark_core.animation.state.origin.OAnimStateMachine
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import org.joml.Quaterniond
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DynamicBlendTest {
    private val holder = StubAnimatable()
    private val controller = holder.animController

    private fun clip(data: String): OAnimation =
        OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(data)).getOrThrow()

    private fun play(clip: OAnimation, group: Int, weight: Float = 1f, fade: Float = 0f): AnimInstance =
        AnimInstance(holder, clip).also {
            it.inTransitionTime = fade
            it.outTransitionTime = .1f
            it.group = group
            it.weight = weight
            it.enter()
        }

    @Test
    fun stateWeightsFollowSampleTimeEvenBeforeGameTickAndFreezeOnExit() {
        val graph = OAnimStateMachine.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("""
            {"states":{"hip":{"animations":[{"front":"1 - q.anim_time"},{"side":"q.anim_time"}]}}}
        """)).getOrThrow().toStateMachineGraph { null }
        val front = clip("""{"loop":true,"animation_length":2,"bones":{"arm":{"rotation":[0,0,0],"ik_weight":1}}}""")
        val side = clip("""{"loop":true,"animation_length":2,"bones":{"arm":{"rotation":[0,-60,0],"ik_weight":0}}}""")
        val machine = MultiAnimStateMachine(graph, listOf(holder), { holder.getMolangContext() },
            fallbackAnimations = OAnimationSet(linkedMapOf("front" to front, "side" to side)))
        machine.start()
        val active = machine.activeAnimInstances.toList()
        assertEquals(2, active.size)
        for (t in listOf(.75f, .25f, 0f, 1f, .5f)) {
            for (a in active) {
                a.selfDriving = true
                a.seek(t)
                a.outTransitionTime = .1f
            }
            controller.physTick()
            assertEquals(Math.toRadians(t * 60.0), controller.blendBone("arm").rotation.y, 1e-5)
            assertEquals(1f - t, controller.scalars.ikWeight("arm"), 1e-5f)
        }
        var ticks = 0
        active[0].onEvent<AnimEvent.Tick> { ticks++ }
        machine.stop()
        for (a in active) a.seek(0f)
        controller.physTick()
        active[0].tick()
        assertEquals(1, ticks)
        assertEquals(Math.toRadians(30.0), controller.blendBone("arm").rotation.y, 1e-5)
        repeat(6) { controller.physTick() }
        assertFalse(controller.isPlayingAnim)
    }

    @Test
    fun twoPitchTimelinesBlendByYawAndReceiveLocalRecoilInTheSameStep() {
        val graph = OAnimStateMachine.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("""
            {"states":{"hip":{"animations":[{"front":"1 - v.side_weight"},{"side":"v.side_weight"}]}}}
        """)).getOrThrow().toStateMachineGraph { null }
        fun aim(yaw: Int, pitch: Int) = clip("""
            {"animation_length":2,"loop":"hold_on_last_frame","anim_time_update":"v.pitch_time",
             "bones":{"arm":{"rotation":{"0":[0,${-yaw},0],"2":[${-pitch},${-yaw},0]}}}}
        """)
        val machine = MultiAnimStateMachine(graph, listOf(holder), { holder.getMolangContext() },
            fallbackAnimations = OAnimationSet(linkedMapOf("front" to aim(0, 40), "side" to aim(120, 20))))
        machine.start()
        play(clip("""{"loop":true,"bones":{"arm":{"rotation":[-12,0,0]}}}"""), AnimGroups.ACTION, .25f)
        layerFor(holder, AnimGroups.ACTION).blendMode = BlendMode.ADDITIVE
        for ((t, w) in listOf(2.0 to .75, 1.0 to .5, .5 to 0.0, 2.0 to 1.0)) {
            holder.variables["pitch_time"] = t
            holder.variables["side_weight"] = w
            controller.physTick()
            for (a in machine.activeAnimInstances) {
                assertEquals(t, a.time.toDouble(), 1e-6)
                val fraction = if (a === machine.activeAnimInstances.first()) 1 - w else w
                assertEquals(fraction, a.currentWeight.toDouble(), 1e-6)
            }
            val angles = controller.blendBone("arm").rotation
            // 从单位四元数依次施加各轴旋转，独立校验层内 ZYX 合成。
            val expected = Quaterniond().rotateX(Math.toRadians(20 * t))
                .slerp(Quaterniond().rotationY(Math.toRadians(120.0)).rotateX(Math.toRadians(10 * t)), w)
                .rotateX(Math.toRadians(3.0))
            val actual = Quaterniond().rotationZYX(angles.z, angles.y, angles.x)
            assertEquals(1.0, kotlin.math.abs(actual.dot(expected)), 1e-6, "time=$t side=$w angles=$angles")
        }
    }

    @Test
    fun exactSideAimPreservesPitchAtTheEulerSingularity() {
        play(clip("""{"loop":true,"bones":{"arm":{"rotation":[-30,-90,0]}}}"""), AnimGroups.POSTURE)
        controller.physTick()
        val r = controller.blendBone("arm").rotation
        val expected = Quaterniond().rotationY(Math.PI * .5).rotateX(Math.toRadians(30.0))
        assertEquals(1.0, kotlin.math.abs(Quaterniond().rotationZYX(r.z, r.y, r.x).dot(expected)), 1e-6, "angles=$r")
    }

    @Test
    fun workWeightChangesAndAnInterruptedFadeNeverJumpsToFullWeight() {
        val data = clip("""{"loop":true,"bones":{"arm":{"position":[0,16,0]}}}""")
        val a = play(data, 1)
        controller.physTick()
        a.weight = .4f
        controller.physTick()
        assertEquals(.4, controller.blendBone("arm").position.y, 1e-5)
        a.weight = 0f
        controller.physTick()
        assertEquals(0.0, controller.blendBone("arm").position.y)
        val b = play(data, 2, .5f, .1f)
        repeat(3) { controller.physTick() }
        val partial = b.currentWeight
        assertTrue(partial > 0f && partial < .5f)
        b.exit()
        b.weight = 1f
        controller.physTick()
        assertEquals(partial, b.currentWeight, 1e-6f)
        controller.physTick()
        assertTrue(b.currentWeight in 0f..<partial)
    }

    @Test
    fun additiveTranslationRotationAndScaleUseOneLayerWeight() {
        val base = clip("""{"loop":true,"bones":{"arm":{"rotation":[0,-15,0],"position":[0,32,0],"scale":2}}}""")
        val recoil = clip("""{"loop":true,"bones":{"arm":{"rotation":[0,-20,0],"position":[0,64,0],"scale":3}}}""")
        play(base, 1)
        val shot = play(recoil, 2, .25f)
        layerFor(holder, 2).blendMode = BlendMode.ADDITIVE
        for (w in listOf(.25f, 0f, .5f, 1f)) {
            shot.weight = w
            controller.physTick()
            val pose = controller.blendBone("arm")
            assertEquals(2.0 + 4 * w, pose.position.y, 1e-6)
            assertEquals(Math.toRadians(15.0 + 20 * w), pose.rotation.y, 1e-5)
            assertEquals(2.0 * (1 + 2 * w), pose.scale.x, 1e-6)
        }
    }
}
