package cn.solarmoon.spark_core.animation.skeleton.ik

import org.joml.Vector3f
import org.joml.Vector3fc

/**
 * 可跨实例共享的末端约束。A 是骨架挂点，B 是每步提交的目标参考系。
 * 在 B 中测量 A。长度沿用骨架单位，角度为弧度。省略的关系完全自由。
 * 用 [builder] 在初始化时构造。组内等权，[Builder.then] 后的组让位于前组。
 */
class IKConstraints private constructor(internal val groups: Array<Array<Relation>>) {
    enum class Axis { X, Y, Z }
    enum class Plane { XY, XZ, YZ }
    internal enum class Kind { LINE, RADIUS, ANGLE, TWIST, ROTATION, SUPPORT }

    internal class Relation(
        val kind: Kind, val mask: Int, val lo: Float, val hi: Float,
        val a: Vector3fc? = null, val b: Vector3fc? = null, val points: Array<Vector3f>? = null
    ) {
        val angular = kind == Kind.ANGLE || kind == Kind.TWIST || kind == Kind.ROTATION
        val point = kind == Kind.RADIUS && mask == 7 && hi == 0f
        val rotation = kind == Kind.ROTATION && hi == 0f
    }
    val groupCount = groups.size
    internal val position = groups.any { group -> group.any { !it.angular } }
    internal val orientation = groups.any { group -> group.any { it.angular || it.kind == Kind.SUPPORT } }
    internal val simple = groupCount == 1 && groups[0].all { it.point || it.rotation }
    internal val hasPoint = groups[0].any { it.point }

    // 只有目标参考系本身满足各组等式时，才可以用完整位姿引导搜索。
    // 若尚有自由转动，先解原任务，避免把参考系中任意选取的朝向变成隐藏的约束。
    internal enum class PoseSeed { NONE, INITIAL, RETRY }
    internal val poseSeed = classifyPoseSeed()
    // 没有唯一完整位姿引导时，允许沿总残差下降的中间姿态继续求解。
    internal val searchByResidual = groupCount > 1 && poseSeed != PoseSeed.INITIAL

    private fun classifyPoseSeed(): PoseSeed {
        if (simple || !position || !orientation) return PoseSeed.NONE
        var locked = 0
        var aligned = 0
        var twisted = 0
        var full = false
        for (group in groups) for (r in group) {
            if (r.lo != 0f || r.hi != 0f) return PoseSeed.NONE
            when (r.kind) {
                Kind.LINE, Kind.RADIUS -> locked = locked or r.mask
                Kind.SUPPORT -> if (kotlin.math.abs(r.points!!.minOf { it[r.mask.countTrailingZeroBits()] }) < EPS)
                    locked = locked or r.mask else return PoseSeed.NONE
                Kind.ROTATION -> full = true
                Kind.ANGLE -> {
                    if (r.a != r.b) return PoseSeed.NONE
                    for (i in 0..2) if (kotlin.math.abs(r.a!![i]) == 1f) aligned = aligned or (1 shl i)
                }
                Kind.TWIST -> twisted = twisted or r.mask
            }
        }
        if (locked != 7) return PoseSeed.NONE
        return if (full || (aligned and twisted) != 0) PoseSeed.INITIAL else PoseSeed.RETRY
    }

    internal val lever = groups.maxOf { group -> group.maxOf { r -> r.points?.maxOf { it.length() } ?: 0f } }
    internal val capacity = maxOf(6, groups.sumOf { group -> group.sumOf { maxOf(3, it.points?.size ?: 0) } })

    companion object {
        @JvmStatic fun builder() = Builder()
        internal val POSITION = builder().position().build()
        internal val ROTATION = builder().rotation().build()
        internal val POSE = builder().position().rotation().build()
    }

    class Builder internal constructor() {
        // 规范顺序和去重只发生在构建期。
        private val groups = arrayListOf(sortedMapOf<String, Relation>())
        private fun add(r: Relation): Builder {
            val key = buildString {
                append(r.kind).append('/').append(r.mask).append('/').append(r.lo).append('/').append(r.hi)
                fun vector(v: Vector3fc) { append('/').append(v.x()).append('/').append(v.y()).append('/').append(v.z()) }
                r.a?.let { vector(it) }
                r.b?.let { vector(it) }
                r.points?.forEach { vector(it) }
            }
            groups.last()[key] = r
            return this
        }
        private fun unit(axis: Axis) = Vector3f().setComponent(axis.ordinal, 1f)
        private fun normalized(v: Vector3fc): Vector3fc {
            require(v.isFinite && v.lengthSquared().isFinite() && v.lengthSquared() > 0f)
            return Vector3f(v).normalize()
        }
        private fun bounds(lo: Float, hi: Float) {
            require(lo <= hi && lo < Float.POSITIVE_INFINITY && hi > Float.NEGATIVE_INFINITY) { "Invalid bounds [$lo, $hi]" }
        }
        /** 开始较低优先级。已满足的高组保留整个允许域。 */
        fun then(): Builder {
            require(groups.last().isNotEmpty()) { "Empty priority group" }
            groups.add(sortedMapOf())
            return this
        }
        fun build(): IKConstraints {
            require(groups.last().isNotEmpty()) { "Empty priority group" }
            return IKConstraints(Array(groups.size) { groups[it].values.toTypedArray() })
        }
        fun position() = distance(0f, 0f)
        fun lock(axis: Axis) = distance(axis, 0f, 0f)
        /** 单轴距离有正负，可给单侧无穷边界。 */
        fun distance(axis: Axis, lo: Float, hi: Float): Builder {
            bounds(lo, hi)
            return add(Relation(Kind.LINE, 1 shl axis.ordinal, lo, hi))
        }
        /** 投影后的半径，与第三轴的距离无关。 */
        fun distance(plane: Plane, lo: Float, hi: Float) = radius(when (plane) {
            Plane.XY -> 3
            Plane.XZ -> 5
            Plane.YZ -> 6
        }, lo, hi)
        fun distance(lo: Float, hi: Float) = radius(7, lo, hi)
        private fun radius(mask: Int, lo: Float, hi: Float): Builder {
            bounds(lo, hi)
            require(lo >= 0f)
            return add(Relation(Kind.RADIUS, mask, lo, hi))
        }
        fun align(a: Axis, b: Axis) = angle(a, b, 0f)
        fun align(a: Vector3fc, b: Vector3fc) = angle(a, b, 0f)
        fun angle(a: Axis, b: Axis, value: Float) = angle(a, b, value, value)
        fun angle(a: Axis, b: Axis, lo: Float, hi: Float) = angle(unit(a), unit(b), lo, hi)
        fun angle(a: Vector3fc, b: Vector3fc, value: Float) = angle(a, b, value, value)
        /** a 为挂点局部方向，b 为目标系方向。两向量在这里复制并归一化。 */
        fun angle(a: Vector3fc, b: Vector3fc, lo: Float, hi: Float): Builder {
            require(lo >= 0f && lo <= hi && hi <= PI_F)
            return add(Relation(Kind.ANGLE, 0, lo, hi, normalized(a), normalized(b)))
        }
        /** 绕目标轴的有符号 twist。lo > hi 表示跨过 ±π。 */
        fun twist(axis: Axis, lo: Float, hi: Float): Builder {
            require(lo in -PI_F..PI_F && hi in -PI_F..PI_F)
            if (lo == -PI_F && hi == PI_F) return this
            return add(Relation(Kind.TWIST, 1 shl axis.ordinal, lo, hi))
        }
        fun rotation() = rotation(0f, 0f)
        /** 相对 B 的最短四元数角距离。 */
        fun rotation(lo: Float, hi: Float): Builder {
            require(lo >= 0f && lo <= hi && hi <= PI_F)
            return add(Relation(Kind.ROTATION, 0, lo, hi))
        }
        /** 对挂点局部点集取最小投影。下界保护全部点，上界只需有一点达到。 */
        fun minProjection(axis: Axis, points: Array<out Vector3fc>, lo: Float, hi: Float): Builder {
            bounds(lo, hi)
            require(points.isNotEmpty() && points.all { it.isFinite && it.lengthSquared().isFinite() })
            return add(Relation(Kind.SUPPORT, 1 shl axis.ordinal, lo, hi,
                points = Array(points.size) { Vector3f(points[it]) }))
        }
    }
}
