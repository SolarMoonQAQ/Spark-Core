package cn.solarmoon.spark_core.animation.model.surface

import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.joml.Vector3f
import kotlin.math.max
import kotlin.math.min

internal const val SURFACE_EPSILON = 1e-9
internal fun Vec3.isFiniteSurfaceVector() = x.isFinite() && y.isFinite() && z.isFinite()
internal fun Vec3.unitOr(fallback: Vec3): Vec3 {
    val length = length()
    return if (length > 0 && length.isFinite()) scale(1.0 / length) else fallback
}

/** 为求交和裁剪预计算的骨骼局部三角形；外向几何法线不一定与绕序法线一致。 */
internal class SurfaceTriangle private constructor(
    val kind: SurfacePrimitiveKind,
    val elementIndex: Int,
    val faceIndex: Int,
    val triangleIndex: Int,
    val a: Vec3,
    val b: Vec3,
    val c: Vec3,
    val geometricNormal: Vec3,
    val normalA: Vec3,
    val normalB: Vec3,
    val normalC: Vec3,
    val ab: Vec3,
    val ac: Vec3,
    val windingNormal: Vec3,
    val inverseArea: Double
) {
    fun shadingNormal(wa: Double, wb: Double, wc: Double): Vec3 =
        normalA.scale(wa).add(normalB.scale(wb)).add(normalC.scale(wc)).unitOr(geometricNormal)

    companion object {
        /** 跳过无效三角形，求交所需的边、面积和绕序法线只计算一次。 */
        fun create(
            kind: SurfacePrimitiveKind, element: Int, face: Int, index: Int,
            a: Vec3, b: Vec3, c: Vec3, na: Vec3, nb: Vec3, nc: Vec3, reverse: Boolean
        ): SurfaceTriangle? {
            if (!a.isFiniteSurfaceVector() || !b.isFiniteSurfaceVector() || !c.isFiniteSurfaceVector()) return null
            val ab = b.subtract(a)
            val ac = c.subtract(a)
            val cross = ab.cross(ac)
            val area = cross.length()
            if (!area.isFinite() || area <= ab.length() * ac.length() * 1e-12) return null
            val inverseArea = 1.0 / area
            val winding = cross.scale(inverseArea)
            val normal = if (reverse) winding.scale(-1.0) else winding
            return SurfaceTriangle(
                kind, element, face, index, a, b, c, normal,
                na.unitOr(normal), nb.unitOr(normal), nc.unitOr(normal), ab, ac, winding, inverseArea
            )
        }
    }
}

/** 一根骨骼的静态表面；包围盒用于在逐三角形求交前排除不相交的线段。 */
internal class SurfaceBone(val bone: OBone, val triangles: List<SurfaceTriangle>) {
    private val low = DoubleArray(3) { Double.POSITIVE_INFINITY }
    private val high = DoubleArray(3) { Double.NEGATIVE_INFINITY }

    init {
        for (triangle in triangles) {
            expandBounds(triangle.a)
            expandBounds(triangle.b)
            expandBounds(triangle.c)
        }
    }

    private fun expandBounds(p: Vec3) {
        low[0] = min(low[0], p.x); high[0] = max(high[0], p.x)
        low[1] = min(low[1], p.y); high[1] = max(high[1], p.y)
        low[2] = min(low[2], p.z); high[2] = max(high[2], p.z)
    }

    private val padding = (0..2).maxOf { high[it] - low[it] } * SURFACE_EPSILON

    /** 线段在骨骼局部空间表示为 `from + t * delta`，其中 `t` 属于 `[0, 1]`。 */
    fun intersectsSegment(from: Vec3, delta: Vec3): Boolean {
        var enter = -SURFACE_EPSILON
        var exit = 1.0 + SURFACE_EPSILON
        for (axis in 0..2) {
            val start = when (axis) {
                0 -> from.x; 1 -> from.y; else -> from.z
            }
            val step = when (axis) {
                0 -> delta.x; 1 -> delta.y; else -> delta.z
            }
            val lo = low[axis] - padding
            val hi = high[axis] + padding
            if (step == 0.0) {
                if (start !in lo..hi) return false
            } else {
                val near = (lo - start) / step
                val far = (hi - start) / step
                enter = max(enter, min(near, far))
                exit = min(exit, max(near, far))
                if (enter > exit) return false
            }
        }
        return true
    }
}

/** 从模型原始几何派生的求交与裁剪缓存，不提供底模顶点提交或材质数据。 */
internal class SurfaceGeometry private constructor(val bones: List<SurfaceBone>) {
    companion object {
        fun extract(origin: OModel): SurfaceGeometry = SurfaceGeometry(buildList {
            for (bone in origin.bones.values.sortedBy { it.name }) {
                val triangles = extractBone(bone)
                if (triangles.isNotEmpty()) add(SurfaceBone(bone, triangles))
            }
        })

        private fun extractBone(bone: OBone): List<SurfaceTriangle> = buildList {
            val scratch = Vector3f()
            bone.cubes.forEachIndexed { cubeIndex, cube ->
                val span = cube.size.add(2 * cube.inflate, 2 * cube.inflate, 2 * cube.inflate)
                // 奇数个负跨度会反转三维盒的绕序；只校正外向几何法线，不改光照法线或零厚度面的绕序。
                val reverse = span.x != 0.0 && span.y != 0.0 && span.z != 0.0 &&
                        ((span.x < 0) xor (span.y < 0) xor (span.z < 0))
                cube.polygonSet.forEachIndexed faceLoop@{ faceIndex, face ->
                    if (!face.hasUv) return@faceLoop
                    val vertices = face.vertexes.map { vertex ->
                        cube.transformLocalPosition(vertex, scratch).asSurfaceVec()
                    }
                    val n = cube.transformLocalNormal(face, scratch).asSurfaceVec()
                    for (i in 1 until vertices.lastIndex) {
                        SurfaceTriangle.create(
                            SurfacePrimitiveKind.CUBE, cubeIndex, faceIndex, i - 1,
                            vertices[0], vertices[i], vertices[i + 1], n, n, n, reverse
                        )?.let { add(it) }
                    }
                }
            }
            bone.mesh?.polygons?.forEachIndexed { faceIndex, face ->
                face.forEachFanTriangle { triangleIndex, a, b, c ->
                    SurfaceTriangle.create(
                        SurfacePrimitiveKind.MESH, 0, faceIndex, triangleIndex,
                        a.position, b.position, c.position, a.normal, b.normal, c.normal, false
                    )?.let { add(it) }
                }
            }
        }
    }
}

private fun Vector3f.asSurfaceVec() = Vec3(x.toDouble(), y.toDouble(), z.toDouble())
internal fun Vector3d.asSurfaceVec() = Vec3(x, y, z)
