package cn.solarmoon.spark_core.physics.platform

import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Quaterniond
import org.joml.Quaternionf
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** 测试线程覆盖双精度坐标、运动连续性及跨线程冲量交接。 */
class MovingPlatformsTest {
    private val local = Vector3d(28_000_003.25, 61.5, -27_000_002.75)
    private val world = Vector3d(-110.75, 81.25, 50.5)
    private val unit = Vector3d(1.0)
    private val spin = Vector3d(0.0, 1.0, 0.0)
    private val linear = Vector3d(3.0, 0.0, 0.0)

    /** 测试线程构造单位缩放的平台，非法样本直接令测试失败。 */
    private fun frame(q: Quaterniond = Quaterniond()) = checkNotNull(
        PlatformFrame.capture("level", "ship", local, world, q, unit, linear, spin)
    )

    /** 测试线程检查装置与区块平台的身份隔离、偏心速度和快照独立性。 */
    @Test
    fun `实体与同标识区块平台不共享坐标域`() {
        val id = UUID.fromString("22c03bb5-e989-470e-b06a-831dfd260160")
        val rot = Quaternionf().rotateY((Math.PI / 2).toFloat())
        val deck = PlatformFrame.contraption("level", id, world.mc(), rot, linear.mc(), spin.mc())
        rot.identity()
        val storage = PlatformFrame.capture("level", id.toString(), local, world, Quaterniond(), unit, linear, spin)!!
        assertFalse(deck.samePlatform(storage))
        assertFalse(storage.samePlatform(deck))
        assertTrue(deck.samePlatform(PlatformFrame.contraption("level", id, Vec3.ZERO, rot, Vec3.ZERO, Vec3.ZERO)))
        assertEquals(id, deck.entityId)
        val point = deck.toWorld(Vec3(1.5, 0.5, 0.5))
        assertEquals(0.0, point.distanceTo(world.mc().add(0.0, 0.0, -1.0)), 1e-7)
        assertEquals(0.0, deck.velocityAt(point).distanceTo(Vec3(2.0, 0.0, 0.0)), 1e-7)
    }

    @Test
    fun `远端船厂的点和方向可逆且快照不持有引擎向量`() {
        val q = Quaterniond().rotateY(Math.PI / 2)
        val f = frame(q)
        val p = local.mc().add(0.0, 0.0, 2.0)
        val expected = world.mc().add(2.0, 0.0, 0.0)
        q.identity()
        f.rotation().identity()
        local.zero()
        world.zero()
        linear.zero()
        spin.zero()
        assertEquals(0.0, f.toWorld(p).distanceTo(expected), 1e-8)
        assertEquals(0.0, f.toLocal(expected).distanceTo(p), 1e-8)
        assertEquals(-90.0, f.yaw()!!, 1e-8)
        assertEquals(Vec3(3.0, 0.0, -2.0), f.velocityAt(expected))
        assertEquals(0.0, f.toLocalDirection(Vec3(2.0, 0.0, 0.0)).distanceTo(Vec3(0.0, 0.0, 2.0)), 1e-8)
    }

    @Test
    fun `旋转长条的局部包围盒包含八个角且竖直朝向没有偏航`() {
        val f = frame(Quaterniond().rotateY(Math.PI / 4))
        val box = AABB(world.mc(), world.mc().add(8.0, 2.0, 1.0))
        val bounds = f.localBounds(box)
        assertEquals(9.0 / kotlin.math.sqrt(2.0), bounds.zsize, 1e-8)
        for (x in listOf(box.minX, box.maxX)) for (y in listOf(box.minY, box.maxY)) for (z in listOf(box.minZ, box.maxZ)) {
            assertTrue(bounds.inflate(1e-7).contains(f.toLocal(Vec3(x, y, z))))
        }
        assertNull(frame(Quaterniond().rotateX(Math.PI / 2)).yaw())
    }

    @Test
    fun `枢轴平移按相同局部点插值并拒绝跨传送扫掠`() {
        val old = frame()
        local.x += 3.0
        world.x += 3.15
        linear.z = -3.0
        val next = frame()
        assertTrue(next.continuousFrom(old))
        val mid = next.interpolate(old, 0.5)
        assertEquals(0.075, mid.toWorld(old.localPivot).x - old.worldPivot.x, 1e-9)
        assertEquals(-3.0, mid.velocity.z)
        assertSame(next, next.interpolate(old, 1.0))
        world.x += 32.0
        assertFalse(frame().continuousFrom(next))
    }

    @Test
    fun `Sable 甲板重心变化不会给静止的倾斜平台引入速度`() {
        val orientation = Quaterniond().rotateX(0.75).rotateZ(0.4)
        val pivot = Vector3d(local).add(0.5, -0.75, 2.0)
        val recorded = orientation.transform(Vector3d(0.5, -0.75, 2.0)).mul(20.0)
        val saved = Vector3d(recorded)
        assertEquals(0.0, sablePivotVelocity(recorded, pivot, local, orientation).length(), 1e-9)
        assertEquals(saved, recorded)
        recorded.add(linear)
        assertEquals(0.0, sablePivotVelocity(recorded, pivot, local, orientation).distance(linear), 1e-9)
    }

    @Test
    fun `高速子步按步首间隔预测同一枢轴`() {
        linear.x = 125.0
        val old = frame()
        for (step in 0..3) {
            val elapsed = step / 60.0
            world.x = old.worldPivot.x + linear.x * elapsed
            assertTrue(frame().continuousFrom(old, elapsed))
        }
        assertFalse(frame().continuousFrom(old, 0.0))
    }

    @Test
    fun `反作用含切向分量和力臂且同一批只能消费一次`() {
        val r = PlatformReactions()
        val f = frame()
        val arm = Vec3(2.0, 0.0, 0.0)
        r.add(f, arm, Vec3(0.0, -4.0, 1.0))
        r.add(frame(), arm, Vec3(0.0, -3.0, 2.0))
        r.add(f, arm, Vec3(Double.NaN, 0.0, 0.0))
        assertTrue(r.take("level", 0.05).isEmpty())
        r.publish()
        assertTrue(r.take("other", 0.05).isEmpty())
        val results = List(4) { CompletableFuture.supplyAsync { r.take("level", 0.05) } }.map { it.join() }
        val impulse = results.single { it.isNotEmpty() }.single()
        assertEquals(Vec3(0.0, -7.0, 3.0), impulse.linear)
        assertEquals(Vec3(0.0, -6.0, -14.0), impulse.angular)
        assertTrue(r.take("level", 0.05).isEmpty())
    }

    @Test
    fun `暂停积压和失效实例不能重放冲量`() {
        val r = PlatformReactions()
        val f = frame()
        r.add(f, Vec3.ZERO, Vec3(0.0, -1.0, 0.0))
        r.publish()
        r.add(f, Vec3.ZERO, Vec3(0.0, -2.0, 0.0))
        r.publish()
        assertTrue(r.take("level", Double.NaN).isEmpty())
        val split = r.take("level", 0.075)
        assertEquals(2, split.size)
        assertEquals(-1.0, split.first().linear.y, 1e-10)
        assertEquals(-1.0, split.last().linear.y, 1e-10)
        assertEquals(-1.0, r.take("level", 0.05).single().linear.y, 1e-10)
        assertTrue(r.take("level", 0.05).isEmpty())
        r.add(f, Vec3.ZERO, Vec3(0.0, -1.0, 0.0))
        r.publish()
        r.clear()
        assertTrue(r.take("level", 0.05).isEmpty())
    }
    @Test
    fun `二十赫兹稳态载荷在六十赫兹逐步领取且力和力矩守恒`() {
        val r = PlatformReactions()
        val dt = 1.0 / 60
        repeat(20) {
            r.add(frame(), Vec3(2.0, 0.0, 0.0), Vec3(0.0, -3.0, 0.0))
            r.publish()
            repeat(3) {
                val slice = r.take("level", dt).single()
                assertEquals(-60.0, slice.linear.y / dt, 1e-9)
                assertEquals(-120.0, slice.angular.z / dt, 1e-9)
            }
            assertTrue(r.take("level", dt).isEmpty())
        }
    }

    @Test
    fun `轻船按质量与局部惯量限幅并按身份撤销换绑目标`() {
        val r = PlatformReactions()
        val second = PlatformFrame.capture("level", "other", local, world, Quaterniond(), unit, linear, spin)!!
        r.add(frame(), Vec3.ZERO, Vec3(0.0, -100.0, 0.0))
        r.add(second, Vec3(2.0, 0.0, 0.0), Vec3(0.0, -100.0, 0.0))
        r.publish()
        r.retain(setOf(second.id))
        val sample = r.take("level", 0.05).single()
        assertTrue(sample.frame.samePlatform(second))
        val inertia = org.joml.Matrix3d().scaling(2.0, 1.0, 1.0)
        assertEquals(0.001, sample.scale(100.0, inertia, Quaterniond().rotateY(Math.PI / 2)), 1e-10)
        assertEquals(0.00015, sample.scale(0.01, inertia, Quaterniond()), 1e-10)
        assertEquals(0.0, sample.scale(Double.NaN, inertia, Quaterniond()), 1e-10)
        assertEquals(1.0, sample.scale(10000.0, org.joml.Matrix3d().scaling(0.00001), Quaterniond()), 1e-10)
        assertEquals(0.0, sample.scale(100.0, inertia, Quaterniond(), contactScale = 0.0))
        assertEquals(0.1, sample.scale(10000.0, org.joml.Matrix3d().scaling(0.00001), Quaterniond(), contactScale = 0.1), 1e-10)
        assertEquals(0.00015, sample.scale(0.01, inertia, Quaterniond(), contactScale = 0.1), 1e-10)
        assertEquals(0.0001, sample.scale(0.01, inertia, Quaterniond(), 1000.0, 0.1), 1e-10)
        assertEquals(0.001, sample.scale(100.0, inertia, Quaterniond(), 1000.0), 1e-10)
        assertEquals(0.00015, sample.scale(0.01, inertia, Quaterniond(), 1000.0), 1e-10)
    }

    @Test
    fun `超出四轮的积压只丢弃最早的整批`() {
        val r = PlatformReactions()
        for (index in 1..5) {
            r.add(frame(), Vec3.ZERO, Vec3(0.0, -index.toDouble(), 0.0))
            r.publish()
        }
        assertEquals(listOf(-2.0, -3.0, -4.0, -5.0), r.take("level", 0.3).map { it.linear.y })
    }
}
