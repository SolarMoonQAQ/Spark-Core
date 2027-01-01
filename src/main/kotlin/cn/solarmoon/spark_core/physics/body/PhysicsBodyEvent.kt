package cn.solarmoon.spark_core.physics.body

import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.util.CancellableEvent
import cn.solarmoon.spark_core.util.InlineEvent
import com.jme3.bullet.collision.PhysicsCollisionObject

abstract class PhysicsBodyEvent: InlineEvent {

    abstract class Collide(
        val o1: PhysicsCollisionObject,
        val o2: PhysicsCollisionObject,
        val o1Point: ManifoldPoint,
        val o2Point: ManifoldPoint,
    ): PhysicsBodyEvent() {
        class Pre(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            o1Point: ManifoldPoint,
            o2Point: ManifoldPoint,
            override var canceled: Boolean = false,
        ): Collide(o1, o2, o1Point, o2Point), CancellableEvent

        class Started(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            o1Point: ManifoldPoint,
            o2Point: ManifoldPoint,
        ): Collide(o1, o2, o1Point, o2Point)

        class Processed(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            o1Point: ManifoldPoint,
            o2Point: ManifoldPoint,
        ): Collide(o1, o2, o1Point, o2Point)

        /**
         * 物理线程在约束求解后、刚体 POST 前逐点分发。o1 是订阅方，o2 是对方。
         * 两侧流形点只在回调内可读。法向冲量可为零，受力方向取 o2Point 的外法线。
         */
        class Solved(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            o1Point: ManifoldPoint,
            o2Point: ManifoldPoint,
        ): Collide(o1, o2, o1Point, o2Point)

        class Ended(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            o1Point: ManifoldPoint,
            o2Point: ManifoldPoint,
        ): Collide(o1, o2, o1Point, o2Point)
    }

    class AddToWorld: PhysicsBodyEvent()

    object Tick: PhysicsBodyEvent()

    abstract class PhysicsTick: PhysicsBodyEvent() {
        class Pre: PhysicsTick()
        class Post: PhysicsTick()
    }

    class OwnerChanged(
        val originOwner: PhysicsHost?,
        val originNewOwner: PhysicsHost?,
    ): PhysicsBodyEvent() {
        var newOwner: PhysicsHost? = originNewOwner
    }

}
