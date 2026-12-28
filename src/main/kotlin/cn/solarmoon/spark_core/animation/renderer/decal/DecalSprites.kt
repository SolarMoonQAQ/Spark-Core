package cn.solarmoon.spark_core.animation.renderer.decal

import cn.solarmoon.spark_core.SparkCore
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.TextureAtlasHolder
import net.minecraft.resources.ResourceLocation
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent
import net.neoforged.neoforge.client.event.TextureAtlasStitchedEvent

/**
 * 客户端模型贴花图集。资源包通过 assets/spark_core/atlases/decals.json 提供图块，
 * ODecal.texture 可使用图块名或 textures/decals/ 下的 PNG 路径。未登记的标识照常绑定独立纹理。
 * 只在渲染线程维护图块，不让共通模型持有客户端纹理对象。
 */
object DecalSprites {
    @JvmField
    val ATLAS: ResourceLocation = ResourceLocation.fromNamespaceAndPath(SparkCore.MOD_ID, "textures/atlas/decals.png")
    private val info = ResourceLocation.fromNamespaceAndPath(SparkCore.MOD_ID, "decals")
    private val regions = HashMap<ResourceLocation, DecalSpriteRegion>()

    internal fun registerAtlas(event: RegisterClientReloadListenersEvent) {
        event.registerReloadListener(object : TextureAtlasHolder(Minecraft.getInstance().textureManager, ATLAS, info) {})
    }

    /**
     * 渲染线程将一个贴花材质键绑定到已拼接的图块，允许使用其他图集。
     * 在对应图集的 TextureAtlasStitchedEvent 中登记。每次拼接都会清空该图集的旧绑定。
     * @param texture 传给 ODecal 的逻辑标识，应使用调用方自己的命名空间。
     * @param sprite 本次拼接产生的图块，多个材质键可以共用一张图集。
     */
    @JvmStatic
    fun register(texture: ResourceLocation, sprite: TextureAtlasSprite) {
        regions[texture] = DecalSpriteRegion(sprite)
    }

    /** 拼接后重新发布专用图集，移除资源包已经撤下的图块及失效的 UV。 */
    internal fun onStitched(event: TextureAtlasStitchedEvent) {
        replaceAtlas(event.atlas.location(), event.atlas.textures)
    }

    internal fun replaceAtlas(location: ResourceLocation, sprites: Map<ResourceLocation, TextureAtlasSprite>) {
        regions.values.removeIf { it.atlas == location }
        if (location == ATLAS) {
            sprites.forEach { (name, sprite) ->
                if (name == MissingTextureAtlasSprite.getLocation()) return@forEach
                val region = DecalSpriteRegion(sprite)
                regions[name] = region
                // 目录源的文件路径和图块名指向同一个区域，显式图块名优先。
                if (name.path.startsWith("decals/")) {
                    regions.putIfAbsent(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(name), region)
                }
            }
        }
    }

    internal fun region(texture: ResourceLocation): DecalSpriteRegion? = regions[texture]

    /** 返回当前实际绑定的图集或独立纹理，供外部绘制器选取缓冲。 */
    @JvmStatic
    fun texture(texture: ResourceLocation): ResourceLocation = regions[texture]?.atlas ?: texture
}

/**
 * 仅保存 UV 和纹理标识。每次拼接使用新实例，长期缓存的烘焙顶点可按身份检测失效。
 * 端点内缩 1/1024 像素，并在大图集上保证至少一个浮点间隔，防止最近邻采样越界。
 */
internal class DecalSpriteRegion(sprite: TextureAtlasSprite) {
    val atlas = sprite.atlasLocation()
    private val u0 = sprite.u0
    private val v0 = sprite.v0
    private val du = sprite.u1 - u0
    private val dv = sprite.v1 - v0
    private val minU = maxOf(Math.nextUp(u0), sprite.getU(1f / (1024 * sprite.contents().width())))
    private val maxU = minOf(Math.nextDown(sprite.u1), sprite.getU(1f - 1f / (1024 * sprite.contents().width())))
    private val minV = maxOf(Math.nextUp(v0), sprite.getV(1f / (1024 * sprite.contents().height())))
    private val maxV = minOf(Math.nextDown(sprite.v1), sprite.getV(1f - 1f / (1024 * sprite.contents().height())))

    fun u(value: Float) = (u0 + du * value).coerceIn(minU, maxU)
    fun v(value: Float) = (v0 + dv * value).coerceIn(minV, maxV)
}
