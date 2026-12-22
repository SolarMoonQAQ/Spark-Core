package cn.solarmoon.spark_core.physics.visualizer

import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.mesh.BoxShapeMesh
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.collision.shapes.CollisionShape
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import java.awt.Color

class BoxVisualizer: ShapeVisualizer {

    val mesh = BoxShapeMesh()

    override fun render(
        level: PhysicsLevel,
        body: PhysicsCollisionObject,
        transform: Matrix4f,
        shape: CollisionShape,
        mc: Minecraft,
        camPos: Vec3,
        poseStack: PoseStack,
        bufferSource: MultiBufferSource,
        partialTicks: Float
    ) {
        if (shape is BoxCollisionShape) {
            val mesh = mesh.update(shape)
            val buffer = bufferSource.getBuffer(RenderType.lines())
            val edges = mesh.edgesOrder
            val pose = poseStack.last()
            val poseMatrix = pose.pose()
            val normalMatrix = pose.normal()
            for (i in edges.indices step 2) {
                val from = mesh.getWorldVertexPosition(edges[i], transform)
                val to = mesh.getWorldVertexPosition(edges[i+1], transform)
                val normal = to.sub(from, Vector3f()).normalize()
                val color = if (body.isColliding) Color.RED.rgb else Color.WHITE.rgb
                val a = (color ushr 24) and 0xFF
                val r = (color ushr 16) and 0xFF
                val g = (color ushr 8) and 0xFF
                val b = color and 0xFF
                buffer.vertex(poseMatrix, from.x, from.y, from.z).color(r, g, b, a).normal(normalMatrix, normal.x, normal.y, normal.z).endVertex()
                buffer.vertex(poseMatrix, to.x, to.y, to.z).color(r, g, b, a).normal(normalMatrix, normal.x, normal.y, normal.z).endVertex()
            }
        }
    }

}