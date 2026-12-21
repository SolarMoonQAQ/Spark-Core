package cn.solarmoon.spark_core.compat.accelerated_rendering

import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OCube
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.renderer.RenderType
import net.neoforged.fml.ModList
import org.joml.Matrix3f
import org.joml.Matrix4f
import java.util.function.Consumer

object ARCompat {
    const val MOD_ID = "acceleratedrendering"
    var IS_LOADED = false

    fun init() {
        IS_LOADED = ModList.get().isLoaded(MOD_ID)
    }

    /**
     * 在客户端渲染线程用独立的 AR 批次绘制纯色 HUD 骨骼。返回前完成提交，沿用调用方的裁剪与投影。
     * @param type 双面 POSITION_COLOR 四边形图层，须允许半透明面按批次顺序混合
     * @param draw 同步写入骨骼的回调，缓冲仅在回调内有效
     * @return 已调用回调时返回 true。返回 false 时调用方应使用普通绘制路径
     */
    fun tryDrawHudBones(type: RenderType, draw: Consumer<VertexConsumer>): Boolean =
        IS_LOADED && ARCompatImpl.tryDrawHudBones(type, draw)

    /** Cube级加速渲染入口 */
    fun renderCubeWithAR(
        cube: OCube,
        poseStack: PoseStack,
        buffer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean {
        return ARCompatImpl.renderCubeWithAR(cube, poseStack, buffer, light, overlay, color)
    }

    /** 骨骼级加速渲染入口 —— 将整个骨骼合批渲染 */
    fun renderBoneWithAR(
        bone: OBone,
        transform: Matrix4f,
        normal: Matrix3f,
        buffer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int
    ): Boolean {
        return ARCompatImpl.renderBoneWithAR(bone, transform, normal, buffer, light, overlay, color)
    }
}
