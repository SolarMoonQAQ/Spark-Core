package cn.solarmoon.spark_core.js.molang

import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.anim.AnimInstance
import cn.solarmoon.spark_core.animation.anim.origin.AnimIndex
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.molang.MolangContextRegistry
import cn.solarmoon.spark_core.molang.SparkMolangContext
import com.mojang.datafixers.util.Either
import com.mojang.serialization.Codec
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.resources.ResourceLocation
import java.util.concurrent.ConcurrentHashMap

@JvmInline
value class JSMolangValue(val value: String) {

    override fun toString() = value

    companion object {
        val CODEC: Codec<JSMolangValue> = Codec.either(Codec.STRING, Codec.FLOAT).xmap(
            { either -> either.map({ JSMolangValue(it) }, { JSMolangValue(it.toString()) }) },
            { str ->
                str.toString().toFloatOrNull()?.let { Either.right(it) } ?: Either.left(str.toString())
            }
        )

        val STREAM_CODEC = ByteBufCodecs.BYTE_ARRAY.map({ JSMolangValue(it.decodeToString()) }, { it.value.encodeToByteArray() })
    }

}

// ========== 缓存与工具 ==========

/** 空 AnimIndex，用于在无动画的情况下解析Molang表达式 */
private val animIndex = AnimIndex(ModelIndex("entity", ResourceLocation.withDefaultNamespace("empty")), "empty")


/** 数值常量直接复用。动态表达式仅缓存分类，每次仍在当前上下文求值。 */
private object MolangConstantCache {
    private val dynamic = Any()
    private val cache = ConcurrentHashMap<String, Any>()

    // 命中时直接查表，避免每次求值都为 computeIfAbsent 分配函数适配器。
    operator fun get(expr: String): Double? =
        (cache[expr] ?: cache.computeIfAbsent(expr) { it.toDoubleOrNull() ?: dynamic }) as? Double
}

/** 同一动画体可复用上下文。实例时钟只在本次求值内可见，包含嵌套调用。 */
@Suppress("UNCHECKED_CAST")
private inline fun <T> AnimInstance.withAnimContext(
    sampleTime: Float = sharedSampleTime, evaluate: (SparkMolangContext<*>) -> T
): T {
    val ctx = holder.getMolangContext() as SparkMolangContext<IAnimatable<*>>
    val previous = ctx.timeS
    val previousDelta = ctx.queryDeltaTime()
    ctx.reset(holder, expressionTime(sampleTime), deltaSeconds.toDouble())
    return try {
        evaluate(ctx)
    } finally {
        ctx.prepareEvaluation(previous, previousDelta)
    }
}

/** 从 IAnimatable 获取上下文 */
private fun IAnimatable<*>.toSparkContext(): SparkMolangContext<*> {
    return getMolangContext()
}

// ========== 求值扩展函数 ==========

// 返回 Double 的扩展函数
@JvmName("evalAsDouble")
fun JSMolangValue.evalAsDouble(anim: AnimInstance): Double = evalAsDouble(anim, anim.sharedSampleTime)

internal fun JSMolangValue.evalAsDouble(anim: AnimInstance, sampleTime: Float): Double {
    MolangConstantCache[value]?.let { return it }
    return anim.withAnimContext(sampleTime) { ctx -> MolangContextRegistry.compile(value, ctx).evaluate(ctx) }
}

@JvmName("evalAsDouble")
fun JSMolangValue.evalAsDouble(animatable: IAnimatable<*>): Double {
    MolangConstantCache[value]?.let { return it }
    val ctx = animatable.toSparkContext()
    return MolangContextRegistry.compile(value, ctx).evaluate(ctx)
}

// 返回 Boolean 的扩展函数
@JvmName("evalAsBoolean")
fun JSMolangValue.evalAsBoolean(anim: AnimInstance): Boolean {
    MolangConstantCache[value]?.let { return it > 0.0 }
    return evalAsDouble(anim) > 0.0
}

@JvmName("evalAsBoolean")
fun JSMolangValue.evalAsBoolean(animatable: IAnimatable<*>): Boolean {
    MolangConstantCache[value]?.let { return it > 0.0 }
    return evalAsDouble(animatable) > 0.0
}

// 接受 MolangContext 直接求值（绕过 IAnimatable / AnimInstance，用于 MultiAnimStateMachine 等场景）

@JvmName("evalAsDouble")
fun JSMolangValue.evalAsDouble(ctx: SparkMolangContext<*>): Double {
    MolangConstantCache[value]?.let { return it }
    return MolangContextRegistry.compile(value, ctx).evaluate(ctx)
}

@JvmName("evalAsBoolean")
fun JSMolangValue.evalAsBoolean(ctx: SparkMolangContext<*>): Boolean {
    MolangConstantCache[value]?.let { return it > 0.0 }
    return evalAsDouble(ctx) > 0.0
}

// 返回 String 的扩展函数 — 通过 StringExpression 通道支持字符串值
@JvmName("evalAsString")
fun JSMolangValue.evalAsString(anim: AnimInstance): String {
    MolangConstantCache[value]?.let { return it.toString() }
    return anim.withAnimContext { ctx -> MolangContextRegistry.compileString(value, ctx).evaluate(ctx) }
}

@JvmName("evalAsString")
fun JSMolangValue.evalAsString(animatable: IAnimatable<*>): String {
    MolangConstantCache[value]?.let { return it.toString() }
    val ctx = animatable.toSparkContext()
    return MolangContextRegistry.compileString(value, ctx).evaluate(ctx)
}

@JvmName("eval")
/**
 * 通用方法：返回多态对象（String / Double）。
 * 走 StringExpression 通道，数值字符串解析回 Double。
 */
fun JSMolangValue.evalAsObject(anim: AnimInstance): Any? {
    return anim.withAnimContext { ctx -> MolangContextRegistry.evalAsObject(value, ctx) }
}

@JvmName("eval")
/**
 * 通用方法：返回多态对象（String / Double）。
 */
fun JSMolangValue.evalAsObject(animatable: IAnimatable<*>): Any {
    val ctx = animatable.toSparkContext()
    return MolangContextRegistry.evalAsObject(value, ctx)
}
