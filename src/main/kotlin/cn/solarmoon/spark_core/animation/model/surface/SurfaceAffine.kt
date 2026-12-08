package cn.solarmoon.spark_core.animation.model.surface

import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Vector3d
import kotlin.math.abs

/** 检查仿射末行与线性部分的相对行列式，返回独立的逆矩阵；无有效逆时返回 `null`。 */
internal fun Matrix4dc.inverseSurfaceAffine(): Matrix4d? {
    if (!isFinite || m03() != 0.0 || m13() != 0.0 || m23() != 0.0 || m33() != 1.0) return null
    val determinant = abs(determinant3x3())
    val scaleProduct = Vector3d(m00(), m01(), m02()).length() *
        Vector3d(m10(), m11(), m12()).length() * Vector3d(m20(), m21(), m22()).length()
    if (!determinant.isFinite() || determinant <= scaleProduct * 1e-12) return null
    return invertAffine(Matrix4d()).takeIf { it.isFinite }
}

/** 接收者是位置变换的逆矩阵；用其线性部分的转置换算法线并归一化。 */
internal fun Matrix4dc.transformSurfaceNormal(normal: Vec3) = Vec3(
    m00() * normal.x + m01() * normal.y + m02() * normal.z,
    m10() * normal.x + m11() * normal.y + m12() * normal.z,
    m20() * normal.x + m21() * normal.y + m22() * normal.z
).unitOr(Vec3.ZERO)
