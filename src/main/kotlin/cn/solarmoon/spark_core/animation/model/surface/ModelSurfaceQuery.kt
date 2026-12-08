package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.ModelInstance
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Matrix4fc
import org.joml.Vector3d

/** 从模型实际表面查询线段命中，不依赖渲染提交。 */
object ModelSurfaceQuery {
    /** 查询单模型的可见表面；两个端点均在模型空间，默认取最新姿态且不限制骨骼范围。 */
    @JvmStatic
    @JvmOverloads
    fun raycast(
        model: ModelInstance, fromModel: Vec3, toModel: Vec3, partialTick: Float = 1f,
        excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): SurfaceHit? = raycastInContext(ModelSurfaceContext(model, partialTick), fromModel, toModel, excludedBones, includedBones)

    /**
     * 查找线段上最近的正面交点。端点与 [modelToReference] 的目标空间一致，例如同为世界空间。
     * @param excludedBones 精确匹配的骨骼名黑名单，不自动排除后代。
     * @param includedBones 接收骨骼的白名单；`null` 接收所有可见骨骼，空集合不接收任何骨骼。
     * @return 交点；线段无效或无合格正面交点时为 `null`。
     */
    @JvmStatic
    @JvmOverloads
    fun raycast(
        model: ModelInstance, modelToReference: Matrix4dc, fromR: Vec3, toR: Vec3, partialTick: Float = 1f,
        excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): SurfaceHit? = raycastInContext(ModelSurfaceContext(model, partialTick, modelToReference), fromR, toR, excludedBones, includedBones)

    /** 查询单模型的可见表面，接受绘制侧的单精度根矩阵。 */
    @JvmStatic
    @JvmOverloads
    fun raycast(
        model: ModelInstance, modelToReference: Matrix4fc, fromR: Vec3, toR: Vec3, partialTick: Float = 1f,
        excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): SurfaceHit? = raycast(model, Matrix4d(modelToReference), fromR, toR, partialTick, excludedBones, includedBones)

    @JvmSynthetic
    internal fun raycastInContext(
        context: ModelSurfaceContext,
        fromR: Vec3,
        toR: Vec3,
        excludedBones: Set<String>,
        includedBones: Set<String>?
    ): SurfaceHit? {
        if (!fromR.isFiniteSurfaceVector() || !toR.isFiniteSurfaceVector() || fromR == toR) return null
        val deltaR = toR.subtract(fromR)
        var hit: SurfaceHit? = null
        var best = Double.POSITIVE_INFINITY
        if (context.origin.bones.isEmpty()) return null
        val geometry = context.origin.surfaceGeometry
        // 距离并列时按骨骼、几何类型、元素、面和三角形的遍历顺序取第一项。
        for (surface in geometry.bones) {
            val bone = surface.bone
            if (bone.name in excludedBones || includedBones?.contains(bone.name) == false) continue
            val inverse = context.referenceToBone(bone) ?: continue
            val from = inverse.transformPosition(Vector3d(fromR.x, fromR.y, fromR.z)).asSurfaceVec()
            val delta = inverse.transformDirection(Vector3d(deltaR.x, deltaR.y, deltaR.z)).asSurfaceVec()
            val length = delta.length()
            if (!from.isFiniteSurfaceVector() || !length.isFinite() || length == 0.0 ||
                !surface.intersectsSegment(from, delta)
            ) continue

            for (triangle in surface.triangles) {
                val incidence = triangle.geometricNormal.dot(delta)
                if (incidence >= -length * SURFACE_EPSILON) continue
                val t = triangle.geometricNormal.dot(triangle.a.subtract(from)) / incidence
                if (!t.isFinite() || t < -SURFACE_EPSILON || t > 1.0 + SURFACE_EPSILON) continue
                val fraction = t.coerceIn(0.0, 1.0)
                if (fraction >= best - SURFACE_EPSILON) continue

                val offset = from.add(delta.scale(t)).subtract(triangle.a)
                val wb = offset.cross(triangle.ac).dot(triangle.windingNormal) * triangle.inverseArea
                val wc = triangle.ab.cross(offset).dot(triangle.windingNormal) * triangle.inverseArea
                val wa = 1.0 - wb - wc
                if (!wa.isFinite() || wa < -SURFACE_EPSILON || wb < -SURFACE_EPSILON || wc < -SURFACE_EPSILON) continue
                val weights = Vec3(wa.coerceAtLeast(0.0), wb.coerceAtLeast(0.0), wc.coerceAtLeast(0.0))
                val barycentric = weights.scale(1.0 / (weights.x + weights.y + weights.z))
                val position = triangle.a.add(triangle.ab.scale(barycentric.y)).add(triangle.ac.scale(barycentric.z))
                val positionR = inverse.invertAffine(Matrix4d()).transformPosition(Vector3d(position.x, position.y, position.z)).asSurfaceVec()
                val normalR = inverse.transformSurfaceNormal(triangle.geometricNormal)
                if (!positionR.isFiniteSurfaceVector() || normalR == Vec3.ZERO) continue
                best = fraction
                hit = SurfaceHit(
                    context.model.index, bone.name,
                    SurfacePrimitiveId(bone.name, triangle.kind, triangle.elementIndex,
                        triangle.faceIndex, triangle.triangleIndex),
                    fraction, position, triangle.geometricNormal,
                    triangle.shadingNormal(barycentric.x, barycentric.y, barycentric.z), barycentric, positionR, normalR
                )
            }
        }
        return hit
    }
}
