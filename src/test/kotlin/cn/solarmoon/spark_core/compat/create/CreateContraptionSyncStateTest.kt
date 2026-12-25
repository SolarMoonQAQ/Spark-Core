package cn.solarmoon.spark_core.compat.create

import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

class CreateContraptionSyncStateTest {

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
        assertEquals(200f, snap.angularVelY, 1e-4f)

        state.updateLastTransform(Vec3.ZERO, 0f, 355f, 0f, 0f)
        val reverseSnap = state.latestSnapshot!!
        assertEquals(-200f, reverseSnap.angularVelY, 1e-4f)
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
}
