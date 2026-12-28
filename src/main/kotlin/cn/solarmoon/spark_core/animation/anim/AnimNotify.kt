package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.Loop
import kotlin.math.floor

sealed class AnimNotify(val id: String) {

    abstract fun check(anim: AnimInstance)

    internal abstract fun seek(anim: AnimInstance)

    class Point(id: String, val time: Float) : AnimNotify(id) {
        private val handlers = mutableListOf<Point.(AnimInstance) -> Unit>()
        private var lastTime: Float = -1f

        fun onEnter(handler: Point.(AnimInstance) -> Unit) {
            handlers.add(handler)
        }

        private var cursor = 0f
        private var initial = true

        override fun seek(anim: AnimInstance) {
            cursor = anim.time
            lastTime = anim.typedTime
            initial = false
        }

        override fun check(anim: AnimInstance) {
            if (anim.hasTrackTimes) {
                checkSharedTime(anim)
                return
            }
            val t = anim.typedTime.toFloat()

            if (time == 0f && lastTime < 0f && t == 0f) {
                handlers.forEach { it(this, anim) }
            }

            if (lastTime >= 0f) {
                if (lastTime < time && t >= time) {
                    handlers.forEach { it(this, anim) }
                }
            }
            lastTime = t
        }

        /** 组时间仅作为轨道采样参数。通知只消费已提交的展开共享时间 (previous, now]。 */
        private fun checkSharedTime(anim: AnimInstance) {
            val now = anim.time
            if (!now.isFinite()) return
            val previous = cursor
            cursor = now
            val start = initial && time == 0f && previous == 0f && now >= 0f
            initial = false
            if (start) handlers.forEach { it(this, anim) }
            if (now <= previous) return
            val length = anim.origin.animationLength
            if (anim.origin.loop != Loop.TRUE || !(length > 0f)) {
                if (time > previous && time <= now) handlers.forEach { it(this, anim) }
                return
            }
            // 当展开时钟的最小分辨率已大于一个循环，无法辨认跨越的事件。
            if (time !in 0f..length || length < Math.ulp(now)) return
            val before = floor((previous.toDouble() - time) / length)
            val after = floor((now.toDouble() - time) / length)
            repeat((after - before).toInt()) { handlers.forEach { it(this, anim) } }
        }
    }

    class State(id: String, val start: Float, val end: Float) : AnimNotify(id) {
        private val beginHandlers = mutableListOf<State.(AnimInstance) -> Unit>()
        private val tickHandlers  = mutableListOf<State.(AnimInstance) -> Unit>()
        private val endHandlers   = mutableListOf<State.(AnimInstance) -> Unit>()
        internal var entered = false
        internal var exited = false
        fun onEnter(handler: State.(AnimInstance) -> Unit) {
            beginHandlers.add(handler)
        }
        fun onTick(handler: State.(AnimInstance) -> Unit) {
            tickHandlers.add(handler)
        }
        fun onExit(handler: State.(AnimInstance) -> Unit) {
            endHandlers.add(handler)
        }

        override fun seek(anim: AnimInstance) {
            entered = anim.typedTime in start..end
            exited = false
        }

        override fun check(anim: AnimInstance) {
            val t = anim.typedTime
            val inRange = t in start..end

            if (inRange) {
                if (!entered) {
                    entered = true
                    exited = false
                    beginHandlers.forEach { it(this, anim) }
                }
                tickHandlers.forEach { it(this, anim) }
            } else {
                if (entered && !exited) {
                    exited = true
                    endHandlers.forEach { it(this, anim) }
                }
                // 循环动画重置
                if (t < start) {
                    entered = false
                    exited = false
                }
            }
        }
    }

}
