package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.origin.ODecal
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Matrix4x3d

/**
 * 单模型贴花的一根接收骨骼，持有原投影盒和对应网格。
 *
 * @property mesh 用当前几何生成的网格。重建时找不到合格表面则为 `null`，投影盒仍可用于后续重建。
 */
class BoneDecal private constructor(
    val boneName: String,
    private val projectorToBone: Matrix4x3d,
    val mesh: DecalMesh?
) {
    internal constructor(boneName: String, projectorToBone: Matrix4dc, mesh: DecalMesh) : this(
        boneName,
        Matrix4x3d(
            projectorToBone.m00(), projectorToBone.m01(), projectorToBone.m02(),
            projectorToBone.m10(), projectorToBone.m11(), projectorToBone.m12(),
            projectorToBone.m20(), projectorToBone.m21(), projectorToBone.m22(),
            projectorToBone.m30(), projectorToBone.m31(), projectorToBone.m32()
        ),
        mesh
    )

    /** 展开保存的 3×4 仿射变换，保留剪切，供裁剪使用。 */
    internal fun projectorMatrix() = Matrix4d(projectorToBone)

    internal fun withMesh(mesh: DecalMesh?) = BoneDecal(boneName, projectorToBone, mesh)
}

/** 一张贴花在单个模型上的运行时数据。接收模型、贴花 ID 与绘制顺序由宿主管理。 */
class ModelDecal internal constructor(val origin: ODecal, bones: List<BoneDecal>) {
    val bones: List<BoneDecal> = java.util.List.copyOf(bones)
}

/** 骨骼局部空间 B 中的顶点位置与单位光照法线，以及归一化贴花 UV；投影器的 `+Y` 指向纹理顶部。 */
data class DecalVertex(val positionB: Vec3, val normalB: Vec3, val u: Float, val v: Float)

/** 骨骼局部空间中的只读网格；[triangleIndices] 每三个索引表示一个三角形。 */
class DecalMesh internal constructor(
    vertices: List<DecalVertex>,
    triangleIndices: List<Int>
) {
    val vertices: List<DecalVertex> = java.util.List.copyOf(vertices)
    val triangleIndices: List<Int> = java.util.List.copyOf(triangleIndices)
}
