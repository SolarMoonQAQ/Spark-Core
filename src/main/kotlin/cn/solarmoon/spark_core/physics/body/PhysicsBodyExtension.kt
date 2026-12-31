package cn.solarmoon.spark_core.physics.body

import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.toBVector3f
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.*
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.objects.PhysicsRigidBody
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import org.joml.Vector3f


fun stateOf(collisionObject: PhysicsCollisionObject): PhysicsBodyState = collisionObject.bodyState

var PhysicsCollisionObject.owner: PhysicsHost?
    get() = userObject as? PhysicsHost
    set(value) {
        val previous = owner
        val event = triggerEvent(PhysicsBodyEvent.OwnerChanged(previous, value))
        val value = event.newOwner
        if (previous !== value && previous is RigidBodyEntity && previous.body === this) {
            previous.movingTerrainControlled = false
        }
        value?.let {
            it.allPhysicsBodies[name] = this
        } ?: owner?.allPhysicsBodies?.remove(name)
        userObject = value
    }

fun Level.addPhysicsBody(body: PhysicsCollisionObject) {
    physicsLevel.apply {
        submitImmediateTask {
            if (!body.isInWorld)
                world.addCollisionObject(body)
        }
    }
}

fun Level.removePhysicsBody(body: PhysicsCollisionObject) {
    physicsLevel.apply {
        submitImmediateTask {
            body.owner = null
            if (body.isInWorld)
                world.removeCollisionObject(body)
        }
    }
}

private val subs = mutableMapOf<PhysicsCollisionObject, Subscription>()

fun PhysicsCollisionObject.onCollideStarted(handler: (PhysicsBodyEvent.Collide.Started) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.Collide.Started> { event ->
        handler(event)
    }
}

fun PhysicsCollisionObject.onCollideProcessed(handler: (PhysicsBodyEvent.Collide.Processed) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.Collide.Processed> { event ->
        handler(event)
    }
}

fun PhysicsCollisionObject.onCollideEnded(handler: (PhysicsBodyEvent.Collide.Ended) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.Collide.Ended> { event ->
        handler(event)
    }
}

fun PhysicsCollisionObject.onCollidePre(handler: (PhysicsBodyEvent.Collide.Pre) -> Boolean): Subscription {
    return onEvent<PhysicsBodyEvent.Collide.Pre> { event ->
        // 调用处理器，得到返回值（true=继续，false=取消）
        val shouldCancel = !handler(event)   // 返回 true 表示允许碰撞，false 表示取消
        if (shouldCancel) {
            event.canceled = true
        }
    }
}

fun PhysicsCollisionObject.onTick(handler: (PhysicsBodyEvent.Tick) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.Tick> { event ->
        handler(event)
    }
}

fun PhysicsCollisionObject.onPrePhysicsTick(handler: (PhysicsBodyEvent.PhysicsTick.Pre) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.PhysicsTick.Pre> { event ->
        handler(event)
    }
}

fun PhysicsCollisionObject.onPostPhysicsTick(handler: (PhysicsBodyEvent.PhysicsTick.Post) -> Unit): Subscription {
    return onEvent<PhysicsBodyEvent.PhysicsTick.Post> { event ->
        handler(event)
    }
}

fun PhysicsRigidBody.attachToEntity(entity: Entity, offset: Vector3f = Vector3f()) {
    detach()
    subs[this] = onEvent<PhysicsBodyEvent.Tick> {
        // 实体的绝对位置本来就是 double（MC Vec3），这里走 Dp 写入，避免中途被窄化成 float（决策 D4）
        setPhysicsLocationDp(entity.boundingBox.center.add(offset.toVec3()).toVec3d())
    }
}

fun PhysicsRigidBody.detach() {
    subs[this]?.dispose()
}
