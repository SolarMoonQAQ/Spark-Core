package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.IAnimatable
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.model.surface.ModelDecal
import cn.solarmoon.spark_core.animation.model.surface.ModelDecalProjection
import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance
import net.minecraft.resources.ResourceLocation
import java.util.UUID

class ModelInstance(
    val animatable: IAnimatable<*>,
    val index: ModelIndex
) {

    val origin get() = OModel.getOrEmpty(index)

    val pose = ModelPose(this)

    /** 与姿态同代的模型绑定。原始资源换代后由宿主重建实例。 */
    val skeletonBinding get() = pose.sourceOrigin.skeletonBinding

    /** 按需创建，仅由当前实例的姿态处理线程使用。 */
    val skeleton by lazy { SkeletonInstance(skeletonBinding.skeleton) }

    var textureLocation: ResourceLocation = ResourceLocation.fromNamespaceAndPath(index.location.namespace, "textures/${index.type}/${index.location.path}.png")

    private var decals: LinkedHashMap<UUID, ModelDecal>? = null
    private var decalGeometry: OModel? = null

    /** 渲染线程用来判断当前模型是否需要保持底模与贴花的提交顺序。 */
    internal val hasDecals: Boolean get() = decals != null

    /** 在客户端线程按 ID 查找贴花。可在投影前查重，以免重复裁剪。 */
    fun getDecal(id: UUID): ModelDecal? = if (decals == null) null else currentDecals(OModel.ORIGINS[index])?.get(id)

    /**
     * 在客户端线程添加为本实例当前几何生成的完整贴花。返回实际登记的贴花；
     * 若 ID 已存在，返回原项，不覆盖或改变其绘制位置。
     */
    fun addDecal(id: UUID, decal: ModelDecal): ModelDecal {
        val geometry = OModel.ORIGINS[index]
        val entries = currentDecals(geometry) ?: LinkedHashMap<UUID, ModelDecal>().also {
            decals = it
            decalGeometry = geometry
        }
        return entries.getOrPut(id) { decal }
    }

    /** 在客户端线程移除指定贴花，未登记时返回 `null`。不改变其余贴花的相对次序。 */
    fun removeDecal(id: UUID): ModelDecal? {
        val entries = decals ?: return null
        val removed = entries.remove(id)
        if (entries.isEmpty()) clearDecals()
        return removed
    }

    /** 在客户端线程释放本实例的全部贴花。 */
    fun clearDecals() {
        decals = null
        decalGeometry = null
    }

    /** 按插入顺序直接读取；仅在几何对象换代时重建网格，不借用动画姿态。 */
    internal fun decalValues(geometry: OModel): Collection<ModelDecal>? = currentDecals(geometry)?.values

    /** 同索引模型资源换代时，在主线程保留贴图选择和已有贴花，重新绑定骨骼。 */
    internal fun reloaded(): ModelInstance = ModelInstance(animatable, index).also { next ->
        next.textureLocation = textureLocation
        currentDecals(next.pose.sourceOrigin)?.forEach { (id, decal) -> next.addDecal(id, decal) }
    }

    private fun currentDecals(geometry: OModel?): LinkedHashMap<UUID, ModelDecal>? {
        val entries = decals ?: return null
        if (decalGeometry !== geometry) {
            val target = geometry ?: OModel.EMPTY
            entries.replaceAll { _, decal -> ModelDecalProjection.rebuild(decal, target) }
            decalGeometry = geometry
        }
        return entries
    }
}
