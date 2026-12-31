package cn.solarmoon.spark_core.compat.create

import net.minecraft.world.phys.Vec3
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class CreateContraptionSyncStateTest {

    @Test
    fun `同刻重复采样共用上一刻基准并按实际间隔计算差分`() {
        val state = CreateContraptionSyncState()
        fun sample(tick: Long, x: Double) {
            state.updateLastTransform(Vec3(x, 0.0, 0.0), 0f, x.toFloat() * 3f, 0f, 0f, tick)
        }
        sample(1, 0.5)
        sample(1, 1.0)
        assertEquals(Vec3.ZERO, state.latestSnapshot!!.linearVelocity)
        sample(2, 1.25)
        sample(2, 2.0)
        assertEquals(20.0, state.latestSnapshot!!.linearVelocity.x, 1e-6)
        assertEquals(Math.PI / 3, state.latestSnapshot!!.angularVelocityRad.y, 1e-5)
        sample(5, 5.0)
        assertEquals(20.0, state.latestSnapshot!!.linearVelocity.x, 1e-6)
        assertEquals(Math.PI / 3, state.latestSnapshot!!.angularVelocityRad.y, 1e-5)
        sample(0, 0.0)
        assertEquals(Vec3.ZERO, state.latestSnapshot!!.linearVelocity)
    }

    @Test
    fun `first update publishes zero linear and angular velocity at non-zero origin`() {
        val state = CreateContraptionSyncState()
        state.updateLastTransform(Vec3(100.0, 64.0, -200.0), 15f, 90f, -10f, 30f)

        val snap = state.latestSnapshot
        assertNotNull(snap)
        snap!!
        assertEquals(Vec3(100.0, 64.0, -200.0), snap.position)
        assertEquals(0.0, snap.linearVelocity.x, 1e-6)
        assertEquals(0.0, snap.linearVelocity.y, 1e-6)
        assertEquals(0.0, snap.linearVelocity.z, 1e-6)
        assertEquals(0f, snap.angularVelX, 1e-5f)
        assertEquals(0f, snap.angularVelY, 1e-5f)
        assertEquals(0f, snap.angularVelZ, 1e-5f)
    }

    @Test
    fun `subsequent update uses fixed mc tick step independent of wall clock`() {
        val state = CreateContraptionSyncState()
        state.updateLastTransform(Vec3(10.0, 64.0, 20.0), 0f, 0f, 0f, 0f)
        Thread.sleep(10)
        state.updateLastTransform(Vec3(10.0, 64.25, 20.0), 0f, 0f, 0f, 45f)

        val snap = state.latestSnapshot!!
        assertEquals(0.0, snap.linearVelocity.x, 1e-6)
        assertEquals(5.0, snap.linearVelocity.y, 1e-6)
        assertEquals(0.0, snap.linearVelocity.z, 1e-6)
        assertEquals(0f, snap.angularVelZ, 1e-5f)
    }

    @Test
    fun `angle wraparound computes shortest-arc angular velocity`() {
        val state = CreateContraptionSyncState()
        state.updateLastTransform(Vec3.ZERO, 0f, 355f, 0f, 0f)
        state.updateLastTransform(Vec3.ZERO, 0f, 5f, 0f, 0f)

        val snap = state.latestSnapshot!!
        assertEquals(200f, snap.angularVelY, 1e-3f)

        state.updateLastTransform(Vec3.ZERO, 0f, 355f, 0f, 0f)
        val reverseSnap = state.latestSnapshot!!
        assertEquals(-200f, reverseSnap.angularVelY, 1e-3f)
    }

    @Test
    fun `reset restores first-tick zero-velocity semantics`() {
        val state = CreateContraptionSyncState()
        state.updateLastTransform(Vec3(0.0, 64.0, 0.0), 0f, 0f, 0f, 0f)
        state.updateLastTransform(Vec3(0.0, 65.0, 0.0), 0f, 10f, 0f, 0f)
        state.reset()
        state.updateLastTransform(Vec3(500.0, 80.0, -300.0), 20f, 45f, 5f, 0f)

        val snap = state.latestSnapshot!!
        assertEquals(Vec3.ZERO, snap.linearVelocity)
        assertEquals(0f, snap.angularVelX, 1e-5f)
        assertEquals(0f, snap.angularVelY, 1e-5f)
        assertEquals(0f, snap.angularVelZ, 1e-5f)
    }

    @Test
    fun `composeRotation matches Create Y2 Z Y X order`() {
        val x = 12f
        val y = 37f
        val z = -18f
        val y2 = -75f
        val q = CreateContraptionSyncState.composeRotation(x, y, z, y2)

        val local = Vector3f(1.5f, -0.5f, 2.25f)
        val actual = q.transform(Vector3f(local))

        val expected = Vector3f(local)
        Quaternionf().rotateX(Math.toRadians(x.toDouble()).toFloat()).transform(expected)
        Quaternionf().rotateY(Math.toRadians(y.toDouble()).toFloat()).transform(expected)
        Quaternionf().rotateZ(Math.toRadians(z.toDouble()).toFloat()).transform(expected)
        Quaternionf().rotateY(Math.toRadians(y2.toDouble()).toFloat()).transform(expected)

        assertEquals(expected.x, actual.x, 1e-5f)
        assertEquals(expected.y, actual.y, 1e-5f)
        assertEquals(expected.z, actual.z, 1e-5f)
    }

    @Test
    fun `train transitioning from flat to slope produces no false yaw velocity spike`() {
        val state = CreateContraptionSyncState()
        // Flat train: pitch = 0, yaw = 90, yawOffset = 180 -> yRot = 90, zRot = 0, secondYRot = 0
        state.updateLastTransform(Vec3.ZERO, 0f, 90f, 0f, 0f)
        // Entering slope: pitch = 10, yaw = 90, yawOffset = 180 -> yRot = 180, zRot = 10, secondYRot = -90
        state.updateLastTransform(Vec3.ZERO, 0f, 180f, 10f, -90f)

        val snap = state.latestSnapshot!!
        val expectedSpeedRad = Math.toRadians(10.0) / CreateContraptionSyncState.MC_TICK_SECONDS
        assertTrue(abs(snap.angularVelocityRad.y) < 1e-4, "Unexpected yaw velocity spike: ${snap.angularVelocityRad}")
        assertEquals(-expectedSpeedRad, snap.angularVelocityRad.x, 1e-4)
        assertEquals(0.0, snap.angularVelocityRad.z, 1e-4)
    }

    @Test
    fun `integrateWorldRotation recovers target orientation over one mc tick`() {
        val state = CreateContraptionSyncState()
        state.updateLastTransform(Vec3.ZERO, 0f, 90f, 0f, 0f)
        val prevRot = state.latestSnapshot!!.rotation
        state.updateLastTransform(Vec3.ZERO, 0f, 180f, 10f, -90f)
        val currSnap = state.latestSnapshot!!

        val integrated = CreateContraptionSyncState.integrateWorldRotation(
            prevRot,
            currSnap.angularVelocityRad,
            CreateContraptionSyncState.MC_TICK_SECONDS.toFloat()
        )
        val dot = abs(integrated.dot(currSnap.rotation))
        assertEquals(1f, dot, 1e-5f)
    }
}
