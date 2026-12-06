package cn.solarmoon.spark_core.physics.query

import com.jme3.bounding.BoundingBox
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.Box2dShape
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.collision.shapes.CapsuleCollisionShape
import com.jme3.bullet.collision.shapes.CollisionShape
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.collision.shapes.ConeCollisionShape
import com.jme3.bullet.collision.shapes.ConvexShape
import com.jme3.bullet.collision.shapes.CylinderCollisionShape
import com.jme3.bullet.collision.shapes.HullCollisionShape
import com.jme3.bullet.collision.shapes.MultiSphere
import com.jme3.bullet.collision.shapes.SimplexCollisionShape
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.util.NativeLibrary
import com.jme3.math.Matrix3f
import com.jme3.math.Transform
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import net.minecraft.world.phys.AABB
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 单个物理空间的查询宽相，只证明查询为空，不改变 Bullet 命中结果。
 * 调用方决定刷新与查询相位，负责串行调用，并保证发布的位姿与原查询空间一致。
 * 纳入索引的刚体只允许替换形状，不允许原地修改共享的形状或子形状。
 */
internal class QueryBroadphase {
    private enum class State { INVALID, COLLECTING, PREPARED, PUBLISHING, PUBLISHED }

    private val indexes = arrayOfNulls<GroupIndex>(Int.SIZE_BITS)
    private var indexedGroups = 0
    private var configurationLocked = false
    private val supportsQueryBounds = NativeLibrary.isDoublePrecision()
    private var state = State.INVALID

    private var uncoveredGroups = 0

    private val supportedShapes = WeakHashMap<CollisionShape, Boolean>()
    private val localBounds = BoundingBox()
    private val localMin = Vector3f()
    private val localMax = Vector3f()
    private val zeroTranslation = Vector3f()
    private val identity = Matrix3f()
    private val originScratch = Vec3d()
    private val rotationScratch = Matrix3f()
    private val segment = QuerySegment()

    fun setIndexMode(group: Int, mode: QueryIndexMode) {
        require(Integer.bitCount(group) == 1) { "索引模式必须配置给单个碰撞组" }
        check(!configurationLocked) { "索引模式只能在第一次刷新前配置" }
        val slot = Integer.numberOfTrailingZeros(group)
        indexes[slot] = when (mode) {
            QueryIndexMode.NONE -> null
            QueryIndexMode.ARRAY -> indexes[slot] as? ArrayGroupIndex ?: ArrayGroupIndex()
        }
        indexedGroups = if (mode == QueryIndexMode.NONE) indexedGroups and group.inv() else indexedGroups or group
    }

    /** 在调用方原有的位姿同步循环内填入对象。只有完整收集后才允许发布。 */
    fun prepare(collect: () -> Unit) {
        configurationLocked = true
        invalidate()
        if (supportsQueryBounds && indexedGroups != 0) {
            uncoveredGroups = 0
            for (index in indexes) index?.clear()
            state = State.COLLECTING
        }
        try {
            collect()
            if (state == State.COLLECTING) state = State.PREPARED
        } finally {
            if (state == State.COLLECTING) invalidate()
        }
    }

    /**
     * 填入已同步到查询空间的对象。已有双精度位置时直接复用，否则从对象读取。
     *
     * @param body 查询空间中的对象
     * @param syncedOrigin 刚写给该对象的双精度位置，不保存引用；为 null 时读取对象位置
     */
    fun add(body: PhysicsCollisionObject, syncedOrigin: Vec3d? = null) {
        if (state != State.COLLECTING) return
        val group = body.collisionGroup
        if (group and indexedGroups == 0) return
        val index = indexes[Integer.numberOfTrailingZeros(group)] ?: return
        val shape = body.collisionShape
        if (!supportedShapes.getOrPut(shape) { supportsShape(shape) }) {
            uncoveredGroups = uncoveredGroups or group
            return
        }
        val origin = syncedOrigin ?: body.getPhysicsLocationDp(originScratch)
        if (!validCoordinate(origin.x) || !validCoordinate(origin.y) || !validCoordinate(origin.z)) {
            uncoveredGroups = uncoveredGroups or group
            return
        }
        // 先在原点附近取 native 的有朝向包围盒，再叠加双精度平移，避免窄化世界坐标。
        readLocalBounds(shape, body.getPhysicsRotationMatrix(rotationScratch))
        val padding = localPadding()
        if (!padding.isFinite()) {
            uncoveredGroups = uncoveredGroups or group
            return
        }
        index.add(
            Math.nextDown(origin.x + localMin.x - padding), Math.nextUp(origin.x + localMax.x + padding),
            Math.nextDown(origin.y + localMin.y - padding), Math.nextUp(origin.y + localMax.y + padding),
            Math.nextDown(origin.z + localMin.z - padding), Math.nextUp(origin.z + localMax.z + padding)
        )
    }

    /** 原查询空间更新返回后才发布；更新失败或没有对应的收集结果时回退到原查询。 */
    fun publishAfter(updateSpace: () -> Unit) {
        state = if (state == State.PREPARED) State.PUBLISHING else State.INVALID
        try {
            updateSpace()
            if (state == State.PUBLISHING) state = State.PUBLISHED
        } finally {
            if (state == State.PUBLISHING) invalidate()
        }
    }

    fun invalidate() {
        state = State.INVALID
    }

    fun clear() {
        invalidate()
        for (index in indexes) index?.clear()
        supportedShapes.clear()
    }

    fun canSkipRay(from: Vector3f, to: Vector3f, includeGroups: Int): Boolean =
        includeGroups == 0 || (covers(includeGroups) && isClear(from, to, includeGroups, 0.0))

    fun canSkip(bounds: AABB, includeGroups: Int): Boolean {
        if (includeGroups == 0) return true
        if (!covers(includeGroups) || !validCoordinate(bounds.minX) || !validCoordinate(bounds.maxX) ||
            !validCoordinate(bounds.minY) || !validCoordinate(bounds.maxY) ||
            !validCoordinate(bounds.minZ) || !validCoordinate(bounds.maxZ)) return false
        var remaining = includeGroups
        while (remaining != 0) {
            val slot = Integer.numberOfTrailingZeros(remaining)
            if (indexes[slot]?.intersects(bounds) != false) return false
            remaining = remaining and (remaining - 1)
        }
        return true
    }

    fun canSkipSweep(shape: ConvexShape, start: Transform, end: Transform, includeGroups: Int,
                     allowedCcdPenetration: Float): Boolean {
        if (includeGroups == 0) return true
        if (!covers(includeGroups) || !allowedCcdPenetration.isFinite() || allowedCcdPenetration < 0f ||
            start.rotation.norm() !in 0.999f..1.001f || end.rotation.norm() !in 0.999f..1.001f) return false
        val radius = sweepRadius(shape)
        return radius.isFinite() && isClear(start.translation, end.translation, includeGroups, radius)
    }

    private fun covers(include: Int): Boolean =
        state == State.PUBLISHED && include and (indexedGroups and uncoveredGroups.inv()) == include

    private fun isClear(from: Vector3f, to: Vector3f, include: Int, radius: Double): Boolean {
        if (!validCoordinate(from.x.toDouble()) || !validCoordinate(from.y.toDouble()) ||
            !validCoordinate(from.z.toDouble()) || !validCoordinate(to.x.toDouble()) ||
            !validCoordinate(to.y.toDouble()) || !validCoordinate(to.z.toDouble())) return false
        segment.set(from, to, radius)
        var remaining = include
        while (remaining != 0) {
            val slot = Integer.numberOfTrailingZeros(remaining)
            if (indexes[slot]?.intersects(segment) != false) return false
            remaining = remaining and (remaining - 1)
        }
        return true
    }

    private fun sweepRadius(shape: ConvexShape): Double {
        // 扫掠输入不受索引的共享形状约定约束，按本次查询的形状计算半径。
        // 默认 maxRadius() 使用调试网格，不保证是上界。只信任审过的解析覆写。
        return when (shape.javaClass) {
            SphereCollisionShape::class.java, CapsuleCollisionShape::class.java -> {
                val radius = shape.maxRadius()
                if (radius.isFinite() && radius >= 0f) Math.nextUp(radius).toDouble() else Double.NaN
            }
            else -> {
                if (!supportsShape(shape)) return Double.NaN
                readLocalBounds(shape, identity)
                val padding = localPadding()
                // 偏心形状不能用半对角线；三轴分别取距扫掠局部原点的最大距离。
                val x = axisExtent(localMin.x, localMax.x) + padding
                val y = axisExtent(localMin.y, localMax.y) + padding
                val z = axisExtent(localMin.z, localMax.z) + padding
                Math.nextUp(sqrt(x * x + y * y + z * z))
            }
        }
    }

    private fun readLocalBounds(shape: CollisionShape, rotation: Matrix3f) {
        shape.boundingBoxWithoutRecalculate(zeroTranslation, rotation, localBounds)
        localBounds.getMin(localMin)
        localBounds.getMax(localMax)
    }

    private fun supportsShape(shape: CollisionShape): Boolean =
        when (shape.javaClass) {
            BoxCollisionShape::class.java, Box2dShape::class.java, CapsuleCollisionShape::class.java,
            ConeCollisionShape::class.java, CylinderCollisionShape::class.java, HullCollisionShape::class.java,
            MultiSphere::class.java, SimplexCollisionShape::class.java, SphereCollisionShape::class.java -> true
            CompoundCollisionShape::class.java -> {
                val compound = shape as CompoundCollisionShape
                compound.countChildren() != 0 && compound.listChildren().all { supportsShape(it.shape) }
            }
            // 自定义或无界形状没有经验证的保守包围盒，不能据此排除命中。
            else -> false
        }

    private fun localPadding(): Double {
        if (localMin.x > localMax.x || localMin.y > localMax.y || localMin.z > localMax.z) return Double.NaN
        val extent = max(axisExtent(localMin.x, localMax.x),
            max(axisExtent(localMin.y, localMax.y), axisExtent(localMin.z, localMax.z)))
        if (!validCoordinate(extent)) return Double.NaN
        // 包住 Bullet 射线/凸扫的近接触容差；另计局部浮点旋转与包围盒窄化误差。
        return 0.05 + extent * 1.0e-6
    }

    private fun axisExtent(minimum: Float, maximum: Float): Double = max(abs(minimum.toDouble()), abs(maximum.toDouble()))

    private fun validCoordinate(value: Double): Boolean = abs(value) <= 1.0e9

    /** 组内存储策略；数组和后续树使用相同的查询几何，不负责判断索引是否有效。 */
    private interface GroupIndex {
        fun clear()
        fun add(minX: Double, maxX: Double, minY: Double, maxY: Double, minZ: Double, maxZ: Double)
        fun intersects(segment: QuerySegment): Boolean
        fun intersects(bounds: AABB): Boolean
    }

    /** 六个连续 double 为一条叶项；查询无 JNI、无临时分配。 */
    private class ArrayGroupIndex : GroupIndex {
        private var data = DoubleArray(0)
        private var end = 0

        override fun clear() { end = 0 }

        override fun add(minX: Double, maxX: Double, minY: Double, maxY: Double, minZ: Double, maxZ: Double) {
            if (end == data.size) data = data.copyOf(max(6 * 16, end * 2))
            data[end++] = minX
            data[end++] = maxX
            data[end++] = minY
            data[end++] = maxY
            data[end++] = minZ
            data[end++] = maxZ
        }

        override fun intersects(segment: QuerySegment): Boolean {
            var i = 0
            while (i < end) {
                if (segment.intersectsAabb(data[i], data[i + 1], data[i + 2], data[i + 3], data[i + 4], data[i + 5])) return true
                i += 6
            }
            return false
        }

        override fun intersects(bounds: AABB): Boolean {
            var i = 0
            while (i < end) {
                // 用闭区间，擦边时仍需走原查询。
                if (bounds.minX <= data[i + 1] && bounds.maxX >= data[i] &&
                    bounds.minY <= data[i + 3] && bounds.maxY >= data[i + 2] &&
                    bounds.minZ <= data[i + 5] && bounds.maxZ >= data[i + 4]) return true
                i += 6
            }
            return false
        }
    }

    /** 有限线段裁剪参数，每次查询只计算一次，供任意组的叶项或树节点共用。 */
    private class QuerySegment {
        private var ax = 0.0; private var ay = 0.0; private var az = 0.0
        private var minX = 0.0; private var minY = 0.0; private var minZ = 0.0
        private var maxX = 0.0; private var maxY = 0.0; private var maxZ = 0.0
        private var dx = 0.0; private var dy = 0.0; private var dz = 0.0
        private var invX = 0.0; private var invY = 0.0; private var invZ = 0.0
        private var radius = 0.0

        fun set(from: Vector3f, to: Vector3f, radius: Double) {
            this.radius = radius
            ax = from.x.toDouble()
            ay = from.y.toDouble()
            az = from.z.toDouble()
            val bx = to.x.toDouble(); val by = to.y.toDouble(); val bz = to.z.toDouble()
            minX = min(ax, bx); maxX = max(ax, bx)
            minY = min(ay, by); maxY = max(ay, by)
            minZ = min(az, bz); maxZ = max(az, bz)
            dx = bx - ax; dy = by - ay; dz = bz - az
            invX = 1.0 / dx; invY = 1.0 / dy; invZ = 1.0 / dz
        }

        fun intersectsAabb(x0: Double, x1: Double, y0: Double, y1: Double, z0: Double, z1: Double): Boolean {
            val paddedMinX = x0 - radius; val paddedMaxX = x1 + radius
            if (minX > paddedMaxX || maxX < paddedMinX) return false
            val paddedMinY = y0 - radius; val paddedMaxY = y1 + radius
            if (minY > paddedMaxY || maxY < paddedMinY) return false
            val paddedMinZ = z0 - radius; val paddedMaxZ = z1 + radius
            if (minZ > paddedMaxZ || maxZ < paddedMinZ) return false
            // 各轴区间裁剪至有限线段。零方向分量已经由上面的轴向范围判定处理。
            var enter = 0.0
            var exit = 1.0
            if (dx != 0.0) {
                enter = max(enter, ((if (dx > 0) paddedMinX else paddedMaxX) - ax) * invX)
                exit = min(exit, ((if (dx > 0) paddedMaxX else paddedMinX) - ax) * invX)
            }
            if (dy != 0.0) {
                enter = max(enter, ((if (dy > 0) paddedMinY else paddedMaxY) - ay) * invY)
                exit = min(exit, ((if (dy > 0) paddedMaxY else paddedMinY) - ay) * invY)
            }
            if (dz != 0.0) {
                enter = max(enter, ((if (dz > 0) paddedMinZ else paddedMaxZ) - az) * invZ)
                exit = min(exit, ((if (dz > 0) paddedMaxZ else paddedMinZ) - az) * invZ)
            }
            return enter <= exit + 1.0e-14
        }
    }
}
