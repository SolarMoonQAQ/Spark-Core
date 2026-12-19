package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.ModelSkeletonBinding
import cn.solarmoon.spark_core.animation.model.surface.SurfaceGeometry
import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.minecraft.resources.ResourceLocation

/**
 * 以服务端为根基的模型数据，客户端只能调用，不可以试图在客户端修改！
 */
data class OModel(
    val textureWidth: Int,
    val textureHeight: Int,
    val bones: LinkedHashMap<String, OBone>,
) {
    /** 按资源实例惰性提取；共享同一原始模型的实例复用静态表面数据。 */
    internal val surfaceGeometry by lazy { SurfaceGeometry.extract(this) }

    /** 原始资源只共享骨架定义和模型换算规则，各模型实例单独持有求解姿态。 */
    val skeletonBinding by lazy { ModelSkeletonBinding(this) }
    val skeleton get() = skeletonBinding.skeleton

    val locators: LinkedHashMap<String, OLocator> = LinkedHashMap()

    init {
        bones.values.forEach {
            it.rootModel = this
            this.locators.putAll(it.locators)
        }
    }

    /**
     * 安全获取指定名称的骨骼
     * @throws NullPointerException 找不到名称为[name]的骨骼
     */
    fun getBone(name: String) = bones[name]

    fun getLocator(name: String) = locators[name]

    fun hasBone(name: String) = bones[name] != null

    companion object {
        @JvmStatic
        fun getOrEmpty(id: ModelIndex?) = ORIGINS[id] ?: EMPTY

        /**
         * 地图加载后读取的原始模型数据，最好不要修改
         */
        @JvmStatic
        var ORIGINS = linkedMapOf<ModelIndex, OModel>()

        @JvmStatic
        val EMPTY get() = OModel(0, 0, linkedMapOf())

        @JvmStatic
        val CODEC: Codec<OModel> = RecordCodecBuilder.create {
            it.group(
                Codec.INT.fieldOf("textureWidth").forGetter { it.textureWidth },
                Codec.INT.fieldOf("textureHeight").forGetter { it.textureHeight },
                OBone.MAP_CODEC.fieldOf("bones").forGetter { it.bones }
            ).apply(it, ::OModel)
        }

        @JvmStatic
        val STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.INT, OModel::textureWidth,
            ByteBufCodecs.INT, OModel::textureHeight,
            OBone.MAP_STREAM_CODEC, OModel::bones,
            ::OModel
        )

        @JvmStatic
        val ORIGIN_MAP_STREAM_CODEC = ByteBufCodecs.map(
            ::LinkedHashMap,
            ResourceLocation.STREAM_CODEC,
            STREAM_CODEC
        )
    }

}
