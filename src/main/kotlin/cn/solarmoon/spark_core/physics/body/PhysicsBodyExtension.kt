package cn.solarmoon.spark_core.physics.body

import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.level.PhysicsWorld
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

/**
 * 物理线程订阅本刚体的求解后接触，覆盖普通地形、移动平台和其他响应碰撞的刚体。
 * @param handler 每个接触点在刚体 POST 前调用一次。流形点仅在回调内只读，跨步使用须复制所需值。
 * @return 在物理线程调用 dispose() 退订。回调内可用 physicsLevel.submitImmediateTask(PPhase.POST) 延后退订或摘除刚体。
 */
fun PhysicsCollisionObject.onCollideSolved(handler: InlineEventConsumer<PhysicsBodyEvent.Collide.Solved>): Subscription {
    // PRE 任务可能在本步成员遍历结束后给已入世的刚体注册监听。
    if (hasAssignedNativeObject()) (collisionSpace as? PhysicsWorld)?.needsSolvedEvents = true
    return onEvent(handler)
}

/** 物理线程按实际监听列表判断需求，最后一个监听器退订后列表可能为空。 */
internal val PhysicsCollisionObject.hasSolvedListeners: Boolean
    get() = !eventHandlers[PhysicsBodyEvent.Collide.Solved::class].isNullOrEmpty()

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
