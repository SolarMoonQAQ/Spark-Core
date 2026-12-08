package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.ODecal
import cn.solarmoon.spark_core.animation.model.origin.OModel
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Matrix4fc
import org.joml.Vector3d
import kotlin.math.abs

/** 生成和重建单模型的骨骼局部贴花网格。不负责实例归属、缓存或提交绘制。 */
object ModelDecalProjection {
    /**
     * 将投影盒内满足面向阈值的表面裁成网格。盒内同向叠放的表面都可能接收贴花。
     *
     * @param projectorToModel 投影盒到模型空间的可逆仿射矩阵；投影沿盒的局部 `-Z` 方向。
     * @param partialTick 与绘制一致的插值进度，默认取最新姿态。
     * @param excludedBones 精确匹配的骨骼名黑名单，不自动排除后代。
     * @param includedBones 骨骼名白名单；`null` 表示不限制，空集合不接收任何骨骼。
     * @return 单模型的运行时贴花；没有有效网格时返回 `null`。
     * @throws IllegalArgumentException 投影变换不是可逆的仿射矩阵。
     */
    @JvmStatic
    @JvmOverloads
    fun project(
        origin: ODecal, model: ModelInstance, projectorToModel: Matrix4dc,
        partialTick: Float = 1f, excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): ModelDecal? {
        val transform = Matrix4d(projectorToModel)
        require(transform.inverseSurfaceAffine() != null) { "投影器变换必须是可逆的仿射矩阵" }
        return projectInContext(origin, transform, ModelSurfaceContext(model, partialTick), excludedBones, includedBones)
    }

    /** 从显式位姿投影，接受绘制侧常用的单精度矩阵。 */
    @JvmStatic
    @JvmOverloads
    fun project(
        origin: ODecal, model: ModelInstance, projectorToModel: Matrix4fc,
        partialTick: Float = 1f, excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): ModelDecal? = project(origin, model, Matrix4d(projectorToModel), partialTick, excludedBones, includedBones)

    /**
     * 在模型空间线段最近的合格正面交点处生成贴花。求交和投影共用姿态采样和骨骼过滤条件。
     *
     * @param rollRadians 绕外向法线旋转的有限角度，以弧度计，默认为零。
     * @return 没有命中或有效片段时返回 `null`。
     */
    @JvmStatic
    @JvmOverloads
    fun projectAlongSegment(
        origin: ODecal, model: ModelInstance, fromModel: Vec3, toModel: Vec3,
        partialTick: Float = 1f, rollRadians: Double = 0.0,
        excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): ModelDecal? {
        val context = ModelSurfaceContext(model, partialTick)
        val hit = ModelSurfaceQuery.raycastInContext(context, fromModel, toModel, excludedBones, includedBones) ?: return null
        return projectInContext(origin, projectorAtHit(hit, rollRadians), context, excludedBones, includedBones)
    }

    /**
     * 将骨骼局部命中的落点和法线换算到当前模型姿态，再对当前几何投影，不重发射线。
     * 实例归属由调用方确定。模型索引不匹配、命中骨骼不参与接收或无有效片段时返回 `null`。
     */
    @JvmStatic
    @JvmOverloads
    fun projectAtHit(
        origin: ODecal, model: ModelInstance, hit: SurfaceHit,
        partialTick: Float = 1f, rollRadians: Double = 0.0,
        excludedBones: Set<String> = emptySet(), includedBones: Set<String>? = null
    ): ModelDecal? {
        if (hit.modelIndex != model.index || hit.boneName in excludedBones || includedBones?.contains(hit.boneName) == false) return null
        val context = ModelSurfaceContext(model, partialTick)
        val bone = context.origin.getBone(hit.boneName) ?: return null
        val inverse = context.referenceToBone(bone) ?: return null
        val point = hit.positionB
        val center = inverse.invertAffine(Matrix4d()).transformPosition(Vector3d(point.x, point.y, point.z)).asSurfaceVec()
        val normal = inverse.transformSurfaceNormal(hit.geometricNormalB)
        if (!center.isFiniteSurfaceVector() || normal == Vec3.ZERO) return null
        return projectInContext(origin, projectorTransform(center, normal, rollRadians), context, excludedBones, includedBones)
    }

    /**
     * 从命中采样的落点、外向法线求投影盒到线段参考空间的矩阵，不读取当前姿态。
     * 宿主可将同一矩阵分别换到各接收模型的空间，再逐件调用 [project]。
     */
    @JvmStatic
    @JvmOverloads
    fun projectorAtHit(hit: SurfaceHit, rollRadians: Double = 0.0): Matrix4d =
        projectorTransform(hit.positionR, hit.geometricNormalR, rollRadians)

    /** 以落点为中心、外向几何法线为 `+Z`，建立投影器到参考空间的右手基。 */
    private fun projectorTransform(center: Vec3, z: Vec3, rollRadians: Double): Matrix4d {
        require(rollRadians.isFinite())
        val up = if (abs(z.y) < 0.9) Vec3(0.0, 1.0, 0.0) else Vec3(1.0, 0.0, 0.0)
        val x = up.cross(z).unitOr(Vec3.ZERO)
        val y = z.cross(x)
        return Matrix4d(
            x.x, x.y, x.z, 0.0,
            y.x, y.y, y.z, 0.0,
            z.x, z.y, z.z, 0.0,
            center.x, center.y, center.z, 1.0
        ).rotateZ(rollRadians)
    }

    private fun projectInContext(
        origin: ODecal, projectorToReference: Matrix4dc, context: ModelSurfaceContext,
        excludedBones: Set<String>, includedBones: Set<String>?
    ): ModelDecal? {
        if (context.origin.bones.isEmpty()) return null
        val geometry = context.origin.surfaceGeometry
        val clipper = DecalClipper(origin)
        val bones = ArrayList<BoneDecal>()
        for (surface in geometry.bones) {
            val bone = surface.bone
            if (bone.name in excludedBones || includedBones?.contains(bone.name) == false) continue
            val referenceToBone = context.referenceToBone(bone) ?: continue
            val projectorToBone = referenceToBone.mul(projectorToReference, Matrix4d())
            val mesh = clipper.buildMesh(projectorToBone, surface) ?: continue
            bones += BoneDecal(bone.name, projectorToBone, mesh)
        }
        return if (bones.isEmpty()) null else ModelDecal(origin, bones)
    }

    /**
     * 在宿主传入的接收模型上用原投影盒重建网格，不读取姿态或增加绑定。
     * 同名骨骼缺失或盒内没有合格表面时，返回的贴花保留该骨骼条目，网格为 `null`。
     */
    @JvmStatic
    fun rebuild(decal: ModelDecal, model: ModelInstance): ModelDecal = rebuild(decal, model.origin)

    internal fun rebuild(decal: ModelDecal, model: OModel): ModelDecal {
        val geometry = model.surfaceGeometry
        val clipper = DecalClipper(decal.origin)
        val bones = decal.bones.map { bone ->
            val surface = geometry.bones.firstOrNull { it.bone.name == bone.boneName }
            bone.withMesh(surface?.let { clipper.buildMesh(bone.projectorMatrix(), it) })
        }
        return ModelDecal(decal.origin, bones)
    }
}

private class DecalClipper(private val origin: ODecal) {
    private val planes = arrayOf(
        ClipPlane(0, -1.0, origin.width * 0.5), ClipPlane(0, 1.0, origin.width * 0.5),
        ClipPlane(1, -1.0, origin.height * 0.5), ClipPlane(1, 1.0, origin.height * 0.5),
        ClipPlane(2, -1.0, origin.depth * 0.5), ClipPlane(2, 1.0, origin.depth * 0.5)
    )

    fun buildMesh(projectorToBone: Matrix4dc, surface: SurfaceBone): DecalMesh? {
        val boneToProjector = projectorToBone.inverseSurfaceAffine() ?: return null
        val vertices = ArrayList<DecalVertex>()
        val indices = ArrayList<Int>()
        for (triangle in surface.triangles) {
            val facing = projectorToBone.transformSurfaceNormal(triangle.geometricNormal)
            if (facing == Vec3.ZERO || facing.z < origin.minFacingCos) continue

            val polygon = clip(triangle, boneToProjector)
            if (polygon.size < 3) continue
            val polygonIndices = IntArray(polygon.size) { -1 }
            fun index(i: Int): Int {
                if (polygonIndices[i] == -1) {
                    val point = polygon[i]
                    polygonIndices[i] = vertices.size
                    vertices += DecalVertex(point.positionB, point.normalB.unitOr(triangle.geometricNormal),
                        (point.positionD.x / origin.width + 0.5).coerceIn(0.0, 1.0).toFloat(),
                        (0.5 - point.positionD.y / origin.height).coerceIn(0.0, 1.0).toFloat())
                }
                return polygonIndices[i]
            }

            for (i in 1 until polygon.lastIndex) {
                val a = polygon[0]
                val b = polygon[i]
                val c = polygon[i + 1]
                if (!hasArea(a.positionD, b.positionD, c.positionD) ||
                    !hasArea(a.positionB, b.positionB, c.positionB)) continue
                indices += index(0)
                indices += index(i)
                indices += index(i + 1)
            }
        }
        return if (indices.isEmpty()) null else DecalMesh(vertices, indices)
    }

    private fun clip(triangle: SurfaceTriangle, boneToProjector: Matrix4dc): List<ClipVertex> {
        fun vertex(p: Vec3, n: Vec3) = ClipVertex(
            boneToProjector.transformPosition(Vector3d(p.x, p.y, p.z)).asSurfaceVec(), p, n
        )
        val a = vertex(triangle.a, triangle.normalA)
        val b = vertex(triangle.b, triangle.normalB)
        val c = vertex(triangle.c, triangle.normalC)
        if (!a.positionD.isFiniteSurfaceVector() || !b.positionD.isFiniteSurfaceVector() ||
            !c.positionD.isFiniteSurfaceVector()) return emptyList()

        // 三个顶点都在同一平面外侧才可据此拒绝；三个顶点都在内侧则无需按该平面裁剪。
        var activePlanes = 0
        for ((i, plane) in planes.withIndex()) {
            val outsideA = plane.side(a.positionD) > plane.limit
            val outsideB = plane.side(b.positionD) > plane.limit
            val outsideC = plane.side(c.positionD) > plane.limit
            if (outsideA && outsideB && outsideC) return emptyList()
            if (outsideA || outsideB || outsideC) activePlanes = activePlanes or (1 shl i)
        }
        var polygon = listOf(a, b, c)
        for ((i, plane) in planes.withIndex()) {
            if (activePlanes and (1 shl i) == 0) continue
            val output = ArrayList<ClipVertex>(polygon.size + 1)
            var previous = polygon.last()
            var previousSide = plane.side(previous.positionD)
            for (current in polygon) {
                val currentSide = plane.side(current.positionD)
                if (previousSide < plane.limit && currentSide > plane.limit ||
                    previousSide > plane.limit && currentSide < plane.limit) {
                    output += plane.intersect(previous, current, previousSide, currentSide)
                }
                if (currentSide <= plane.limit) output += current
                previous = current
                previousSide = currentSide
            }
            if (output.size < 3) return emptyList()
            polygon = output
        }
        return polygon
    }

    private fun hasArea(a: Vec3, b: Vec3, c: Vec3): Boolean {
        val ab = b.subtract(a).unitOr(Vec3.ZERO)
        val ac = c.subtract(a).unitOr(Vec3.ZERO)
        return ab.cross(ac).lengthSqr() > 1e-24
    }

    private data class ClipVertex(val positionD: Vec3, val positionB: Vec3, val normalB: Vec3)

    private class ClipPlane(private val axis: Int, private val sign: Double, val limit: Double) {
        fun side(point: Vec3) = sign * when (axis) { 0 -> point.x; 1 -> point.y; else -> point.z }

        fun intersect(a: ClipVertex, b: ClipVertex, sideA: Double, sideB: Double): ClipVertex {
            // 仅在两端的坐标差溢出时先缩放坐标；D 位置、B 位置和光照法线共用同一个边参数。
            val span = sideB - sideA
            val t = if (span.isFinite()) (limit - sideA) / span else {
                val scale = maxOf(abs(sideA), abs(sideB))
                (limit / scale - sideA / scale) / (sideB / scale - sideA / scale)
            }
            fun mix(first: Vec3, second: Vec3) = first.scale(1.0 - t).add(second.scale(t))
            val point = mix(a.positionD, b.positionD)
            val boundary = sign * limit
            val onPlane = when (axis) {
                0 -> Vec3(boundary, point.y, point.z)
                1 -> Vec3(point.x, boundary, point.z)
                else -> Vec3(point.x, point.y, boundary)
            }
            return ClipVertex(onPlane, mix(a.positionB, b.positionB), mix(a.normalB, b.normalB))
        }
    }
}
