package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.util.FluidCollisionUtil
import com.google.gson.Gson
import com.google.gson.JsonElement
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener
import net.minecraft.tags.TagKey
import net.minecraft.util.GsonHelper
import net.minecraft.util.profiling.ProfilerFiller
import net.minecraft.world.level.material.Fluid
import net.minecraftforge.event.AddReloadListenerEvent
import net.minecraftforge.eventbus.api.SubscribeEvent

/**
 * 流体物理属性的 1.20.1 数据加载替代实现（无 DataMap）。
 *
 * 读取 `data/<namespace>/data_maps/fluid` 下的 JSON 文件，结构与方块数据一致。
 * 未命中的流体使用 [FluidPhysicsData.DEFAULT]。
 */
object FluidPhysicsDataMaps {

    private val GSON = Gson()
    private val DEFAULT = FluidPhysicsData.DEFAULT

    private data class Rules(
        val byId: Map<ResourceLocation, FluidPhysicsData>,
        val byTag: Map<TagKey<Fluid>, FluidPhysicsData>
    )

    @Volatile
    private var rules = Rules(emptyMap(), emptyMap())

    private val reloadListener = object : SimpleJsonResourceReloadListener(GSON, "data_maps/fluid") {
        override fun apply(
            objects: Map<ResourceLocation, JsonElement>,
            server: ResourceManager,
            profiler: ProfilerFiller
        ) {
            val byId = linkedMapOf<ResourceLocation, FluidPhysicsData>()
            val byTag = linkedMapOf<TagKey<Fluid>, FluidPhysicsData>()

            for ((source, json) in objects) {
                try {
                    val values = json.asJsonObject.getAsJsonObject("values") ?: continue
                    for ((selector, raw) in values.entrySet()) {
                        val obj = raw.asJsonObject
                        val data = FluidPhysicsData(
                            density = GsonHelper.getAsFloat(obj, "density", DEFAULT.density),
                            viscosity = GsonHelper.getAsFloat(obj, "viscosity", DEFAULT.viscosity),
                            dragCoefficient = GsonHelper.getAsFloat(obj, "drag_coefficient", DEFAULT.dragCoefficient),
                            buoyancyEnabled = GsonHelper.getAsBoolean(obj, "buoyancy_enabled", DEFAULT.buoyancyEnabled),
                            surfaceBias = GsonHelper.getAsFloat(obj, "surface_bias", DEFAULT.surfaceBias)
                        )
                        if (selector.startsWith("#")) {
                            val id = ResourceLocation.tryParse(selector.substring(1)) ?: continue
                            byTag[TagKey.create(Registries.FLUID, id)] = data
                        } else {
                            val id = ResourceLocation.tryParse(selector) ?: continue
                            byId[id] = data
                        }
                    }
                } catch (error: Exception) {
                    SparkCore.LOGGER.warn("解析流体物理数据失败: {}", source, error)
                }
            }

            rules = Rules(byId, byTag)
            SparkCore.LOGGER.info(
                "已加载流体物理数据: {} 个流体条目, {} 个标签条目",
                byId.size, byTag.size
            )
            FluidCollisionUtil.invalidateFluidCache()
        }
    }

    @JvmStatic
    fun getData(fluid: Fluid): FluidPhysicsData? {
        val current = rules
        val holder = fluid.builtInRegistryHolder()
        val id = holder.key().location()
        current.byId[id]?.let { return it }
        for ((tag, data) in current.byTag) {
            if (holder.`is`(tag)) return data
        }
        return null
    }

    @SubscribeEvent
    fun onAddReloadListener(event: AddReloadListenerEvent) {
        event.addListener(reloadListener)
    }
}
