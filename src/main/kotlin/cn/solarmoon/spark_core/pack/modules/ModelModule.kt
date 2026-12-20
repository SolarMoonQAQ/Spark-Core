package cn.solarmoon.spark_core.pack.modules

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.origin.*
import cn.solarmoon.spark_core.pack.diagnostic.PackCodec
import cn.solarmoon.spark_core.pack.diagnostic.PackContentException
import cn.solarmoon.spark_core.pack.graph.SparkPackage
import cn.solarmoon.spark_core.util.div
import cn.solarmoon.spark_core.util.toRadians
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.GsonHelper
import net.minecraft.world.phys.Vec3
import org.joml.Vector2i

class ModelModule: SparkPackModule {

    override val id: String = "models"

    override fun onStart(isClientSide: Boolean, fromServer: Boolean) {
        if (fromServer) OModel.ORIGINS.clear()
    }

    override fun read(
        namespace: String,
        pathSegments: List<String>,
        fileName: String,
        content: ByteArray,
        pack: SparkPackage,
        isClientSide: Boolean, fromServer: Boolean
    ) {
        if (!fromServer) return
        if (pathSegments.isEmpty()) {
            throw PackContentException(
                Component.translatableWithFallback(
                    "spark_core.pack.error.model_path",
                    "Model path must point to a model parent (e.g. minecraft/models/entity/player.json).",
                )
            )
        }
        val json = PackCodec.parse(content)
        val geometryArray = json.asJsonObject.getAsJsonArray("minecraft:geometry")
        val geometry = geometryArray.first().asJsonObject
        val bonesArray = geometry.getAsJsonArray("bones")
        val id = ResourceLocation.fromNamespaceAndPath(namespace, fileName.removeSuffix(".json"))

        // 单独读取贴图长宽
        val texture = geometry.getAsJsonObject("description")
        val coord = Vector2i(GsonHelper.getAsInt(texture, "texture_width"), GsonHelper.getAsInt(texture, "texture_height"))

        val bones = linkedMapOf<String, OBone>()
        for (entry in bonesArray) {
            // 在本次解析的 JSON 中分离网格，避免 OBone.CODEC 先按默认的 16×16 烘焙一次。
            val rawMesh = if (entry.isJsonObject) entry.asJsonObject.remove("poly_mesh") else null
            val bone = PackCodec.read(OBone.CODEC, entry)
            val mesh = rawMesh?.let {
                try {
                    if (!it.isJsonObject) throw PackContentException(Component.literal("expected an object"))
                    val data = it.asJsonObject
                    data.addProperty("texture_width", coord.x)
                    data.addProperty("texture_height", coord.y)
                    PackCodec.read(OMesh.CODEC, data)
                } catch (e: PackContentException) {
                    throw PackContentException(Component.translatableWithFallback(
                        "spark_core.pack.error.model_mesh", "Model %s, bone %s, poly_mesh %s",
                        id.toString(), bone.name, e.userMessage
                    ), e)
                }
            }

            // 应用长宽和修正到所有方块
            val cubes = bone.cubes.map { cube ->
                OCube(
                    Vec3(-cube.originPos.x - cube.size.x, cube.originPos.y, cube.originPos.z).div(16.0),
                    cube.size.div(16.0),
                    cube.pivot.multiply(-1.0, 1.0, 1.0).div(16.0),
                    cube.rotation.multiply(-1.0, -1.0, 1.0).toRadians(),
                    cube.inflate.div(16),
                    cube.uvUnion,
                    cube.mirror,
                    coord.x,
                    coord.y
                )
            }.toMutableList()
            
            val locators = bone.locators.mapValues { (_, value) ->
                OLocator(
                    value.offset.div(16.0).multiply(-1.0, 1.0, 1.0),
                    value.rotation.multiply(-1.0, -1.0, 1.0).toRadians()
                )
            }
            
            bones[bone.name] = OBone(
                bone.name,
                bone.parentName,
                bone.pivot.multiply(-1.0, 1.0, 1.0).div(16.0),
                bone.rotation.multiply(-1.0, -1.0, 1.0).toRadians(),
                LinkedHashMap(locators),
                ArrayList(cubes),
                mesh,
                bone.ikWeight
            )
        }
        OModel.ORIGINS[ModelIndex(pathSegments[0], id)] = OModel(coord.x, coord.y, bones)
    }
    
    override fun onFinish(isClientSide: Boolean, fromServer: Boolean) {
        SparkCore.logger("模型加载器").info("\n\uD83D\uDEB6已加载模型\uD83D\uDEB6\n✅${OModel.ORIGINS.map { it.key }}\n")
    }

}
