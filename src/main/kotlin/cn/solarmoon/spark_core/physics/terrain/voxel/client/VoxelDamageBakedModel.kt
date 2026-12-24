package cn.solarmoon.spark_core.physics.terrain.voxel.client

import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSolidMaskCache
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.block.model.BakedQuad
import net.minecraft.client.resources.model.BakedModel
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.util.RandomSource
import net.minecraft.world.level.BlockAndTintGetter
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.neoforged.neoforge.client.model.BakedModelWrapper
import net.neoforged.neoforge.client.model.data.ModelData
import net.neoforged.neoforge.client.model.data.ModelProperty

/**
 * 地形微体素破坏的方块模型包装器。
 *
 * - 无损 Section 在 `getModelData` 入口即通过 `ClientVoxelDamage.affectsSection` O(1) 早退；
 * - 受损方块裁剪外表面并烘焙 6 向孔洞内壁；
 * - 邻接受损方块的被遮挡外表面自动补绘，避免透过弹孔看到地下虚空。
 */
class VoxelDamageBakedModel(original: BakedModel) : BakedModelWrapper<BakedModel>(original) {

    class DamageData(
        val holes: LongArray?,
        val version: Int,
        val solid: LongArray?,
        val openNeighborMask: Int
    )

    companion object {
        val DAMAGE_PROPERTY: ModelProperty<DamageData> = ModelProperty()
        private val DIRECTIONS = Direction.entries.toTypedArray()
    }

    override fun getModelData(
        level: BlockAndTintGetter,
        pos: BlockPos,
        state: BlockState,
        modelData: ModelData
    ): ModelData {
        val base = originalModel.getModelData(level, pos, state, modelData)
        if (!ClientVoxelDamage.affectsSection(pos)) return base

        val self = ClientVoxelDamage.get(pos)
        var openNeighbors = 0
        for (face in DIRECTIONS) {
            val next = pos.relative(face)
            if (ClientVoxelDamage.get(next) != null && !Block.shouldRenderFace(state, level, pos, face, next)) {
                openNeighbors = openNeighbors or (1 shl face.ordinal)
            }
        }
        if (self == null && openNeighbors == 0) return base

        val solid = if (self != null) VoxelSolidMaskCache.getMask(state) else null
        val damage = DamageData(self?.holes, self?.version ?: 0, solid, openNeighbors)
        return base.derive().with(DAMAGE_PROPERTY, damage).build()
    }

    override fun getQuads(
        state: BlockState?,
        side: Direction?,
        random: RandomSource,
        extraData: ModelData,
        renderType: RenderType?
    ): List<BakedQuad> {
        val damage = extraData.get(DAMAGE_PROPERTY)
        val originals = originalModel.getQuads(state, side, random, extraData, renderType)
        if (damage == null || state == null) return originals

        // 仅对自身受损的方块启用网格缓存（version 全局单调唯一）；
        // 仅因邻块有洞而补绘单面的无损方块直接复用原模型随机旋转结果，且本身为 O(1)
        val cacheKey = if (damage.holes != null && damage.version > 0) {
            VoxelDamageMeshBuilder.CacheKey(
                state = state,
                damageVersion = damage.version,
                openNeighborMask = damage.openNeighborMask,
                sideOrdinal = side?.ordinal ?: -1,
                layer = renderType
            )
        } else null
        if (cacheKey != null) {
            VoxelDamageMeshBuilder.getCachedQuads(cacheKey)?.let { return it }
        }

        val result = ArrayList<BakedQuad>(originals.size + 8)
        emitOuterQuads(originals, damage.holes, result)

        if (side == null) {
            // 补绘因邻块有洞而暴露的原本被剔除的外表面
            if (damage.openNeighborMask != 0) {
                for (face in DIRECTIONS) {
                    if ((damage.openNeighborMask and (1 shl face.ordinal)) != 0) {
                        val faceQuads = originalModel.getQuads(state, face, random, extraData, renderType)
                        emitOuterQuads(faceQuads, damage.holes, result)
                    }
                }
            }
            // 在主渲染层生成孔洞内壁（避免草方块等多层方块重复绘制两次内壁）
            if (damage.holes != null && damage.solid != null && isPrimaryRenderType(state, random, extraData, renderType)) {
                val sprite = originalModel.getParticleIcon(extraData)
                VoxelDamageMeshBuilder.buildInteriorWalls(damage.solid, damage.holes, sprite, -1, result)
            }
        }

        if (cacheKey != null) {
            VoxelDamageMeshBuilder.putCachedQuads(cacheKey, result)
        }
        return result
    }

    private fun emitOuterQuads(source: List<BakedQuad>, holes: LongArray?, out: MutableList<BakedQuad>) {
        if (holes == null) {
            out.addAll(source)
        } else {
            for (quad in source) {
                VoxelDamageMeshBuilder.cutOuterQuad(quad, holes, out)
            }
        }
    }

    private fun isPrimaryRenderType(
        state: BlockState,
        random: RandomSource,
        data: ModelData,
        renderType: RenderType?
    ): Boolean {
        if (renderType == null) return true
        val types = originalModel.getRenderTypes(state, random, data)
        if (types.isEmpty) return renderType == RenderType.solid()
        return renderType == types.iterator().next()
    }
}
