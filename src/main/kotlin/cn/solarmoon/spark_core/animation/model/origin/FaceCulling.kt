package cn.solarmoon.spark_core.animation.model.origin

import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.RenderStateShard
import net.minecraft.client.renderer.RenderType
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.floor

/** 每个 BufferBuilder 记录所属批次，避免通过全局状态推测双面材质。 */
internal interface EntityBuffer {
    var sparkRenderType: RenderType?
}

/** 与当前绘制使用相同的投影。只有确认渲染状态后才在 CPU 端剔除。 */
internal class FaceCulling {
    private val viewProjection = Matrix4f()
    private val clip = Matrix4f()
    private var halfWidth = 0f
    private var halfHeight = 0f
    private var singleSided = false
    private val a = Vector2f()
    private val b = Vector2f()
    private val c = Vector2f()
    private val corners = Array(8) { Vector2f() }

    fun setup(projection: Matrix4f, view: Matrix4f, width: Int, height: Int, cull: Boolean) {
        viewProjection.set(projection).mul(view)
        halfWidth = width * 0.5f
        halfHeight = height * 0.5f
        singleSided = cull
    }

    fun transform(model: Matrix4f) {
        viewProjection.mul(model, clip)
    }

    private fun project(m: Matrix4f, x: Float, y: Float, z: Float, out: Vector2f): Boolean {
        val w = m.m03() * x + m.m13() * y + m.m23() * z + m.m33()
        // 穿过相机平面时透视除法会翻转绕序，交给 GPU 裁剪。
        if (w <= 1e-5f || !w.isFinite()) return false
        val inv = 1f / w
        out.x = ((m.m00() * x + m.m10() * y + m.m20() * z + m.m30()) * inv + 1f) * halfWidth
        out.y = ((m.m01() * x + m.m11() * y + m.m21() * z + m.m31()) * inv + 1f) * halfHeight
        return out.isFinite
    }

    private fun project(v: Vec3, out: Vector2f) = project(clip, v.x.toFloat(), v.y.toFloat(), v.z.toFloat(), out)

    /** 与提交缓冲共享已变换的角点，避免为剔除重复组合 Cube 矩阵。 */
    fun projectWorld(v: Vector3f, out: Vector2f) = project(viewProjection, v.x, v.y, v.z, out)

    private fun backFacing(a: Vector2f, p: Vector2f, q: Vector2f): Boolean {
        val x = p.x - a.x
        val y = p.y - a.y
        val u = q.x - a.x
        val v = q.y - a.y
        // 留出光栅化亚像素取整误差，近乎侧向的细长面也可能覆盖采样点。
        return x * v - y * u < -MARGIN * (abs(x) + abs(y) + abs(u) + abs(v))
    }

    // 区间内没有像素中心才能安全剔除。仅凭投影面积会在远处留下随相机移动的孔洞。
    private fun missesSamples(lo: Float, hi: Float) = hi - lo < 1f &&
        floor(lo + (0.5f - MARGIN)) == floor(hi + (0.5f + MARGIN))

    fun projectCube(vertices: Array<Vector3f>): Boolean {
        for (i in corners.indices) if (!projectWorld(vertices[i], corners[i])) return false
        return true
    }

    fun rejectQuad(face: OPolygon): Boolean {
        val indices = face.corners
        return rejectQuad(corners[indices[0]], corners[indices[1]], corners[indices[2]], corners[indices[3]])
    }

    fun rejectQuad(a: Vector2f, b: Vector2f, c: Vector2f, d: Vector2f): Boolean {
        if (singleSided && backFacing(a, b, c) && backFacing(a, c, d)) return true
        return missesSamples(minOf(a.x, b.x, minOf(c.x, d.x)), maxOf(a.x, b.x, maxOf(c.x, d.x))) ||
            missesSamples(minOf(a.y, b.y, minOf(c.y, d.y)), maxOf(a.y, b.y, maxOf(c.y, d.y)))
    }

    fun rejectTriangle(first: Vec3, second: Vec3, third: Vec3): Boolean {
        if (!project(first, a) || !project(second, b) || !project(third, c)) return false
        return rejectTriangle(a, b, c)
    }

    fun rejectTriangle(a: Vector2f, b: Vector2f, c: Vector2f): Boolean {
        return (singleSided && backFacing(a, b, c)) ||
            missesSamples(minOf(a.x, b.x, c.x), maxOf(a.x, b.x, c.x)) ||
            missesSamples(minOf(a.y, b.y, c.y), maxOf(a.y, b.y, c.y))
    }

    companion object {
        private const val MARGIN = 1f / 32f
        private val scratch = FaceCulling()

        /** 相机、投影、视口和模型矩阵都可能在同一帧内变化。 */
        fun current(buffer: VertexConsumer): FaceCulling? {
            if (buffer !is BufferBuilder || !RenderSystem.isOnRenderThread() ||
                buffer.format !== DefaultVertexFormat.NEW_ENTITY) return null
            val type = (buffer as? EntityBuffer)?.sparkRenderType as? RenderType.CompositeRenderType ?: return null
            if (type.mode() != VertexFormat.Mode.QUADS) return null
            val width = GlStateManager.Viewport.width()
            val height = GlStateManager.Viewport.height()
            if (width <= 0 || height <= 0) return null
            scratch.setup(RenderSystem.getProjectionMatrix(), RenderSystem.getModelViewMatrix(),
                width, height, type.state.cullState === RenderStateShard.CULL)
            return scratch
        }
    }
}
