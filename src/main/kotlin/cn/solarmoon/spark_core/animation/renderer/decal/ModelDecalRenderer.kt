package cn.solarmoon.spark_core.animation.renderer.decal

import cn.solarmoon.spark_core.animation.model.ModelInstance
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.model.surface.DecalMesh
import cn.solarmoon.spark_core.animation.model.surface.ModelDecal
import cn.solarmoon.spark_core.compat.accelerated_rendering.ARCompat
import cn.solarmoon.spark_core.compat.accelerated_rendering.ARDecalRenderer
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderStateShard
import net.minecraft.client.renderer.RenderType
import net.minecraft.resources.ResourceLocation
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3f

/** 使用底模的姿态和绘制根提交模型实例上的贴花，不接管底模绘制。 */
object ModelDecalRenderer {
    private class WorldDraw(
        val model: ModelInstance,
        val root: PoseStack.Pose,
        val light: Int,
        val overlay: Int,
        val color: Int,
        val partialTick: Float,
        val bones: Collection<OBone>?
    )

    private val worldDraws = ArrayList<WorldDraw>()
    // 独立的动态缓冲按纹理连续段提交，不受 AR 或 Iris 的世界缓冲分组影响。
    private val worldBuffers by lazy { MultiBufferSource.immediate(ByteBufferBuilder(1536)) }
    private var collectingWorldDraws = false

    /**
     * 在客户端世界主绘制中，于实体阶段的不透明／镂空底模提交后调用。
     * 复制底模的根矩阵，等到底模实际绘制之后、半透明地形之前再提交贴花。
     * 整模省略 [bones]；分段传该段的实际骨骼，集合须在本次世界绘制内保持不变。
     * 不用于阴影、离屏或 GUI，也不要求调用方刷新任何缓冲。
     */
    @JvmStatic
    @JvmOverloads
    fun renderInWorld(
        model: ModelInstance,
        poseStack: PoseStack,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>? = null
    ) {
        if (!collectingWorldDraws || !model.hasDecals) return
        worldDraws.add(WorldDraw(model, poseStack.last().copy(), packedLight, packedOverlay, color, partialTick, bones))
    }

    /**
     * 同一绘制范围的底模刚通过世界主缓冲的 [baseBuffer] 提交，且未要求跳过加速时调用。
     * 如果整个范围共用这个不透明／镂空 consumer，可和底模一起进入 AR 队列；否则使用不带
     * [baseBuffer] 的重载。未命中 AR 时只延后贴花，不改变底模的渲染路径。
     */
    @JvmStatic
    @JvmOverloads
    fun renderInWorld(
        model: ModelInstance,
        poseStack: PoseStack,
        baseBuffer: VertexConsumer,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>? = null
    ) {
        if (!collectingWorldDraws || !model.hasDecals) return
        if (ARCompat.IS_LOADED && ARDecalRenderer.render(
                model, poseStack.last(), baseBuffer, packedLight, packedOverlay, color, partialTick, bones
            )) return
        renderInWorld(model, poseStack, packedLight, packedOverlay, color, partialTick, bones)
    }

    @JvmStatic
    @JvmName("beginWorldPass")
    internal fun beginWorldPass() {
        worldDraws.clear()
        collectingWorldDraws = true
        if (ARCompat.IS_LOADED) ARDecalRenderer.pruneMeshes()
    }

    @JvmStatic
    @JvmName("drawWorldPass")
    internal fun drawWorldPass() {
        collectingWorldDraws = false
        if (worldDraws.isEmpty()) return
        val buffers = worldBuffers
        try {
            for (draw in worldDraws) {
                emit(draw.model, draw.root, buffers, draw.light, draw.overlay, draw.color, draw.partialTick, draw.bones)
            }
        } finally {
            worldDraws.clear()
            buffers.endBatch()
        }
    }

    @JvmStatic
    @JvmName("endWorldPass")
    internal fun endWorldPass() {
        collectingWorldDraws = false
        worldDraws.clear()
    }

    /**
     * 向调用方选择的缓冲提交三角形。调用方须保证底模先绘制且贴花按提交顺序绘制；
     * 世界主画面请用 [renderInWorld]，不要直接混入共享实体缓冲。
     * [color] 是 `0xAARRGGBB` 的宿主颜色；[bones] 仅在分段绘制时传入该段实际绘制的骨骼，
     * 省略则遍历全模型。
     */
    @JvmStatic
    @JvmOverloads
    fun render(
        model: ModelInstance,
        poseStack: PoseStack,
        buffers: MultiBufferSource,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>? = null
    ) = emit(model, poseStack.last(), buffers, packedLight, packedOverlay, color, partialTick, bones)

    private fun emit(
        model: ModelInstance,
        root: PoseStack.Pose,
        buffers: MultiBufferSource,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>?
    ) {
        val decals = drawableDecals(model) ?: return
        val position = Vector3f()
        val direction = Vector3f()
        forEachMesh(model, decals, root, color, partialTick, bones) { mesh, type, _, tint, transform, normal, region ->
            val buffer = buffers.getBuffer(type)
            for (index in mesh.triangleIndices) {
                val vertex = mesh.vertices[index]
                val p = vertex.positionB
                val n = vertex.normalB
                transform.transformPosition(p.x.toFloat(), p.y.toFloat(), p.z.toFloat(), position)
                normal.transform(n.x.toFloat(), n.y.toFloat(), n.z.toFloat(), direction).normalize()
                buffer.addVertex(position.x, position.y, position.z, tint,
                    region?.u(vertex.u) ?: vertex.u, region?.v(vertex.v) ?: vertex.v,
                    packedOverlay, packedLight, direction.x, direction.y, direction.z)
            }
        }
    }

    internal fun drawableDecals(model: ModelInstance): Collection<ModelDecal>? {
        if (!model.hasDecals) return null
        val origin = OModel.ORIGINS[model.index] ?: return null
        if (model.pose.sourceOrigin !== origin) return null
        return model.decalValues(origin)
    }

    /** 两条后端共用骨骼采样；矩阵仅在当前回调内有效。材质段号保留 A/B/A 中的两个 A。 */
    internal inline fun forEachMesh(
        model: ModelInstance,
        decals: Collection<ModelDecal>,
        root: PoseStack.Pose,
        color: Int,
        partialTick: Float,
        bones: Collection<OBone>?,
        draw: (DecalMesh, RenderType, Int, Int, Matrix4f, Matrix3f, DecalSpriteRegion?) -> Unit
    ) {
        val pose = model.pose
        val origin = pose.sourceOrigin
        val transform = Matrix4f()
        val normal = Matrix3f()
        var segment = -1
        var previousTexture: ResourceLocation? = null
        for (decal in decals) {
            val region = DecalSprites.region(decal.origin.texture)
            val texture = region?.atlas ?: decal.origin.texture
            if (previousTexture != texture) {
                segment++
                previousTexture = texture
            }
            val tint = multiplyColor(color, Integer.rotateRight(decal.origin.colorRgba, 8))
            if (tint ushr 24 == 0) continue
            for (binding in decal.bones) {
                val mesh = binding.mesh ?: continue
                val bone = origin.getBone(binding.boneName) ?: continue
                if ((bones != null && bone !in bones) || !bone.isVisibleAt(pose, partialTick)) continue

                bone.applyTransformWithParents(pose, transform.identity(), partialTick)
                val det = normal.set(transform).determinant()
                if (!det.isFinite() || det == 0f) continue
                normal.invert().transpose()
                root.normal().mul(normal, normal)
                root.pose().mul(transform, transform)
                if (!transform.isFinite || !normal.isFinite) continue

                draw(mesh, renderType(texture), segment, tint, transform, normal, region)
            }
        }
    }

    private fun multiplyColor(a: Int, b: Int): Int =
        (multiplyChannel(a, b, 24) shl 24) or (multiplyChannel(a, b, 16) shl 16) or
            (multiplyChannel(a, b, 8) shl 8) or multiplyChannel(a, b, 0)

    private fun multiplyChannel(a: Int, b: Int, shift: Int): Int =
        ((a ushr shift and 255) * (b ushr shift and 255) + 127) / 255

    private val decalLayering = RenderStateShard.LayeringStateShard("spark_model_decal_offset", {
        RenderSystem.polygonOffset(-1f, -10f)
        RenderSystem.enablePolygonOffset()
    }, {
        RenderSystem.polygonOffset(0f, 0f)
        RenderSystem.disablePolygonOffset()
    })

    private val renderTypes = HashMap<ResourceLocation, RenderType>()

    internal fun renderType(texture: ResourceLocation): RenderType = renderTypes.getOrPut(texture) {
        DecalRenderTypeFactory.create(
            RenderType.CompositeState.builder()
                .setShaderState(RenderType.RENDERTYPE_ENTITY_TRANSLUCENT_SHADER)
                .setTextureState(RenderStateShard.TextureStateShard(texture, false, false))
                .setTransparencyState(RenderType.TRANSLUCENT_TRANSPARENCY)
                .setDepthTestState(RenderType.LEQUAL_DEPTH_TEST)
                .setCullState(RenderType.NO_CULL)
                .setLightmapState(RenderType.LIGHTMAP)
                .setOverlayState(RenderType.OVERLAY)
                .setWriteMaskState(RenderType.COLOR_WRITE)
                .setLayeringState(decalLayering)
                .createCompositeState(false)
        )
    }
}
