package cn.solarmoon.spark_core.animation.renderer

import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.model.ModelPose
import cn.solarmoon.spark_core.animation.model.origin.FaceCulling
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.compat.accelerated_rendering.ARCompat
import cn.solarmoon.spark_core.compat.sodium.SodiumCompat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import org.joml.Matrix3f
import org.joml.Matrix4f

object ModelRenderHelper {
}

val tmpM4 = Matrix4f()
val tmpM3 = Matrix3f()

@JvmOverloads
fun OBone.render(
    pose: ModelPose,
    poseStack: PoseStack,
    buffer: VertexConsumer,
    packedLight: Int,
    packedOverlay: Int,
    color: Int,
    partialTick: Float,
    force: Boolean = false,
    skipAcceleration: Boolean = false // 是否跳过 AR/Sodium 加速管线（用于FBO等需要立即提交顶点的场景）
) {
    if (cubes.isEmpty() && mesh == null) return
    val position: Matrix4f
    val normal: Matrix3f
    if (pose.sourceOrigin.getBone(name) === this) {
        val cached = pose.renderTransform(this, partialTick) ?: return
        position = cached.position
        normal = cached.normal
    } else {
        // 外部传入的同名骨骼可能使用不同的父链，不能复用当前姿态的矩阵。
        if (!isVisibleAt(pose, partialTick)) return
        position = applyTransformWithParents(pose, tmpM4.identity(), partialTick)
        normal = applyNormalTransformWithParents(pose, tmpM3.identity(), partialTick)
    }

    // 同一份姿态可用于多个刚体或履带节，外部变换始终在提交时组合。
    val poseEntry = poseStack.last()
    val worldM4 = Matrix4f(poseEntry.pose()).mul(position)
    val worldM3 = Matrix3f(poseEntry.normal()).mul(normal)

    // AR 烘焙时会过滤无 UV 面，强制绘制必须走保留全部面的路径。
    if (!force && !skipAcceleration && ARCompat.IS_LOADED && ARCompat.renderBoneWithAR(
            this, worldM4, worldM3, buffer, packedLight, packedOverlay, color
        )
    ) {
        return
    }

    if (!ARCompat.IS_LOADED) {
        if (!force && !skipAcceleration && SodiumCompat.IS_LOADED && SodiumCompat.renderBone(
                this, worldM4, worldM3, buffer, packedLight, packedOverlay, color
            )
        ) return
        emit(worldM4, worldM3, buffer, packedLight, packedOverlay, color, force,
            if (force) null else FaceCulling.current(buffer))
        return
    }

    // 回退：逐个cube渲染（含ARCubeRenderer的cube级加速 + 传统立即模式）
    poseStack.pushPose()
    poseStack.mulPose(position)
    for (cube in cubes) {
        cube.renderVertexes(
            poseStack,
            buffer,
            packedLight,
            packedOverlay,
            color,
            force,
            skipAcceleration
        )
    }

    // Mesh 直接提交变换后的位置，不读取 PoseStack；底模与贴花使用相同的根变换。
    mesh?.renderVertexes(
        worldM4,
        worldM3,
        buffer,
        packedLight,
        packedOverlay,
        color,
        partialTick,
        force,
        skipAcceleration
    )
    poseStack.popPose()
}

/** 普通与 Sodium 只在最终写入时分流，整根骨骼共用本次绘制的视图和投影。 */
internal fun OBone.emit(
    position: Matrix4f, normal: Matrix3f, buffer: VertexConsumer,
    light: Int, overlay: Int, color: Int, force: Boolean, culling: FaceCulling?
) {
    if (!force) {
        bakedGeometry.emit(position, normal, buffer, light, overlay, color, culling)
        return
    }

    // 组装、命中回放等仍能独立使用原始方块。强制绘制还需要无 UV 面。
    for (i in cubes.indices) {
        cubes[i].emit(position, normal, buffer, light, overlay, color, true, null)
    }
    mesh?.emit(position, normal, buffer, light, overlay, color, null)
}

@JvmOverloads
fun OModel.render(
    iBones: ModelPose,
    poseStack: PoseStack,
    buffer: VertexConsumer,
    packedLight: Int,
    packedOverlay: Int,
    color: Int,
    partialTick: Float,
    force: Boolean = false,
    skipAcceleration: Boolean = false
) {
    bones.values.forEach {
        it.render(
            iBones,
            poseStack,
            buffer,
            packedLight,
            packedOverlay,
            color,
            partialTick,
            force,
            skipAcceleration
        )
    }
}


fun IAnimatable<*>.render(
    poseStack: PoseStack,
    buffer: VertexConsumer,
    packedLight: Int,
    packedOverlay: Int,
    color: Int,
    partialTick: Float
) {
    this.modelController.model?.let {
        it.origin.render(
            it.pose,
            poseStack,
            buffer,
            packedLight,
            packedOverlay,
            color,
            partialTick
        )
    }
}
