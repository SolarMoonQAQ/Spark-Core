package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.physics.level.PhysicsSpaceBounds
import com.jme3.bullet.CollisionConfiguration
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.PhysicsTickListener
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.bullet.util.NativeLibrary
import com.simsilica.mathd.Vec3d
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class CreateContraptionKinematicCarryTest {

    private val fixedDt = 1f / 60f
    private val substepsPerMcTick = 3

    private fun createSpace(): PhysicsSpace = PhysicsSpace(
        PhysicsSpaceBounds.min(),
        PhysicsSpaceBounds.max(),
        PhysicsSpace.BroadphaseType.DBVT,
        NativeLibrary.countThreads(),
        CollisionConfiguration(8192, 1)
    )

    private fun attachStepper(
        space: PhysicsSpace,
        deck: PhysicsRigidBody,
        syncState: CreateContraptionSyncState,
        stepper: ContraptionKinematicStepper
    ) {
        space.addTickListener(object : PhysicsTickListener {
            override fun prePhysicsTick(space: PhysicsSpace, timeStep: Float) {
                val snap = syncState.latestSnapshot ?: return
                stepper.step(deck, snap, timeStep)
            }

            override fun physicsTick(space: PhysicsSpace, timeStep: Float) = Unit
        })
    }

    @Test
    fun `horizontal translating kinematic deck carries resting dynamic body`() {
        val space = createSpace()
        val syncState = CreateContraptionSyncState()
        val stepper = ContraptionKinematicStepper()

        val deck = PhysicsRigidBody(BoxCollisionShape(4f, 0.5f, 4f), 0f).apply {
            isKinematic = true
            friction = 0.8f
        }
        val cargo = PhysicsRigidBody(BoxCollisionShape(0.8f, 0.5f, 1.2f), 1000f).apply {
            friction = 1.2f
            setPhysicsLocationDp(Vec3d(0.0, 1.05, 0.0))
        }

        syncState.updateLastTransform(Vec3(0.0, 0.0, 0.0), 0f, 0f, 0f, 0f)
        stepper.applyInitial(deck, syncState.latestSnapshot!!)
        space.addCollisionObject(deck)
        space.addCollisionObject(cargo)
        attachStepper(space, deck, syncState, stepper)

        // Settle 0.5s (10 MC ticks)
        repeat(10) {
            syncState.updateLastTransform(Vec3(0.0, 0.0, 0.0), 0f, 0f, 0f, 0f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val startDeckX = deck.getPhysicsLocationDp(Vec3d()).x
        val startCargoX = cargo.getPhysicsLocationDp(Vec3d()).x

        // Accelerate smoothly to 8 m/s along +X over 20 ticks (8 m/s^2, below static friction limit 0.8*1.2*9.81),
        // then cruise 30 ticks (~16m total)
        var deckX = 0.0
        for (tick in 1..50) {
            val speed = if (tick <= 20) 8.0 * (tick / 20.0) else 8.0
            deckX += speed * CreateContraptionSyncState.MC_TICK_SECONDS
            syncState.updateLastTransform(Vec3(deckX, 0.0, 0.0), 0f, 0f, 0f, 0f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val endDeck = deck.getPhysicsLocationDp(Vec3d())
        val endCargo = cargo.getPhysicsLocationDp(Vec3d())
        val deckDeltaX = endDeck.x - startDeckX
        val cargoDeltaX = endCargo.x - startCargoX

        assertTrue(deckDeltaX > 15.0, "Deck did not travel expected distance: $deckDeltaX")
        assertTrue(
            abs(cargoDeltaX - deckDeltaX) < 1.0,
            "Cargo failed to ride deck: deckDeltaX=$deckDeltaX, cargoDeltaX=$cargoDeltaX"
        )
        assertTrue(endCargo.y in 0.85..1.25, "Cargo did not remain supported on deck: y=${endCargo.y}")
    }

    @Test
    fun `rotating kinematic deck carries off-center dynamic body`() {
        val space = createSpace()
        val syncState = CreateContraptionSyncState()
        val stepper = ContraptionKinematicStepper()

        val deck = PhysicsRigidBody(BoxCollisionShape(4f, 0.5f, 4f), 0f).apply {
            isKinematic = true
            friction = 0.8f
        }
        val cargo = PhysicsRigidBody(BoxCollisionShape(0.6f, 0.4f, 0.6f), 500f).apply {
            friction = 1.2f
            setPhysicsLocationDp(Vec3d(2.5, 0.95, 0.0))
        }

        syncState.updateLastTransform(Vec3.ZERO, 0f, 0f, 0f, 0f)
        stepper.applyInitial(deck, syncState.latestSnapshot!!)
        space.addCollisionObject(deck)
        space.addCollisionObject(cargo)
        attachStepper(space, deck, syncState, stepper)

        repeat(10) {
            syncState.updateLastTransform(Vec3.ZERO, 0f, 0f, 0f, 0f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val startPos = cargo.getPhysicsLocationDp(Vec3d())
        val startAngle = atan2(-startPos.z, startPos.x)

        val yawSpeedDegPerSec = Math.toDegrees(0.6)
        var yawDeg = 0.0
        repeat(30) { // 1.5s => ~0.9 rad (~51.6 deg)
            yawDeg += yawSpeedDegPerSec * CreateContraptionSyncState.MC_TICK_SECONDS
            syncState.updateLastTransform(Vec3.ZERO, 0f, yawDeg.toFloat(), 0f, 0f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val endPos = cargo.getPhysicsLocationDp(Vec3d())
        val endAngle = atan2(-endPos.z, endPos.x)
        val deltaAngleRad = endAngle - startAngle
        val expectedRad = Math.toRadians(yawDeg)

        assertTrue(
            abs(deltaAngleRad - expectedRad) < 0.25,
            "Cargo did not rotate with deck: expectedRad=$expectedRad, actualRad=$deltaAngleRad"
        )
        assertTrue(endPos.y in 0.75..1.15, "Cargo did not stay on rotating deck: y=${endPos.y}")
    }

    @Test
    fun `clamped extrapolation zeros kinematic velocity when snapshots stall`() {
        val space = createSpace()
        val syncState = CreateContraptionSyncState()
        val stepper = ContraptionKinematicStepper()

        val deck = PhysicsRigidBody(BoxCollisionShape(4f, 0.5f, 4f), 0f).apply {
            isKinematic = true
            friction = 0.8f
        }
        val cargo = PhysicsRigidBody(BoxCollisionShape(0.8f, 0.5f, 1.2f), 1000f).apply {
            friction = 1.2f
            setPhysicsLocationDp(Vec3d(0.0, 1.05, 0.0))
        }

        syncState.updateLastTransform(Vec3.ZERO, 0f, 0f, 0f, 0f)
        stepper.applyInitial(deck, syncState.latestSnapshot!!)
        space.addCollisionObject(deck)
        space.addCollisionObject(cargo)
        attachStepper(space, deck, syncState, stepper)

        var deckX = 0.0
        repeat(10) {
            deckX += 8.0 * CreateContraptionSyncState.MC_TICK_SECONDS
            syncState.updateLastTransform(Vec3(deckX, 0.0, 0.0), 0f, 0f, 0f, 0f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        // Stop sending new snapshots for 1.5s (90 substeps) so extrapolation clamps and friction stops the cargo.
        // Note: PhysicsRigidBody.getLinearVelocityDp asserts isDynamic() under -ea, so verify zero deck velocity
        // directly through Bullet's contact friction stopping the cargo relative to the stalled deck.
        repeat(90) { space.update(fixedDt, 0) }

        val cargoVelAfterStall = cargo.getLinearVelocityDp(Vec3d())
        assertTrue(
            abs(cargoVelAfterStall.x) < 0.2,
            "Cargo did not come to rest after deck snapshot stall: vel=$cargoVelAfterStall"
        )

        val cargoPosAfterStall = cargo.getPhysicsLocationDp(Vec3d())
        val deckPosAfterStall = deck.getPhysicsLocationDp(Vec3d())
        assertTrue(
            abs(cargoPosAfterStall.x - deckPosAfterStall.x) < 3.5,
            "Cargo slid off after stall: deckX=${deckPosAfterStall.x}, cargoX=${cargoPosAfterStall.x}"
        )
    }

    @Test
    fun `sloped yawed deck with secondYRotation stays aligned and carries body uphill`() {
        val space = createSpace()
        val syncState = CreateContraptionSyncState()
        val stepper = ContraptionKinematicStepper()

        val deck = PhysicsRigidBody(BoxCollisionShape(4f, 0.5f, 4f), 0f).apply {
            isKinematic = true
            friction = 0.9f
        }
        val pitchDeg = 15f
        val pitchRad = Math.toRadians(pitchDeg.toDouble())
        // With yRot = 0, zRot = 15, secondYRot = -90:
        // local +X maps to world (0, sin(15°), cos(15°)), so deck slopes upward along +Z.
        val cargo = PhysicsRigidBody(BoxCollisionShape(0.7f, 0.4f, 0.9f), 800f).apply {
            friction = 1.4f
            setPhysicsLocationDp(Vec3d(0.0, 1.0, 0.0))
        }

        syncState.updateLastTransform(Vec3.ZERO, 0f, 0f, pitchDeg, -90f)
        stepper.applyInitial(deck, syncState.latestSnapshot!!)
        cargo.setPhysicsRotation(syncState.latestSnapshot!!.rotation.let {
            com.jme3.math.Quaternion(it.x, it.y, it.z, it.w)
        })
        space.addCollisionObject(deck)
        space.addCollisionObject(cargo)
        attachStepper(space, deck, syncState, stepper)

        repeat(10) {
            syncState.updateLastTransform(Vec3.ZERO, 0f, 0f, pitchDeg, -90f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val startCargo = cargo.getPhysicsLocationDp(Vec3d())
        var deckPos = Vec3.ZERO
        val stepDist = 4.0 * CreateContraptionSyncState.MC_TICK_SECONDS
        val dir = Vec3(0.0, sin(pitchRad), cos(pitchRad))

        repeat(30) { // 1.5s => 6.0m uphill
            deckPos = deckPos.add(dir.scale(stepDist))
            syncState.updateLastTransform(deckPos, 0f, 0f, pitchDeg, -90f)
            repeat(substepsPerMcTick) { space.update(fixedDt, 0) }
        }

        val endCargo = cargo.getPhysicsLocationDp(Vec3d())
        val deltaY = endCargo.y - startCargo.y
        val deltaZ = endCargo.z - startCargo.z

        assertTrue(deltaY > 0.8, "Cargo did not climb uphill with sloped deck: deltaY=$deltaY, deltaZ=$deltaZ")
        assertTrue(deltaZ > 3.5, "Cargo did not move along +Z with sloped deck: deltaY=$deltaY, deltaZ=$deltaZ")
    }
}
