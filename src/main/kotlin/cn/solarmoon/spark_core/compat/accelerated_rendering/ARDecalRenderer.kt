package cn.solarmoon.spark_core.compat.accelerated_rendering

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.surface.DecalMesh
import cn.solarmoon.spark_core.animation.renderer.decal.DecalSpriteRegion
import cn.solarmoon.spark_core.animation.renderer.decal.DecalSprites
import cn.solarmoon.spark_core.animation.renderer.decal.ModelDecalRenderer
import com.github.argon4w.acceleratedrendering.core.CoreBuffers
import com.github.argon4w.acceleratedrendering.core.CoreFeature
import com.github.argon4w.acceleratedrendering.core.buffers.accelerated.IAccelerationHolder
import com.github.argon4w.acceleratedrendering.core.buffers.accelerated.layers.LayerDrawType
import com.github.argon4w.acceleratedrendering.core.buffers.memory.VertexLayout
import com.github.argon4w.acceleratedrendering.core.meshes.ClientMesh
import com.github.argon4w.acceleratedrendering.core.meshes.collectors.SimpleMeshCollector
import com.github.argon4w.acceleratedrendering.core.programs.culling.EmptyCullingProgramSelector.EmptyCullingProgramDispatcher
import com.github.argon4w.acceleratedrendering.core.programs.culling.PassThroughCullingProgramDispatcher
import com.github.argon4w.acceleratedrendering.core.utils.RenderTypeUtils
import com.github.argon4w.acceleratedrendering.features.entities.AcceleratedEntityRenderingFeature
import com.google.common.cache.CacheBuilder
import com.google.common.cache.RemovalNotification
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import java.util.concurrent.TimeUnit

/** 将贴花的连续材质段送入底模所在的 AR 实体队列。 */
internal object ARDecalRenderer {
    private class BakedMesh(
        val layout: VertexLayout,
        val region: DecalSpriteRegion?,
        val buffer: ByteBufferBuilder,
        val result: ByteBufferBuilder.Result,
        val mesh: ClientMesh
    ) {
        fun close() {
            result.close()
            buffer.close()
        }
    }

    // 不使用 AR 仅在重载或关游戏时释放的全局 Mesh.Builder 缓存。
    // AR 的 ClientMesh.write 当场拷贝顶点，删除缓存不会使已提交的批次失效。
    private val meshes = CacheBuilder.newBuilder().weakKeys()
        .maximumWeight(32L * 1024 * 1024)
        .weigher<DecalMesh, BakedMesh> { _, mesh -> mesh.result.byteBuffer().remaining().coerceAtLeast(1024) }
        .expireAfterAccess(60, TimeUnit.SECONDS)
        .removalListener { entry: RemovalNotification<DecalMesh, BakedMesh> -> entry.value?.close() }
        .build<DecalMesh, BakedMesh>()

    fun pruneMeshes() = meshes.cleanUp()

    fun render(
        model: ModelInstance,
        root: PoseStack.Pose,
        baseBuffer: VertexConsumer,
        light: Int,
        overlay: Int,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>?
    ): Boolean {
        if (!CoreFeature.isLoaded() || !CoreFeature.isRenderingLevel() ||
            !AcceleratedEntityRenderingFeature.isEnabled() ||
            !AcceleratedEntityRenderingFeature.shouldUseAcceleratedPipeline()) return false

        val base = (baseBuffer as? IAccelerationHolder)?.accelerated ?: return false
        if (base.isEmpty || base.buffer.environment !== CoreBuffers.ENTITY.environment ||
            RenderTypeUtils.getDrawType(base.renderType) != LayerDrawType.OPAQUE ||
            base.renderType.sortOnUpload) return false

        val decals = ModelDecalRenderer.drawableDecals(model) ?: return true
        if (decals.isEmpty()) return true
        val firstLayer = base.layerKey.layer() + 1
        // 同一贴花 RenderType 工厂只换纹理；资格、顶点布局和是否保序不随纹理变化。
        val probe = CoreBuffers.CORE.getBuffer(ModelDecalRenderer.renderType(DecalSprites.texture(decals.first().origin.texture)),
            {}, {}, firstLayer) ?: return false
        val culling = probe.cullingProgramDispatcher
        if (culling !== PassThroughCullingProgramDispatcher.TRIANGLE &&
            culling !== EmptyCullingProgramDispatcher.INSTANCE) return false

        ModelDecalRenderer.forEachMesh(model, decals, root, color, partialTick, bones) { mesh, type, segment, tint, transform, normal, region ->
            // 直接传层号；1.0.11 的普通 BufferBuilder 可能沿用第一次关联的 AR 层。
            val target = CoreBuffers.CORE.getBuffer(type, {}, {}, firstLayer + segment)
            val cached = meshes.getIfPresent(mesh)
            // 图集重排时原投影网格可能未变，烘焙 UV 必须对应本次拼接的图块。
            val baked = if (cached?.layout === target.layout && cached.region === region) cached
                else bake(mesh, target.layout, region)
            target.beginTransform(transform, normal)
            try {
                baked.mesh.write(target, tint, light, overlay)
            } finally {
                target.endTransform()
            }
            // 先写入再缓存，避免过大的单项被立即逐出时关闭尚未使用的顶点数据。
            if (baked !== cached) meshes.put(mesh, baked)
        }
        return true
    }

    private fun bake(mesh: DecalMesh, layout: VertexLayout, region: DecalSpriteRegion?): BakedMesh {
        val collector = SimpleMeshCollector(layout)
        try {
            for (index in mesh.triangleIndices) {
                val vertex = mesh.vertices[index]
                val p = vertex.positionB
                val n = vertex.normalB
                collector.addVertex(p.x.toFloat(), p.y.toFloat(), p.z.toFloat(), -1,
                    region?.u(vertex.u) ?: vertex.u, region?.v(vertex.v) ?: vertex.v,
                    0, 0, n.x.toFloat(), n.y.toFloat(), n.z.toFloat())
            }
            val result = checkNotNull(collector.buffer.build()) { "贴花网格没有三角形" }
            val baked = BakedMesh(layout, region, collector.buffer, result,
                ClientMesh(mesh.triangleIndices.size, result.byteBuffer()))
            SparkCore.LOGGER.debug("AR 贴花烘焙：{} 个顶点", mesh.triangleIndices.size)
            return baked
        } catch (failure: Throwable) {
            collector.buffer.close()
            throw failure
        }
    }
}
