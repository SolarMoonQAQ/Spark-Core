package cn.solarmoon.spark_core.physics

import com.jme3.bullet.RotationOrder
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.joints.New6Dof
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Matrix3f
import com.jme3.math.Vector3f
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class New6DofRotationOrderTest {
    @Test
    fun rotationOrderMatchesNativeAfterEachChange() {
        val body = PhysicsRigidBody(SphereCollisionShape(0.5f), 1f)
        val joint = New6Dof(body, Vector3f(), Vector3f(), Matrix3f(), Matrix3f(), RotationOrder.XYZ)
        for (order in RotationOrder.values() + RotationOrder.XYZ) {
            joint.setRotationOrder(order)
            assertTrue(joint.checkRotationOrder(), "Native order differs from Java for $order")
            assertEquals(order, joint.getRotationOrder())
        }
    }
}
