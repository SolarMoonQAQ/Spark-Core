package cn.solarmoon.spark_core.animation.skeleton.ik

import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Kind.*
import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Relation
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.*

/** 所有读数来自当前 FK。只在线性化时写导数，试探步和最终诊断复用相同的几何定义。 */
internal class IKGeometry {
    class Row {
        val linear = Vector3f()
        val angular = Vector3f()
        var group = 0
        var rhs = 0f
        var lo = 0f
        var hi = 0f
        var active = false
        var radialMask = 0
        val center = Vector3f()
    }

    var rows = emptyArray<Row>()
        private set
    var count = 0
        private set
    private val d = Vector3f()
    private val q = Quaternionf()
    private val a = Vector3f()
    private val b = Vector3f()
    private val n = Vector3f()
    private val offset = Vector3f()
    private val tangent = Vector3f()
    private var losses = FloatArray(1)
    private var reference = FloatArray(1)
    private var singular = BooleanArray(1)
    private var referenceSingular = BooleanArray(1)
    private var group = 0
    private var emit = false
    private var invLength = 1f
    private var scale = 1f
    private var linear = 0f
    private var angular = 0f
    private var undefined = false
    var firstMiss = 0
        private set

    fun truncate(maxGroup: Int) {
        while (count > 0 && rows[count-1].group > maxGroup) count--
    }

    var satisfied = false
        private set

    fun reserve(rules: IKConstraints) {
        if (rules.groupCount > losses.size) {
            losses = FloatArray(rules.groupCount)
            reference = FloatArray(rules.groupCount)
            singular = BooleanArray(rules.groupCount)
            referenceSingular = BooleanArray(rules.groupCount)
        }
        if (rows.size < rules.capacity) rows = Array(rules.capacity) { Row() }
    }

    // 仅在严格改善的第一组及其后更新基线，不让连续近似同分逐渐侵蚀高组。
    fun compare(size: Int, initial: Boolean): Int {
        for (i in 0 until size) {
            val x = losses[i]
            val y = reference[i]
            if (!initial) {
                // 两候选都在扭转奇点时，仍可比较同组其他可测的几何量。
                if (singular[i] != referenceSingular[i]) {
                    if (singular[i]) return 1
                } else {
                    if (x == y || x > 0f && y > 0f && abs(x-y) <= 4f * Math.ulp(min(x,y))) continue
                    if (x > y) return 1
                }
            }
            singular.copyInto(referenceSingular, i, i, size)
            losses.copyInto(reference, i, i, size)
            return -1
        }
        return 0
    }

    /** 已知各组在参考系原点且同向时可同时满足，构造共同解的六行初值。 */
    fun seedPose() {
        count = 0
        group = 0
        a.set(q.x,q.y,q.z)
        val len = a.length()
        if (len > 0f) a.mul(2f * atan2(len,q.w) / len)
        for (j in 0..2) {
            row(-d[j],-d[j],false).linear.setComponent(j,invLength)
            row(-a[j],-a[j],true).angular.setComponent(j,1f/PI_F)
        }
    }

    fun evaluate(chain: IKChain, step: IKSolveContext, derivatives: Boolean = false, publish: Boolean = false): Float {
        val rules = chain.rules
        emit = derivatives
        if (emit) count = 0
        invLength = sqrt(step.invLength2)
        scale = step.anchorScale
        step.orientation.transformInverse(d.set(step.tip).sub(step.goal))
        q.set(step.orientation).conjugate().mul(step.rotation).normalize()
        if (q.w < 0f) q.set(-q.x,-q.y,-q.z,-q.w)
        var total = 0f
        satisfied = true
        firstMiss = rules.groupCount
        for (g in rules.groups.indices) {
            group = g
            linear = 0f
            angular = 0f
            undefined = false
            var sum = 0f
            for (r in rules.groups[g]) {
                val error = relation(r)
                if (r.angular) {
                    angular = max(angular, error)
                    sum += sq(max(0f, error - step.settings.rotationTolerance) / PI_F)
                } else {
                    linear = max(linear, error)
                    sum += sq(max(0f, error - step.settings.positionTolerance) * invLength)
                }
            }
            val hit = !undefined && linear <= step.settings.positionTolerance && angular <= step.settings.rotationTolerance
            if (satisfied && !hit) firstMiss = g
            satisfied = satisfied && hit
            if (undefined) angular = Float.POSITIVE_INFINITY
            singular[g] = undefined
            losses[g] = sum
            total += if (undefined) 1f + sum else sum
            if (publish) {
                val fade = chain.influence != 1f
                val rawL = if (fade && rules.position) step.tip.distance(chain.targetPosition) else linear
                val rawA = if (fade && rules.orientation) angle(step.rotation, chain.targetRotation) else angular
                chain.result.record(g, linear, angular, rawL, rawA, hit, rules)
            }
        }
        return total
    }

    private fun row(lo: Float, hi: Float, angular: Boolean): Row {
        val row = rows[count++]
        row.group = group
        row.radialMask = 0
        row.linear.zero()
        row.angular.zero()
        val unit = if (angular) 1f / PI_F else invLength
        row.lo = lo * unit
        row.hi = hi * unit
        row.active = lo == hi || lo > 0f || hi < 0f
        row.rhs = 0f.coerceIn(row.lo, row.hi)
        return row
    }

    private fun relation(r: Relation): Float {
        val axis = r.mask.countTrailingZeroBits()
        val value: Float
        when (r.kind) {
            LINE -> {
                value = d[axis]
                if (emit) row(r.lo-value,r.hi-value,false).linear.setComponent(axis,invLength)
            }
            RADIUS -> {
                a.set(d)
                for (j in 0..2) if (r.mask and (1 shl j) == 0) a.setComponent(j,0f)
                value = a.length()
                if (emit && r.hi == 0f) {
                    for (j in 0..2) if (r.mask and (1 shl j) != 0)
                        row(-a[j],-a[j],false).linear.setComponent(j,invLength)
                } else if (emit) {
                    val line = row(r.lo-value,r.hi-value,false)
                    if (value > EPS) line.linear.set(a).mul(invLength/value)
                    else line.linear.setComponent(axis,invLength)
                    if (!line.active) {
                        line.radialMask = r.mask
                        line.center.set(a)
                    }
                }
            }
            SUPPORT -> {
                var minHeight = Float.POSITIVE_INFINITY
                for (point in r.points!!) {
                    q.transform(point,a).mul(scale)
                    if (a[axis] < minHeight) {
                        minHeight = a[axis]
                        offset.set(a)
                    }
                }
                value = d[axis] + minHeight
                if (emit) {
                    // 仅最低点允许受上界拉向平面。其它点只受防穿透下界保护。
                    for (point in r.points) {
                        q.transform(point,a).mul(scale)
                        val height = d[axis] + a[axis]
                        val line = row(r.lo-height, if (a == offset) r.hi-height else Float.POSITIVE_INFINITY, false)
                        line.linear.setComponent(axis,invLength)
                        a.cross(line.linear,line.angular)
                    }
                }
            }
            ROTATION -> {
                a.set(q.x,q.y,q.z)
                val length = a.length()
                value = 2f * atan2(length,q.w)
                if (length > 0f) a.div(length) else a.set(1f,0f,0f)
                if (emit && r.hi == 0f) {
                    for (j in 0..2) {
                        val v = -a[j]*value
                        row(v,v,true).angular.setComponent(j,1f/PI_F)
                    }
                } else if (emit) row(r.lo-value,r.hi-value,true).angular.set(a).div(PI_F)
            }
            ANGLE -> {
                q.transform(r.a!!,a)
                b.set(r.b!!)
                a.cross(b,n)
                val length = n.length()
                value = atan2(length,a.dot(b))
                if (emit) {
                    if (length > EPS) n.div(length) else a.orthogonalizeUnitFallback(n)
                    row(r.lo-value,r.hi-value,true).angular.set(n).mul(-1f/PI_F)
                    if (r.hi == 0f || r.lo == PI_F)
                        row(0f,0f,true).angular.set(a.cross(n,tangent)).div(PI_F)
                }
            }
            TWIST -> {
                a.set(q.x,q.y,q.z)
                val t = a[axis]
                val den = sq(t) + sq(q.w)
                if (den <= EPS*EPS) {
                    undefined = true
                    return 0f
                }
                value = wrap(2f*atan2(t,q.w))
                val inside = if (r.lo <= r.hi) value in r.lo..r.hi else value >= r.lo || value <= r.hi
                var lo = wrap(r.lo-value)
                var hi = wrap(r.hi-value)
                if (inside) {
                    if (lo > 0f) lo -= 2*PI_F
                    if (hi < 0f) hi += 2*PI_F
                } else if (abs(lo) <= abs(hi)) hi = lo else lo = hi
                if (emit) {
                    b.zero().setComponent(axis,1f)
                    val grad = row(lo,hi,true).angular
                    a.cross(b,grad).mul(q.w).fma(sq(q.w),b).fma(t,a).div(den*PI_F)
                }
                return if (inside) 0f else abs(lo)
            }
        }
        return abs(value - value.coerceIn(r.lo,r.hi))
    }

    private fun Vector3f.orthogonalizeUnitFallback(dest: Vector3f) {
        dest.zero().setComponent(minComponent(),1f).cross(this).normalize()
    }

    private fun wrap(v: Float) = when {
        v > PI_F -> v - 2f*PI_F
        v < -PI_F -> v + 2f*PI_F
        else -> v
    }
}