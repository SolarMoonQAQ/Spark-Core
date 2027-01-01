package cn.solarmoon.spark_core.physics.body

import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms
import cn.solarmoon.spark_core.physics.platform.PlatformSurface
import cn.solarmoon.spark_core.util.CancellableEvent
import cn.solarmoon.spark_core.util.InlineEvent
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.math.Vector3f

abstract class PhysicsBodyEvent: InlineEvent {

    abstract class Collide(
        val o1: PhysicsCollisionObject,
        val o2: PhysicsCollisionObject,
    ): PhysicsBodyEvent() {
        abstract val o1Point: ReadOnlyManifoldPoint
        abstract val o2Point: ReadOnlyManifoldPoint

        class Pre(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            override val o1Point: ManifoldPoint,
            override val o2Point: ManifoldPoint,
            override var canceled: Boolean = false,
        ): Collide(o1, o2), CancellableEvent

        class Started(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            override val o1Point: ManifoldPoint,
            override val o2Point: ManifoldPoint,
        ): Collide(o1, o2)

        class Processed(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            override val o1Point: ManifoldPoint,
            override val o2Point: ManifoldPoint,
        ): Collide(o1, o2)

        /**
         * 物理线程在约束求解后、刚体 POST 前逐点分发。o1 是订阅方，o2 是对方。
         * 两侧流形点只在回调内可读。法向冲量可为零，受力方向取 o2Point 的外法线。
         */
        class Solved(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            override val o1Point: ReadOnlyManifoldPoint,
            override val o2Point: ReadOnlyManifoldPoint,
        ): Collide(o1, o2) {
            val selfPoint get() = o1Point
            val otherPoint get() = o2Point
            val otherSurface: PlatformSurface? get() = MovingPlatforms.surfaceOf(o2)
            val normalImpulse: Float get() = o1Point.appliedImpulse

            /**
             * 物理线程读取对方指向订阅方的世界单位法线。
             * @param store 复用的输出向量
             * @return 写入后的 store
             */
            @JvmOverloads
            fun getNormalOnSelf(store: Vector3f = Vector3f()): Vector3f = o2Point.getNormalWorld(store)

            /**
             * 物理线程合成施加给订阅方的世界线冲量，法向和两个切向均按订阅侧取向。
             * @param store 可复用的输出向量，单位为 N·s
             * @return 写入后的 store，不含滚动和旋转摩擦力矩
             */
            @JvmOverloads
            fun getImpulseOnSelf(store: Vector3f = Vector3f()): Vector3f {
                getNormalOnSelf(store).multLocal(normalImpulse)
                val sign = if (o1Point.index == 0) 1f else -1f
                val first = o1Point.appliedImpulseLateral1
                if (first != 0f) {
                    val x = store.x
                    val y = store.y
                    val z = store.z
                    o1Point.getLateralFrictionDir1(store).multLocal(sign * first).addLocal(x, y, z)
                }
                val second = o1Point.appliedImpulseLateral2
                if (second != 0f) {
                    val x = store.x
                    val y = store.y
                    val z = store.z
                    o1Point.getLateralFrictionDir2(store).multLocal(sign * second).addLocal(x, y, z)
                }
                return store
            }
        }

        class Ended(
            o1: PhysicsCollisionObject,
            o2: PhysicsCollisionObject,
            override val o1Point: ManifoldPoint,
            override val o2Point: ManifoldPoint,
        ): Collide(o1, o2)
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
