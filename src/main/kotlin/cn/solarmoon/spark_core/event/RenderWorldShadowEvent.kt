package cn.solarmoon.spark_core.event

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.world.phys.Vec3
import net.neoforged.bus.api.Event

/**
 * 客户端不透明物体的阴影绘制事件。在 NeoForge 游戏总线上同步派发，未启用物体阴影时不派发。
 * 订阅者应只提交不透明或镂空几何，并配对姿态栈的 push/pop；不得刷新缓冲或把渲染上下文留到回调外。
 *
 * @property level 正在生成阴影的客户端世界
 * @property cameraPosition 世界坐标中的相机位置；提交世界几何前需减去此坐标
 * @property partialTick 阴影阶段的游戏时间插值，暂停时沿用冻结值
 * @property poseStack 已包含阴影视图变换的姿态栈，无需再乘主画面的视图矩阵
 * @property frustum 阴影阶段的裁剪视锥，输入世界坐标包围盒，不应拿主相机视锥替代
 * @property bufferSource 阴影阶段的顶点缓冲，由渲染后端统一提交
 */
class RenderWorldShadowEvent(
    val level: ClientLevel,
    val cameraPosition: Vec3,
    val partialTick: Float,
    val poseStack: PoseStack,
    val frustum: Frustum,
    val bufferSource: MultiBufferSource
) : Event()
