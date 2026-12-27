package cn.solarmoon.spark_core.animation.model.origin

import net.minecraft.resources.ResourceLocation

/**
 * 可复用的贴花定义，包含材质及投影盒参数，不包含接收骨骼或运行时网格。
 * 宽、高、深是投影器空间中的全长，必须为有限正数。
 *
 * @property texture 独立纹理的资源标识或客户端 DecalSprites 中的图块名。网格使用图块内的单位 UV。
 * @property minFacingCos 几何法线在投影器空间中与 `+Z` 的夹角余弦下限，范围为 `[0, 1]`，默认 `0.1`。
 * @property colorRgba 按 `0xRRGGBBAA` 打包的染色与透明度，默认为不透明白色。
 */
data class ODecal @JvmOverloads constructor(
    val texture: ResourceLocation,
    val width: Double,
    val height: Double,
    val depth: Double,
    val minFacingCos: Double = 0.1,
    val colorRgba: Int = -1
) {
    init {
        require(width > 0.0 && width.isFinite() && height > 0.0 && height.isFinite() &&
            depth > 0.0 && depth.isFinite()) { "Decal dimensions must be positive and finite" }
        require(minFacingCos in 0.0..1.0) { "Decal minFacingCos must be in [0, 1]" }
    }
}
