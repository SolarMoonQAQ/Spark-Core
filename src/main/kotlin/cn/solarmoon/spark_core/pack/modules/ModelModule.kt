package cn.solarmoon.spark_core.pack.modules

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.animation.model.ModelIndex
import cn.solarmoon.spark_core.animation.model.origin.*
import cn.solarmoon.spark_core.pack.diagnostic.PackCodec
import cn.solarmoon.spark_core.pack.diagnostic.PackContentException
import cn.solarmoon.spark_core.pack.graph.SparkPackage
import cn.solarmoon.spark_core.util.div
import cn.solarmoon.spark_core.util.toRadians
import com.google.gson.JsonElement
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

        val bones = PackCodec.read(OBone.MAP_CODEC, bonesArray).mapValues { boneEntry ->
            val bone = boneEntry.value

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
            
            // 解析mesh数据
            val mesh = parseMeshFromBone(boneEntry.key, bonesArray, coord.x, coord.y)
            mesh?.polygons?.forEachIndexed { faceIndex, polygon ->
                if (!polygon.supportsConvexFan()) {
                    throw PackContentException(Component.translatableWithFallback(
                        "spark_core.pack.error.model_mesh_face",
                        "Model %s, bone %s, poly_mesh face %s: expected a convex polygon with ordered vertices.",
                        id.toString(), bone.name, faceIndex
                    ))
                }
            }
            
            val locators = bone.locators.mapValues { (_, value) ->
                OLocator(
                    value.offset.div(16.0).multiply(-1.0, 1.0, 1.0),
                    value.rotation.multiply(-1.0, -1.0, 1.0).toRadians()
                )
            }
            
            OBone(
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
        OModel.ORIGINS[ModelIndex(pathSegments[0], id)] = OModel(coord.x, coord.y, LinkedHashMap(bones))
    }
    
    /**
     * 从骨骼JSON数据中解析mesh数据
     * 
     * @param boneName 骨骼名称
     * @param bonesArray 骨骼数组JSON
     * @param textureWidth 纹理宽度
     * @param textureHeight 纹理高度
     * @return 解析出的mesh（可为null）
     */
    private fun parseMeshFromBone(
        boneName: String,
        bonesArray: JsonElement,
        textureWidth: Int,
        textureHeight: Int
    ): OMesh? {
        // 查找对应骨骼的JSON数据
        val boneJson = bonesArray.asJsonArray.firstOrNull { bone ->
            bone.asJsonObject.get("name")?.asString == boneName
        } ?: return null
        
        val boneObj = boneJson.asJsonObject
        
        // 检查是否有poly_mesh字段
        val polyMeshElement = boneObj.get("poly_mesh")
        if (polyMeshElement != null && polyMeshElement.isJsonObject) {
            val polyMesh = polyMeshElement.asJsonObject
            
            // 解析mesh数据
            val normalizedUvs = polyMesh.get("normalized_uvs")?.asBoolean ?: true
            val positions = parseFloatArrayArray(polyMesh.get("positions"))
            val normals = parseFloatArrayArray(polyMesh.get("normals"))
            val uvs = parseFloatArrayArray(polyMesh.get("uvs"))
            val polys = parseIntArrayArrayArray(polyMesh.get("polys"))
            
            // 构建OMesh
            return OMesh.fromRawData(
                normalizedUvs = normalizedUvs,
                positions = positions,
                normals = normals,
                uvs = uvs,
                polys = polys,
                textureWidth = textureWidth,
                textureHeight = textureHeight
            )
        }
        
        return null
    }
    
    /**
     * 解析浮点数二维数组 [[x, y, z], ...]
     */
    private fun parseFloatArrayArray(element: JsonElement?): List<List<Float>> {
        if (element == null || !element.isJsonArray) return emptyList()
        
        return element.asJsonArray.map { innerElement ->
            if (innerElement.isJsonArray) {
                innerElement.asJsonArray.map { it.asFloat }
            } else {
                emptyList()
            }
        }
    }
    
    /**
     * 解析整数三维数组 [[[posIdx, normalIdx, uvIdx], ...], ...]
     */
    private fun parseIntArrayArrayArray(element: JsonElement?): List<List<List<Int>>> {
        if (element == null || !element.isJsonArray) return emptyList()
        
        return element.asJsonArray.map { polyElement ->
            if (polyElement.isJsonArray) {
                polyElement.asJsonArray.map { vertexElement ->
                    if (vertexElement.isJsonArray) {
                        vertexElement.asJsonArray.map { it.asInt }
                    } else {
                        emptyList()
                    }
                }
            } else {
                emptyList()
            }
        }
    }

    override fun onFinish(isClientSide: Boolean, fromServer: Boolean) {
        SparkCore.logger("模型加载器").info("\n\uD83D\uDEB6已加载模型\uD83D\uDEB6\n✅${OModel.ORIGINS.map { it.key }}\n")
    }

}
