package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.anim.origin.OAnimation
import cn.solarmoon.spark_core.molang.SparkMolangContext
import cn.solarmoon.spark_core.molang.runtime.binding.QueryBinding
import com.google.gson.JsonParser
import com.mojang.serialization.JsonOps
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AnimationClockTest {
    class ClockContext : SparkMolangContext<IAnimatable<*>>() {
        var input = 0.0
        var reads = 0

        @QueryBinding("clock_input")
        fun clockInput(): Double {
            reads++
            return input
        }
    }

    private val context = ClockContext()
    private var contextRequests = 0
    private val holder = object : IAnimatable<Unit> by StubAnimatable() {
        override fun getMolangContext(): SparkMolangContext<*> {
            contextRequests++
            return context
        }
    }
    private val controller = holder.animController

    private fun play(source: String = """{"loop":true,"animation_length":2}""", layer: Int = AnimGroups.POSTURE): AnimInstance {
        val clip = OAnimation.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(source)).getOrThrow()
        return AnimInstance(holder, clip).apply {
            group = layer
            inTransitionTime = 0f
            enter()
            physTick()
        }
    }

    @Test
    fun ordinaryClockAndMolangBothMeasureSeconds() {
        val a = play("""{"loop":true,"animation_length":2,
            "bones":{"x":{"position":[0,"16 * query.anim_time",0]}}}""")
        repeat(a.tps) { controller.physTick() }
        assertEquals(1f, a.time, 1e-5f)
        assertEquals(1.0, controller.blendBone("x").position.y, 1e-5)
        a.seek(2.25f)
        assertEquals(.25f, a.trackTime("x"))
        assertEquals(2.25, controller.blendBone("x").position.y, 1e-6)
    }

    @Test
    fun temporarySpeedLastsExactlyTheRequestedNumberOfPhysicsSteps() {
        val a = play()
        a.speed = 2f
        controller.changeSpeed(2, .25f)
        controller.physTick()
        assertEquals(.5f / a.tps, a.time, 1e-6f)
        assertEquals(.75f / a.tps / a.maxLength, a.getProgress(.5f), 1e-6f)
        controller.physTick()
        assertEquals(1f / a.tps, a.time, 1e-6f)
        assertEquals(0, controller.speedChangeTime)
        assertEquals(1f, controller.overallSpeed)
        controller.physTick()
        assertEquals(3f / a.tps, a.time, 1e-6f)
        controller.changeSpeed(0, 5f)
        controller.physTick()
        assertEquals(5f / a.tps, a.time, 1e-6f)
        controller.changeSpeed(1, 0f)
        controller.physTick()
        assertEquals(5f / a.tps, a.time, 1e-6f)
        controller.physTick()
        assertEquals(7f / a.tps, a.time, 1e-6f)
    }

    @Test
    fun aSpeedChangeDuringPlaybackStartsOnTheNextWholeStep() {
        val first = play("""{"animation_length":1}""")
        first.seek(1f)
        first.onEvent<AnimEvent.Completed> { controller.changeSpeed(1, .25f) }
        val other = play(layer = AnimGroups.ACTION)
        controller.physTick()
        assertEquals(1f / other.tps, other.time, 1e-6f)
        assertEquals(1, controller.speedChangeTime)
        controller.physTick()
        assertEquals(1.25f / other.tps, other.time, 1e-6f)
        assertEquals(1f, controller.overallSpeed)
    }

    @Test
    fun holdClocksAgreeAtTheEndAndCanRunBackward() {
        val normal = play("""{"loop":"hold_on_last_frame","animation_length":1}""")
        val explicit = play("""{"loop":"hold_on_last_frame","animation_length":1,
            "anim_time_update":"q.anim_time + q.delta_time"}""")
        for (a in listOf(normal, explicit)) a.seek(.999f)
        repeat(3) { controller.physTick() }
        for (a in listOf(normal, explicit)) assertEquals(1f, a.time)
        controller.changeSpeed(1, -2f)
        controller.physTick()
        for (a in listOf(normal, explicit)) assertEquals(1f - 2f / a.tps, a.time, 1e-6f)
    }

    @Test
    fun progressIsFiniteAndDoesNotAdvanceWhileFrozenOrExternallyDriven() {
        val a = play()
        a.speed = 0f
        a.paused = true
        assertEquals(0f, a.getProgress(.5f))
        a.seek(.75f)
        assertEquals(.375f, a.getProgress(.5f))
        a.paused = false
        a.speed = 1f
        a.selfDriving = true
        controller.physTick()
        assertEquals(.375f, a.getProgress(.5f))
        a.maxLength = 0f
        assertEquals(0f, a.getProgress())
    }

    @Test
    fun defaultAndLiteralClocksDoNotRequestMolangContexts() {
        val normal = play()
        val fixed = play("""{"animation_length":2,"loop":true,"anim_time_update":"1.5"}""")
        val zero = play("""{"animation_length":2,"loop":true,"anim_time_update":0}""")
        repeat(4) { controller.physTick() }
        assertEquals(4f / normal.tps, normal.time, 1e-6f)
        assertEquals(1.5f, fixed.time)
        assertEquals(0f, zero.time)
        assertEquals(0, contextRequests)
    }

    @Test
    fun explicitDefaultMatchesOrdinaryPlaybackAndSharesNoTimeBetweenInstances() {
        val normal = play()
        val explicit = play("""{"animation_length":2,"loop":true,"anim_time_update":"query.anim_time + query.delta_time"}""")
        val double = play("""{"animation_length":2,"loop":true,"anim_time_update":"q.anim_time + 2 * q.delta_time"}""")
        normal.speed = 2f
        explicit.speed = 2f
        double.speed = 3f
        controller.changeSpeed(2, .25f)
        repeat(6) {
            controller.physTick()
            assertEquals(normal.time, explicit.time, 1e-6f)
            assertEquals(normal.time * 3f, double.time, 1e-6f)
        }
        assertEquals(0.0, context.queryAnimTime())
        assertEquals(0.0, context.queryDeltaTime())
    }

    @Test
    fun onceFinishesAfterSamplingTheEndAndRespectsExternalControl() {
        val a = play("""{"animation_length":1,"anim_time_update":"q.clock_input"}""")
        a.selfDriving = true
        a.seek(1f)
        controller.physTick()
        assertEquals(AnimState.WORK, a.state)
        a.seek(0f)
        a.selfDriving = false
        context.input = 1.0
        controller.physTick()
        assertEquals(1f, a.trackTime("arm"))
        assertEquals(AnimState.WORK, a.state)
        controller.physTick()
        assertEquals(AnimState.EXIT, a.state)
    }

    @Test
    fun poseSeeksOnEntryAndCanLeaveEndFrameWithOneEvaluationPerStep() {
        context.input = 1.5
        val a = play("""{"animation_length":2,"loop":"hold_on_last_frame","anim_time_update":"q.clock_input",
            "bones":{"arm":{"position":{"0":[0,0,0],"2":[0,32,0]},"ik_weight":"query.anim_time / 2"},
                     "head":{"position":[0,"16 * q.anim_time",0]}},"curves":{"sample":"q.anim_time"}}""")
        assertEquals(1.5f, a.time)
        a.speed = 2f
        controller.changeSpeed(4, .25f)
        val values = listOf(2.0, 2.0, 1.5, .25, 0.0, 1.0)
        for (value in values) {
            context.input = value
            controller.physTick()
            assertEquals(value, a.time.toDouble(), 1e-6)
            assertEquals(value, a.getProgress(.5f) * 2.0, 1e-6)
            repeat(2) {
                assertEquals(value, controller.blendBone("arm").position.y, 1e-6)
                assertEquals(value, controller.blendBone("head").position.y, 1e-6)
                assertEquals(value, controller.scalars.ikWeight("arm") * 2.0, 1e-6)
                assertEquals(value, controller.scalars.curve("sample").toDouble(), 1e-6)
            }
        }
        assertEquals(1 + values.size, context.reads)
        context.input = 1.75
        a.paused = true
        controller.physTick()
        a.paused = false
        a.speed = 0f
        a.time = .75f
        controller.physTick()
        assertEquals(.75f, a.time)
        a.speed = 1f
        controller.changeSpeed(1, 0f)
        controller.physTick()
        assertEquals(.75f, a.time)
        a.selfDriving = true
        a.seek(.5f)
        controller.physTick()
        assertEquals(.5f, a.time)
        assertEquals(1 + values.size, context.reads)
        a.selfDriving = false
        controller.physTick()
        assertEquals(1.75f, a.time)
        context.input = Double.NaN
        controller.physTick()
        assertEquals(1.75f, a.time)
    }

    @Test
    fun pointEventsCountForwardLoopsAndIgnoreReversePlaybackForBothClocks() {
        val normal = play("""{"animation_length":1,"loop":true}""")
        val explicit = play("""{"animation_length":1,"loop":true,"anim_time_update":"q.anim_time + q.delta_time"}""")
        val counts = IntArray(2)
        for ((index, a) in listOf(normal, explicit).withIndex()) {
            a.registerNotify(AnimNotify.Point("mark", .5f)).onEnter { counts[index]++ }
            a.tick()
            a.speed = 2.75f * a.tps
        }
        controller.physTick()
        normal.tick()
        explicit.tick()
        assertArrayEquals(intArrayOf(3, 3), counts)
        controller.changeSpeed(1, -1f)
        controller.physTick()
        normal.tick()
        explicit.tick()
        assertArrayEquals(intArrayOf(3, 3), counts)
    }

    @Test
    fun reverseLoopUsesPositiveSampleTimeAndNotifiesFollowCommittedTime() {
        val a = play("""{"animation_length":1,"loop":true,"anim_time_update":"q.clock_input"}""")
        var events = 0
        a.registerNotify(AnimNotify.Point("mark", .5f)).onEnter { events++ }
        a.tick()
        fun move(value: Double) {
            context.input = value
            controller.physTick()
            a.tick()
        }
        move(1.75)
        assertEquals(2, events)
        move(1.75)
        move(-.25)
        assertEquals(2, events)
        assertEquals(.75f, a.trackTime("arm"))
        move(.5)
        assertEquals(3, events)
        a.seek(4f)
        a.tick()
        assertEquals(3, events)
    }
}
