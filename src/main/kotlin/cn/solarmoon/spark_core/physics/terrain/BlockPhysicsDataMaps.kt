package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.util.BlockCollisionUtil
import com.google.gson.Gson
import com.google.gson.JsonElement
import net.minecraft.core.Registry
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener
import net.minecraft.tags.TagKey
import net.minecraft.util.GsonHelper
import net.minecraft.util.profiling.ProfilerFiller
import net.minecraft.world.level.block.Block
import net.minecraftforge.event.AddReloadListenerEvent
import net.minecraftforge.eventbus.api.SubscribeEvent

/**
 * 方块物理属性的 1.20.1 数据加载替代实现。
 *
 * 1.21.1 NeoForge 使用 DataMap 注册 `Registries.BLOCK` 的数据；1.20.1 Forge 没有 DataMap，
 * 因此在服务端资源重载时读取相同路径 `data/<namespace>/data_maps/block` 下的 JSON 文件，
 * 解析其中的 `values` 映射到方块 id 或 `#tag`。查询结果仍由 [BlockCollisionUtil] 按方块缓存。
 */
object BlockPhysicsDataMaps {

    private val GSON = Gson()

    private data class Rules(
        val byId: Map<ResourceLocation, BlockPhysicsData>,
        val byTag: Map<TagKey<Block>, BlockPhysicsData>
    )

    @Volatile
    private var rules = Rules(emptyMap(), emptyMap())

    private val reloadListener = object : SimpleJsonResourceReloadListener(GSON, "data_maps/block") {
        override fun apply(
            objects: Map<ResourceLocation, JsonElement>,
            server: ResourceManager,
            profiler: ProfilerFiller
        ) {
            val byId = linkedMapOf<ResourceLocation, BlockPhysicsData>()
            val byTag = linkedMapOf<TagKey<Block>, BlockPhysicsData>()

            for ((source, json) in objects) {
                try {
                    val values = json.asJsonObject.getAsJsonObject("values") ?: continue
                    for ((selector, raw) in values.entrySet()) {
                        val obj = raw.asJsonObject
                        val data = BlockPhysicsData(
                            friction = GsonHelper.getAsFloat(obj, "friction", 0.7f),
                            rollingFriction = GsonHelper.getAsFloat(obj, "rolling_friction", 1f),
                            restitution = GsonHelper.getAsFloat(obj, "restitution", 0.3f),
                            baseSlip = GsonHelper.getAsFloat(obj, "base_slip", 0f),
                            slipFactor = GsonHelper.getAsFloat(obj, "slip_factor", 1f)
                        )
                        if (selector.startsWith("#")) {
                            val id = ResourceLocation.tryParse(selector.substring(1)) ?: continue
                            byTag[TagKey.create(Registries.BLOCK, id)] = data
                        } else {
                            val id = ResourceLocation.tryParse(selector) ?: continue
                            byId[id] = data
                        }
                    }
                } catch (error: Exception) {
                    SparkCore.LOGGER.warn("解析方块物理数据失败: {}", source, error)
                }
            }

            rules = Rules(byId, byTag)
            SparkCore.LOGGER.info(
                "已加载方块物理数据: {} 个方块条目, {} 个标签条目",
                byId.size, byTag.size
            )
            BlockCollisionUtil.invalidatePhysicsCache()
        }
    }

    /** 查询方块显式配置的物理数据；没有命中时返回 null，由调用方使用默认值。 */
    @JvmStatic
    fun getData(block: Block): BlockPhysicsData? {
        val current = rules
        val holder = block.builtInRegistryHolder()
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
