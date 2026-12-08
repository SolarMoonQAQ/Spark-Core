package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.ModelIndex
import net.minecraft.world.phys.Vec3

/** 命中三角形来自立方体表面还是 `poly_mesh`。 */
enum class SurfacePrimitiveKind { CUBE, MESH }

/**
 * 三角形在本次查询所用模型资源内的位置。索引均从零开始，只适用于命中时的几何。
 *
 * @property elementIndex 立方体在所属骨骼中的索引；`poly_mesh` 固定为零。
 * @property faceIndex 元素内的面索引。
 * @property triangleIndex 面内按扇形拓扑生成的三角形索引。
 */
data class SurfacePrimitiveId(
    val boneName: String,
    val kind: SurfacePrimitiveKind,
    val elementIndex: Int,
    val faceIndex: Int,
    val triangleIndex: Int
)

/**
 * 单模型表面的线段命中结果。B 表示接收骨骼的局部空间，R 为传入线段所在的空间。
 *
 * @property segmentFraction 沿原始线段从起点到终点的参数，范围为 `[0, 1]`；同一条线段的各模型结果可直接比较。
 * @property geometricNormalB 外向几何单位法线，用于面向判定。
 * @property shadingNormalB 按重心坐标插值并归一化的光照法线。
 * @property barycentric 按命中三角形三个顶点排列的重心权重。
 * @property positionR 命中时在参考空间的实际落点，可用于在多个模型间复用同一个投影盒。
 * @property geometricNormalR 命中时在参考空间的外向几何单位法线。
 */
@ConsistentCopyVisibility
data class SurfaceHit internal constructor(
    val modelIndex: ModelIndex,
    val boneName: String,
    val primitiveId: SurfacePrimitiveId,
    val segmentFraction: Double,
    val positionB: Vec3,
    val geometricNormalB: Vec3,
    val shadingNormalB: Vec3,
    val barycentric: Vec3,
    val positionR: Vec3,
    val geometricNormalR: Vec3
)
