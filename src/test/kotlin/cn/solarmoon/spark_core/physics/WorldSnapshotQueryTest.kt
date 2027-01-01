package cn.solarmoon.spark_core.physics

import cn.solarmoon.spark_core.physics.body.CollisionGroups.PAWN
import cn.solarmoon.spark_core.physics.body.CollisionGroups.PHYSICS_BODY
import cn.solarmoon.spark_core.physics.body.CollisionGroups.PROJECTILE
import cn.solarmoon.spark_core.physics.level.WorldSnapshot
import cn.solarmoon.spark_core.physics.query.QueryBroadphase
import cn.solarmoon.spark_core.physics.query.QueryIndexMode
import com.jme3.bounding.BoundingBox
import com.jme3.bullet.collision.PhysicsRayTestResult
import com.jme3.bullet.collision.PhysicsSweepTestResult
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.collision.shapes.ConvexShape
import com.jme3.bullet.collision.shapes.MultiSphere
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.objects.PhysicsGhostObject
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.bullet.util.NativeLibrary
import com.jme3.math.Quaternion
import com.jme3.math.Transform
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import net.minecraft.world.phys.AABB
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class WorldSnapshotQueryTest {
    private val distantBounds = AABB(100.0, 100.0, 100.0, 101.0, 101.0, 101.0)

    @Test
    fun `共享形状的嵌套查询互不覆盖且跨帧持有的包围盒保持独立`() {
        val shape = BoxCollisionShape(1f, 2f, 3f)
        val outer = PhysicsRigidBody(shape, 1f)
        val inner = PhysicsRigidBody(shape, 1f)
        outer.setPhysicsLocation(Vector3f(5f, 6f, 7f))
        inner.setPhysicsLocation(Vector3f(-8f, -9f, -10f))
        val held = outer.boundingBox(null)
        val store = object : BoundingBox() {
            override fun setMinMax(min: Vector3f, max: Vector3f) {
                val other = inner.boundingBoxWithoutRecalculate(null)
                assertEquals(Vector3f(-8f, -9f, -10f), other.getCenter(null))
                super.setMinMax(min, max)
            }
        }
        assertSame(store, outer.boundingBoxWithoutRecalculate(store))
        assertEquals(Vector3f(4f, 4f, 4f), store.getMin(null))
        assertEquals(Vector3f(6f, 8f, 10f), store.getMax(null))
        outer.setPhysicsLocation(Vector3f(20f, 0f, 0f))
        assertEquals(Vector3f(20f, 0f, 0f), outer.boundingBox(null).getCenter(null))
        assertEquals(Vector3f(5f, 6f, 7f), held.getCenter(null))
    }

    @Test
    fun `写入包围盒失败后可继续读取旋转形状与刚体边界`() {
        val shape = BoxCollisionShape(1f, 2f, 3f)
        val rigid = PhysicsRigidBody(shape, 1f)
        val failing = object : BoundingBox() {
            override fun setMinMax(min: Vector3f, max: Vector3f) = throw IllegalStateException()
        }
        repeat(6) {
            assertThrows(IllegalStateException::class.java) { rigid.boundingBoxWithoutRecalculate(failing) }
        }
        val turn = Quaternion().fromAngleNormalAxis((Math.PI / 2).toFloat(), Vector3f.UNIT_Y)
        val box = shape.boundingBox(Vector3f(), turn, null)
        assertEquals(3f, box.xExtent, 1e-5f)
        assertEquals(1f, box.zExtent, 1e-5f)
        assertEquals(Vector3f(1f, 2f, 3f), rigid.boundingBox(null).getMax(null))
    }

    @Test
    fun `重启清空旧代理但保留各组索引配置`() = withSnapshot { snapshot ->
        val from = Vector3f(-2f, 0f, 0f)
        val to = Vector3f(2f, 0f, 0f)
        snapshot.markAdd(body(PAWN, 0.0))
        snapshot.publish()
        assertEquals(1, snapshot.rayTest(from, to, PAWN).size)
        assertTrue(snapshot.canSkip(distantBounds, PAWN))

        snapshot.reset()
        assertTrue(snapshot.rayTest(from, to).isEmpty(), "原生查询也不能命中旧代理")
        assertFalse(snapshot.canSkip(distantBounds, PAWN), "清空后尚未发布新的索引")

        snapshot.markAdd(body(PAWN, 10.0))
        snapshot.publish()
        assertTrue(snapshot.canSkip(distantBounds, PAWN), "重新发布后仍按 PAWN 索引判空")
        assertTrue(snapshot.rayTest(from, to).isEmpty(), "旧刚体不能重新同步入世")
        assertEquals(1, snapshot.rayTest(Vector3f(8f, 0f, 0f), Vector3f(12f, 0f, 0f), PAWN).size)
    }

    @Test
    fun `范围查询只在所选组完整覆盖且没有重叠时判空`() = withSnapshot { snapshot ->
        val near = AABB(0.5, -1.0, -1.0, 1.0, 1.0, 1.0)
        snapshot.setQueryIndexMode(PAWN, QueryIndexMode.NONE)
        snapshot.markAdd(body(PHYSICS_BODY, 0.0))
        snapshot.markAdd(body(PAWN, 100.0, y = 100.0))
        assertThrows(IllegalArgumentException::class.java) {
            snapshot.setQueryIndexMode(PHYSICS_BODY or PAWN, QueryIndexMode.ARRAY)
        }
        assertFalse(snapshot.canSkip(distantBounds, PHYSICS_BODY))
        assertTrue(snapshot.canSkip(near, 0))
        snapshot.publish()
        assertFalse(snapshot.canSkip(near, PHYSICS_BODY), "贴边不能排除")
        assertTrue(snapshot.canSkip(distantBounds, PHYSICS_BODY))
        assertFalse(snapshot.canSkip(distantBounds, PHYSICS_BODY or PAWN), "NONE 不是已知空组")
        assertFalse(snapshot.canSkip(AABB(Double.NaN, 0.0, 0.0, 1.0, 1.0, 1.0), PHYSICS_BODY))
        assertThrows(IllegalStateException::class.java) { snapshot.setQueryIndexMode(PAWN, QueryIndexMode.ARRAY) }
    }

    @Test
    fun `空间更新失败或没有新收集时不发布索引`() {
        assumeTrue(NativeLibrary.isDoublePrecision())
        val broadphase = QueryBroadphase()
        broadphase.setIndexMode(PHYSICS_BODY, QueryIndexMode.ARRAY)
        assertThrows(IllegalStateException::class.java) {
            broadphase.prepare { error("收集中断") }
        }
        broadphase.publishAfter { }
        assertFalse(broadphase.canSkip(distantBounds, PHYSICS_BODY))

        broadphase.prepare { }
        assertThrows(IllegalStateException::class.java) {
            broadphase.publishAfter { error("空间更新中断") }
        }
        assertFalse(broadphase.canSkip(distantBounds, PHYSICS_BODY))
        broadphase.prepare { }
        broadphase.publishAfter { assertFalse(broadphase.canSkip(distantBounds, PHYSICS_BODY)) }
        assertTrue(broadphase.canSkip(distantBounds, PHYSICS_BODY))
        broadphase.publishAfter { }
        assertFalse(broadphase.canSkip(distantBounds, PHYSICS_BODY))
    }

    @Test
    fun `按组射线保留全命中过滤后的内容和顺序`() = withSnapshot { snapshot ->
        snapshot.markAdd(body(PAWN, -2.0))
        snapshot.markAdd(body(PHYSICS_BODY, 2.0))
        snapshot.markAdd(body(PROJECTILE, 4.0))
        snapshot.publish()
        assertTrue(snapshot.canSkip(distantBounds, PHYSICS_BODY or PAWN))
        assertFalse(snapshot.canSkip(distantBounds, PROJECTILE))

        val from = Vector3f(-10f, 0f, 0f)
        val to = Vector3f(10f, 0f, 0f)
        assertEquals(3, snapshot.rayTest(from, to).size)
        val results = ArrayList<PhysicsRayTestResult>()
        for (mask in listOf(PAWN, PHYSICS_BODY, PROJECTILE, PAWN or PHYSICS_BODY, -1, 0)) {
            val expected = snapshot.rayTest(from, to).filter { it.collisionObject.collisionGroup and mask != 0 }
            assertSame(results, snapshot.rayTest(from, to, mask, results))
            assertEquals(expected.map(::rayKey), results.map(::rayKey))
        }
    }

    @Test
    fun `索引随快照发布同步位姿与成员`() = withSnapshot { snapshot ->
        val main = body(PHYSICS_BODY, 0.0)
        snapshot.markAdd(main)
        snapshot.syncStructure()
        snapshot.syncTransform()
        assertFalse(snapshot.canSkip(distantBounds, PHYSICS_BODY))
        snapshot.updateNative()
        assertTrue(snapshot.canSkip(distantBounds, PHYSICS_BODY))

        main.setPhysicsLocationDp(Vec3d(30.0, 0.0, 0.0))
        fun ray(x: Float, group: Int) = snapshot.rayTest(Vector3f(x - 2, 0f, 0f), Vector3f(x + 2, 0f, 0f), group)
        assertEquals(1, ray(0f, PHYSICS_BODY).size)
        assertTrue(ray(30f, PHYSICS_BODY).isEmpty())
        snapshot.publish()
        assertEquals(1, ray(30f, PHYSICS_BODY).size)
        assertTrue(ray(0f, PHYSICS_BODY).isEmpty())

        snapshot.markRemove(main)
        assertEquals(1, ray(30f, PHYSICS_BODY).size)
        snapshot.publish()
        assertTrue(ray(30f, PHYSICS_BODY).isEmpty())
        assertTrue(snapshot.canSkip(AABB(29.0, -1.0, -1.0, 31.0, 1.0, 1.0), PHYSICS_BODY))
    }

    @Test
    fun `不入世的接触探针可检测刚体但不会成为查询目标`() = withSnapshot { snapshot ->
        snapshot.markAdd(body(PHYSICS_BODY, 0.0))
        snapshot.publish()

        val probe = PhysicsGhostObject(BoxCollisionShape(0.5f, 0.5f, 0.5f)).apply {
            collisionGroup = PAWN
            setCollideWithGroups(PHYSICS_BODY)
        }
        assertTrue(snapshot.contactTest(probe, null) > 0)
        assertFalse(snapshot.contains(probe))
        assertTrue(snapshot.canSkip(AABB(-1.0, -1.0, -1.0, 1.0, 1.0, 1.0), PAWN))
        val from = Vector3f(-2f, 0f, 0f)
        val to = Vector3f(2f, 0f, 0f)
        assertEquals(listOf(PHYSICS_BODY), snapshot.rayTest(from, to).map { it.collisionObject.collisionGroup })

        probe.setPhysicsLocationDp(Vec3d(3.0, 0.0, 0.0))
        assertEquals(0, snapshot.contactTest(probe, null))
    }

    @Test
    fun `大坐标和静态换形保持原射线结果`() = withSnapshot { snapshot ->
        val x = 29_999_984.5
        val main = body(PHYSICS_BODY, x, mass = 0f)
        snapshot.markAdd(main)
        snapshot.publish()
        val from = Vector3f(x.toFloat(), 0.4f, -3f)
        val to = Vector3f(x.toFloat(), 0.4f, 3f)
        assertTrue(snapshot.rayTest(from, to).isEmpty())
        main.collisionShape = SphereCollisionShape(0.8f)
        assertTrue(snapshot.rayTest(from, to, PHYSICS_BODY).isEmpty())
        snapshot.publish()
        assertNotEquals(0, snapshot.rayTest(from, to).size)
        assertEquals(snapshot.rayTest(from, to).map(::rayKey), snapshot.rayTest(from, to, PHYSICS_BODY).map(::rayKey))
        assertTrue(snapshot.canSkip(distantBounds, PHYSICS_BODY))
    }

    @Test
    fun `复合形状整体替换后按新边界判空`() = withSnapshot { snapshot ->
        fun compoundAt(x: Float) = CompoundCollisionShape().apply {
            addChildShape(BoxCollisionShape(0.5f, 0.5f, 0.5f), Vector3f(x, 0f, 0f))
        }
        val main = body(PHYSICS_BODY, 0.0).apply { collisionShape = compoundAt(0f) }
        val newBounds = AABB(4.8, -0.1, -0.1, 5.2, 0.1, 0.1)
        snapshot.markAdd(main)
        snapshot.publish()
        assertTrue(snapshot.canSkip(newBounds, PHYSICS_BODY))
        main.collisionShape = compoundAt(5f)
        assertTrue(snapshot.canSkip(newBounds, PHYSICS_BODY))
        snapshot.publish()
        assertFalse(snapshot.canSkip(newBounds, PHYSICS_BODY))
        val from = Vector3f(5f, 0f, -3f)
        val to = Vector3f(5f, 0f, 3f)
        val expected = snapshot.rayTest(from, to)
        assertEquals(1, expected.size)
        assertEquals(expected.map(::rayKey), snapshot.rayTest(from, to, PHYSICS_BODY).map(::rayKey))
    }

    @Test
    fun `原地缩放的碰撞组不判空且不影响其他组`() = withSnapshot { snapshot ->
        snapshot.setQueryIndexMode(PHYSICS_BODY, QueryIndexMode.NONE)
        val main = body(PHYSICS_BODY, 0.0)
        snapshot.markAdd(main)
        snapshot.publish()
        val from = Vector3f(1f, 0f, -3f)
        val to = Vector3f(1f, 0f, 3f)
        assertTrue(snapshot.rayTest(from, to, PHYSICS_BODY).isEmpty())

        main.setPhysicsScale(Vector3f(3f, 3f, 3f))
        snapshot.publish()
        val expected = snapshot.rayTest(from, to)
        assertEquals(1, expected.size)
        assertEquals(expected.map(::rayKey), snapshot.rayTest(from, to, PHYSICS_BODY).map(::rayKey))
        assertFalse(snapshot.canSkip(distantBounds, PHYSICS_BODY))
        assertTrue(snapshot.canSkip(distantBounds, PAWN))
    }

    @Test
    fun `旋转扫掠覆盖偏心形状并在改缩放后刷新半径`() = withSnapshot { snapshot ->
        val target = body(PHYSICS_BODY, 0.0, y = 2.5)
        snapshot.markAdd(target)
        snapshot.publish()
        val shape = MultiSphere(Vector3f(2.5f, 0f, 0f), 0.25f)
        val start = Transform(Vector3f(0f, 0f, -0.5f), Quaternion())
        val end = Transform(Vector3f(0f, 0f, 0.5f), Quaternion().fromAngles(0f, 0f, 3.13f))
        fun compare(shape: ConvexShape, start: Transform, end: Transform): Int {
            val expected = snapshot.sweepTest(shape, start, end, ArrayList(), 0f)
            val actual = snapshot.sweepTest(shape, start, end, PHYSICS_BODY, ArrayList(), 0f)
            assertEquals(expected.map(::sweepKey), actual.map(::sweepKey))
            return expected.size
        }
        assertTrue(compare(shape, start, end) > 0, "目标只在中间旋转姿态进入偏心形状的包络")

        val sphere = SphereCollisionShape(0.2f)
        val translatedStart = Transform(Vector3f(-3f, 1f, 0f), Quaternion())
        val translatedEnd = Transform(Vector3f(3f, 1f, 0f), Quaternion())
        assertEquals(0, compare(sphere, translatedStart, translatedEnd))
        sphere.setScale(8f)
        assertTrue(snapshot.canSkip(distantBounds, PHYSICS_BODY))
        assertTrue(compare(sphere, translatedStart, translatedEnd) > 0)

        val box = BoxCollisionShape(0.2f, 0.2f, 0.2f)
        assertEquals(0, compare(box, translatedStart, translatedEnd))
        box.setScale(8f)
        assertTrue(compare(box, translatedStart, translatedEnd) > 0)
    }

    @Test
    fun `分散旋转刚体场景的随机差分查询`() = withSnapshot { snapshot ->
        val random = Random(17)
        fun coord() = random.nextFloat() * 24f - 12f
        fun point() = Vector3f(coord(), coord(), coord())
        val compound = CompoundCollisionShape().apply {
            addChildShape(BoxCollisionShape(0.5f, 0.75f, 0.4f), Vector3f(1.5f, 0f, 0f))
            addChildShape(SphereCollisionShape(0.9f))
        }
        repeat(24) { i ->
            val body = body(if (i % 2 == 0) PHYSICS_BODY else PAWN, coord().toDouble(), y = coord().toDouble())
            body.collisionShape = compound
            body.setPhysicsRotation(Quaternion().fromAngles(coord(), coord(), coord()))
            snapshot.markAdd(body)
        }
        snapshot.publish()
        val shape = BoxCollisionShape(1.1f, 0.1f, 0.2f)
        val results = ArrayList<PhysicsSweepTestResult>()
        repeat(300) { i ->
            val from = point()
            val to = point()
            val mask = if (i % 2 == 0) PHYSICS_BODY else PAWN
            val expectedRays = snapshot.rayTest(from, to).filter { it.collisionObject.collisionGroup == mask }
            assertEquals(expectedRays.map(::rayKey), snapshot.rayTest(from, to, mask).map(::rayKey))

            val start = Transform(from, Quaternion().fromAngles(coord(), coord(), coord()))
            val end = Transform(to, Quaternion().fromAngles(coord(), coord(), coord()))
            val expectedSweeps = snapshot.sweepTest(shape, start, end, ArrayList(), 0.05f)
                .filter { it.collisionObject.collisionGroup == mask }
            assertEquals(expectedSweeps.map(::sweepKey),
                snapshot.sweepTest(shape, start, end, mask, results, 0.05f).map(::sweepKey))
        }
    }

    private fun body(group: Int, x: Double, y: Double = 0.0, mass: Float = 1f) =
        PhysicsRigidBody(SphereCollisionShape(0.5f), mass).apply {
            collisionGroup = group
            setPhysicsLocationDp(Vec3d(x, y, 0.0))
        }

    private fun withSnapshot(block: (WorldSnapshot) -> Unit) {
        assumeTrue(NativeLibrary.isDoublePrecision())
        val snapshot = WorldSnapshot()
        snapshot.setQueryIndexMode(PAWN, QueryIndexMode.ARRAY)
        try {
            block(snapshot)
        } finally {
            snapshot.destroy()
        }
    }

    private fun WorldSnapshot.updateNative() = update(0.05f, 0, false, false, false, false)

    private fun WorldSnapshot.publish() {
        syncStructure()
        syncTransform()
        updateNative()
    }

    private fun rayKey(hit: PhysicsRayTestResult) = listOf(hit.collisionObject, hit.hitFraction,
        hit.triangleIndex(), hit.getHitNormalLocal(null))

    private fun sweepKey(hit: PhysicsSweepTestResult) = listOf(hit.collisionObject, hit.hitFraction,
        hit.triangleIndex(), hit.getHitNormalLocal(null))
}
