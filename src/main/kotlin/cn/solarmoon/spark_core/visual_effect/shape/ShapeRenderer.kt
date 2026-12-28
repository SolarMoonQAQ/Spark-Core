package cn.solarmoon.spark_core.visual_effect.shape

import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.stateOf
import cn.solarmoon.spark_core.physics.level.ClientPhysicsLevel
import cn.solarmoon.spark_core.physics.visualizer.ShapeVisualizerRegistry
import cn.solarmoon.spark_core.util.lerp
import cn.solarmoon.spark_core.util.toMatrix4f
import cn.solarmoon.spark_core.visual_effect.CustomDebugRenderer
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f

class ShapeRenderer : CustomDebugRenderer() {

    override fun render(
        mc: Minecraft,
        camPos: Vec3,
        poseStack: PoseStack,
        bufferSource: MultiBufferSource,
        partialTicks: Float
    ) {
        val level = mc.level ?: return
        if (!mc.entityRenderDispatcher.shouldRenderHitBoxes()) return
        poseStack.pushPose()
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z)
        /**
         * 获取客户端物理层级并遍历所有物理对象
         * 过滤条件：仅渲染碰撞组不为0或属于方块碰撞组的对象
         */
        val physLevel = level.physicsLevel as ClientPhysicsLevel
        physLevel.world.forEachCollisionObject { body ->
            if (body.collisionGroup == CollisionGroups.NONE || (body.collideWithGroups == CollisionGroups.NONE && !body.shouldShowDebugBoxWhenNonColldeWith)) return@forEachCollisionObject
            val shape = body.collisionShape
            val state = stateOf(body)
            val transform = state.lastTransform.lerp(state.transform, partialTicks).toTransformMatrix().toMatrix4f()
            /**
             * 处理复合形状的子元素渲染
             * 对每个子元素应用独立变换矩阵并递归调用渲染
             */
            if (shape is CompoundCollisionShape) {
                shape.listChildren().forEach {
                    val visualizer = ShapeVisualizerRegistry.getVisualizer(it.shape) ?: return@forEach
                    val childTransform = it.copyTransform(null).toTransformMatrix().toMatrix4f()
                    val finalMatrix = transform.mul(childTransform, Matrix4f())
                    visualizer.render(
                        physLevel,
                        body,
                        finalMatrix,
                        it.shape,
                        mc,
                        camPos,
                        poseStack,
                        bufferSource,
                        partialTicks
                    )
                }
            } else {
                /**
                 * 单独形状的直接渲染流程
                 * 使用注册的可视化器执行最终绘制操作
                 */
                val visualizer = ShapeVisualizerRegistry.getVisualizer(shape) ?: return@forEachCollisionObject
                visualizer.render(physLevel, body, transform, shape, mc, camPos, poseStack, bufferSource, partialTicks)
            }
        }
        poseStack.popPose()
    }

}
