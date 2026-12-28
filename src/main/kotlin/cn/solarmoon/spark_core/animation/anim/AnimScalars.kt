package cn.solarmoon.spark_core.animation.anim

import cn.solarmoon.spark_core.animation.anim.origin.OScalarTrack
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * 单个动画体、本次物理子步的标量采样。按动画层顺序覆盖，包括变换为 ADDITIVE 的层。
 * 表达式只在 [sample] 求值，调用方可重复读取并给出不同的底值。仅在物理线程使用。
 */
class AnimScalars {
    private val weights = hashMapOf<String, Channel>()
    private val curves = hashMapOf<String, Channel>()
    private val active = ArrayList<Channel>()
    private val pending = ArrayList<Channel>()

    fun hasIkWeight(name: String): Boolean = weights[name]?.active == true

    /** [defaultValue] 通常为该骨骼的模型默认权重。 */
    @JvmOverloads
    fun ikWeight(name: String, defaultValue: Float = 1f): Float {
        require(defaultValue.isFinite())
        val base = defaultValue.coerceIn(0f, 1f)
        return weights[name]?.read(base)?.coerceIn(0f, 1f) ?: base
    }

    fun hasCurve(name: String): Boolean = curves[name]?.active == true

    @JvmOverloads
    fun curve(name: String, defaultValue: Float = 0f): Float {
        require(defaultValue.isFinite())
        return curves[name]?.read(defaultValue) ?: defaultValue
    }

    /** 资源换代或停用时释放通道名。 */
    internal fun clear() {
        weights.clear()
        curves.clear()
        active.clear()
        pending.clear()
    }

    internal fun sample(layers: Iterable<AnimLayer>) {
        for (i in active.indices) active[i].reset()
        active.clear()
        for (layer in layers) {
            for (anim in layer.animations) {
                val w = anim.currentWeight
                if (w <= 0f || !w.isFinite()) continue
                for ((name, track) in anim.origin.ikTracks) accumulate(weights, name, track, anim, w)
                for ((name, track) in anim.origin.curves) accumulate(curves, name, track, anim, w)
            }
            for (i in pending.indices) pending[i].finishLayer()
            pending.clear()
        }
    }

    private fun accumulate(
        channels: MutableMap<String, Channel>, name: String, track: OScalarTrack, anim: AnimInstance, weight: Float
    ) {
        val time = if (channels === weights) anim.trackTime(name) else anim.sharedSampleTime
        val sample = track.sample(anim, time)
        if (!sample.isFinite()) {
            warnInvalid(name, time)
            return
        }
        val channel = channels.getOrPut(name) { Channel() }
        if (!channel.active) {
            channel.active = true
            active.add(channel)
        }
        if (channel.sum == 0.0) pending.add(channel)
        channel.sum += weight
        channel.weighted += weight.toDouble() * if (channels === weights) sample.coerceIn(0f, 1f) else sample
    }

    /** 每层都是对下层值的仿射变换，合并后保留底值系数，方便以任意底值查询。 */
    private class Channel {
        var active = false
        var sum = 0.0
        var weighted = 0.0
        private var factor = 1.0
        private var offset = 0.0

        fun finishLayer() {
            val remaining = 1.0 - sum.coerceAtMost(1.0)
            factor *= remaining
            offset = offset * remaining + weighted / sum.coerceAtLeast(1.0)
            sum = 0.0
            weighted = 0.0
        }

        fun reset() {
            active = false
            factor = 1.0
            offset = 0.0
        }

        fun read(base: Float): Float = (base * factor + offset).toFloat()
    }

    private companion object {
        val nextWarning = AtomicLong(Long.MIN_VALUE)

        fun warnInvalid(name: String, time: Float) {
            val now = System.nanoTime()
            val next = nextWarning.get()
            if (now >= next && nextWarning.compareAndSet(next, now + 5_000_000_000L)) {
                LoggerFactory.getLogger(AnimScalars::class.java).warn("忽略非有限动画标量 {}，采样时刻 {} s", name, time)
            }
        }
    }
}
