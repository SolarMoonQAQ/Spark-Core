package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.NativeLoader
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.collision.PhysicsRayTestResult
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Vector3f
import net.minecraft.SharedConstants
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.StairBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Half
import net.minecraft.world.level.block.state.properties.SlabType
import net.minecraft.world.level.block.state.properties.StairsShape
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/**
 * 验证 [BlockMerger] 的三通道合并与跨层同矩形竖向堆叠：
 * - 16 格宽楼梯与半砖无缝合并（底板当半砖、上台阶合并成条、内外角融进直梯）
 * - 完整方块跨 Y 同矩形堆叠（实心地下 / 墙 / 柱）且绝不捅碎平地地板
 * - 上下叠放楼梯不切碎上层底板，上下半砖相接可竖向合并
 * - 混合三通道 section 的 Bullet 射线几何精确无误
 */
class BlockMergerTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrap() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            NativeLoader.load(SparkCore.MOD_ID)
        }
    }

    private fun buildSectionBody(
        shapeManager: BlockShapeManager,
        result: BlockMerger.SectionMergeResult
    ): PhysicsRigidBody {
        val compound = CompoundCollisionShape((result.mergedBoxes.size + result.complexBlocks.size).coerceAtLeast(1))
        for (box in result.mergedBoxes) {
            compound.addChildShape(box.toCollisionShape(shapeManager), box.centerX, box.centerY, box.centerZ)
        }
        for (entry in result.complexBlocks) {
            val baseX = entry.x + 0.5f - 8f
            val baseY = entry.y + 0.5f - 8f
            val baseZ = entry.z + 0.5f - 8f
            for (piece in shapeManager.getBoxPieces(entry.state)) {
                compound.addChildShape(
                    piece.shape,
                    baseX + piece.offsetX,
                    baseY + piece.offsetY,
                    baseZ + piece.offsetZ
                )
            }
        }
        val body = PhysicsRigidBody(compound, 0f)
        // section 原点在 [0, 16)³ 的中心 (8, 8, 8)，与 PhysicsChunkSection 一致
        body.setPhysicsLocation(Vector3f(8f, 8f, 8f))
        return body
    }

    private fun withSectionSpace(
        shapeManager: BlockShapeManager,
        result: BlockMerger.SectionMergeResult,
        block: (PhysicsSpace) -> Unit
    ) {
        val space = PhysicsSpace(PhysicsSpace.BroadphaseType.DBVT)
        val body = buildSectionBody(shapeManager, result)
        space.addCollisionObject(body)
        try {
            block(space)
        } finally {
            space.removeCollisionObject(body)
        }
    }

    private fun rayHitYDown(space: PhysicsSpace, x: Float, z: Float, startY: Float = 16.5f, endY: Float = -0.5f): Float? {
        val hits = ArrayList<PhysicsRayTestResult>()
        space.rayTest(Vector3f(x, startY, z), Vector3f(x, endY, z), hits)
        val closest = hits.minByOrNull { it.hitFraction } ?: return null
        return startY + (endY - startY) * closest.hitFraction
    }

    private fun hasRayHit(space: PhysicsSpace, from: Vector3f, to: Vector3f): Boolean {
        val hits = ArrayList<PhysicsRayTestResult>()
        space.rayTest(from, to, hits)
        return hits.isNotEmpty()
    }

    @Test
    fun `16 格宽直楼梯按东西或南北摆放均合并为 2 个盒且几何精确`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)

        val northStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val northRow = merger.mergeSection { _, y, z ->
            if (y == 2 && z == 5) northStair else null
        }

        assertTrue(northRow.complexBlocks.isEmpty(), "楼梯应走半格合并通道而非复杂兜底")
        assertEquals(2, northRow.mergedBoxes.size, "16 格宽直楼梯应合并为 1 块底板 + 1 条高台阶")
        assertTrue(BlockMerger.MergedBox(0, 4, 10, 32, 5, 12) in northRow.mergedBoxes)
        assertTrue(BlockMerger.MergedBox(0, 5, 10, 32, 6, 11) in northRow.mergedBoxes)

        withSectionSpace(shapeManager, northRow) { space ->
            for (x in listOf(0.5f, 7.5f, 15.5f)) {
                assertEquals(3.0f, rayHitYDown(space, x, 5.25f)!!, 1.0e-3f)
                assertEquals(2.5f, rayHitYDown(space, x, 5.75f)!!, 1.0e-3f)
            }
            assertFalse(hasRayHit(space, Vector3f(-0.5f, 2.75f, 5.75f), Vector3f(16.5f, 2.75f, 5.75f)))
            assertTrue(hasRayHit(space, Vector3f(-0.5f, 2.75f, 5.25f), Vector3f(16.5f, 2.75f, 5.25f)))
        }

        // 沿 Z 方向铺 16 格宽（朝东）同样合并为 2 个盒
        val eastStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.EAST)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val eastRow = merger.mergeSection { x, y, _ ->
            if (y == 0 && x == 3) eastStair else null
        }
        assertEquals(2, eastRow.mergedBoxes.size, "沿 Z 方向 16 格宽直楼梯同样应合并为 2 个盒")
    }

    @Test
    fun `楼梯底板与相邻下半砖无缝合并为同一块大板`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)

        val northStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val lowerSlab = Blocks.STONE_SLAB.defaultBlockState()
            .setValue(SlabBlock.TYPE, SlabType.BOTTOM)

        val result = merger.mergeSection { _, y, z ->
            when {
                y == 0 && z == 4 -> northStair
                y == 0 && z in 5..7 -> lowerSlab
                else -> null
            }
        }

        assertTrue(result.complexBlocks.isEmpty())
        assertEquals(2, result.mergedBoxes.size, "楼梯底板与相邻 3 排下半砖应合并成 1 块大底板 + 1 条高台阶")
        assertTrue(BlockMerger.MergedBox(0, 0, 8, 32, 1, 16) in result.mergedBoxes)
        assertTrue(BlockMerger.MergedBox(0, 1, 8, 32, 2, 9) in result.mergedBoxes)
    }

    @Test
    fun `L 形内角与外角楼梯合并进直梯且射线匹配原版象限`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)

        val northStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val westStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.WEST)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val innerCorner = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)

        // L 形内角拐角楼梯：(2,0,2) 内角 + (3..6,0,2) 朝北直梯 + (2,0,3..6) 朝西直梯
        val result = merger.mergeSection { x, y, z ->
            when {
                y != 0 -> null
                x == 2 && z == 2 -> innerCorner
                x in 3..6 && z == 2 -> northStair
                x == 2 && z in 3..6 -> westStair
                else -> null
            }
        }

        // 下半层 L 形（2 块），上半层 L 形高台阶（2 块），共 4 块（未合并时 9 块楼梯共 19 个子盒）
        assertEquals(4, result.mergedBoxes.size, "L 形内角楼梯整段应合并为 4 个盒（底板 2 + 高台阶 2）")

        withSectionSpace(shapeManager, result) { space ->
            // 内角块 (2,0,2)：西北/东北/西南三个象限高 1.0，东南象限低 0.5
            assertEquals(1.0f, rayHitYDown(space, 2.25f, 2.25f)!!, 1.0e-3f)
            assertEquals(1.0f, rayHitYDown(space, 2.75f, 2.25f)!!, 1.0e-3f)
            assertEquals(1.0f, rayHitYDown(space, 2.25f, 2.75f)!!, 1.0e-3f)
            assertEquals(0.5f, rayHitYDown(space, 2.75f, 2.75f)!!, 1.0e-3f)
            // 朝北直梯与朝西直梯均保持精确踏面
            assertEquals(1.0f, rayHitYDown(space, 5.5f, 2.25f)!!, 1.0e-3f)
            assertEquals(0.5f, rayHitYDown(space, 5.5f, 2.75f)!!, 1.0e-3f)
            assertEquals(1.0f, rayHitYDown(space, 2.25f, 5.5f)!!, 1.0e-3f)
            assertEquals(0.5f, rayHitYDown(space, 2.75f, 5.5f)!!, 1.0e-3f)
        }
    }

    @Test
    fun `完整方块跨 Y 同矩形堆叠且下方立柱不会捅碎上层整块平地`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)
        val stone = Blocks.STONE.defaultBlockState()

        // 1. 16×16×16 全满 section → 1 个盒
        val fullSection = merger.mergeSection { _, _, _ -> stone }
        assertEquals(1, fullSection.mergedBoxes.size)
        assertEquals(BlockMerger.MergedBox(0, 0, 0, 32, 32, 32), fullSection.mergedBoxes[0])

        // 2. 16×10×1 围墙 → 1 个盒
        val wall = merger.mergeSection { _, y, z ->
            if (y in 2..11 && z == 4) stone else null
        }
        assertEquals(1, wall.mergedBoxes.size)
        assertEquals(BlockMerger.MergedBox(0, 4, 8, 32, 24, 10), wall.mergedBoxes[0])

        // 3. 关键不变量：y=0 放 1×1 柱子，y=1 放整块 16×16 地板 → 必须严格保持 2 块（地板绝不能被柱子切碎）
        val pillarUnderFloor = merger.mergeSection { x, y, z ->
            when {
                y == 0 && x == 0 && z == 0 -> stone
                y == 1 -> stone
                else -> null
            }
        }
        assertEquals(2, pillarUnderFloor.mergedBoxes.size, "下方立柱绝不能打穿上方整块平地")
        assertTrue(BlockMerger.MergedBox(0, 0, 0, 2, 2, 2) in pillarUnderFloor.mergedBoxes)
        assertTrue(BlockMerger.MergedBox(0, 2, 0, 32, 4, 32) in pillarUnderFloor.mergedBoxes)
    }

    @Test
    fun `上下叠放楼梯不切碎上层底板且上下半砖相接可竖向合并`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)

        val northStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)

        // y=0 与 y=1 垂直叠放两排同向楼梯：下层高台阶不得向上切入上层底板
        val stackedStairs = merger.mergeSection { _, y, z ->
            if (y in 0..1 && z == 2) northStair else null
        }
        assertEquals(4, stackedStairs.mergedBoxes.size, "上下叠放两排楼梯应保持 4 个完整长条（每层底板 1 + 高台阶 1）")
        assertTrue(BlockMerger.MergedBox(0, 2, 4, 32, 3, 6) in stackedStairs.mergedBoxes, "上层楼梯底板必须完整不断开")

        // 上半砖(y=0) 直接紧贴 下半砖(y=1) → 跨半层竖向合并为 1 块 Y∈[0.5, 1.5]
        val upperSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP)
        val lowerSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM)
        val stackedSlabs = merger.mergeSection { _, y, _ ->
            when (y) {
                0 -> upperSlab
                1 -> lowerSlab
                else -> null
            }
        }
        assertEquals(1, stackedSlabs.mergedBoxes.size, "相邻半层同范围上下半砖应竖向合并成 1 块")
        assertEquals(BlockMerger.MergedBox(0, 1, 0, 32, 3, 32), stackedSlabs.mergedBoxes[0])
    }

    @Test
    fun `三通道混合场景正确分流且合并盒共享 BoxCollisionShape 池`() {
        val shapeManager = BlockShapeManager()
        val merger = BlockMerger(shapeManager)

        val stone = Blocks.STONE.defaultBlockState()
        val stair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        val cauldron = Blocks.CAULDRON.defaultBlockState()
        val fence = Blocks.OAK_FENCE.defaultBlockState()

        val result = merger.mergeSection { x, y, z ->
            when {
                y == 0 -> stone
                y == 1 && z == 4 && x in 2..6 -> stair
                y == 1 && x == 10 && z == 10 -> cauldron
                y == 1 && x == 12 && z == 10 -> fence
                else -> null
            }
        }

        // 完整地板 1 块 + 楼梯底板/高台阶 2 块 = 3 块合并盒；炼药锅与栅栏 2 块进入复杂通道
        assertEquals(3, result.mergedBoxes.size)
        assertEquals(2, result.complexBlocks.size)

        withSectionSpace(shapeManager, result) { space ->
            assertEquals(1.0f, rayHitYDown(space, 0.5f, 0.5f)!!, 1.0e-3f)
            assertEquals(2.0f, rayHitYDown(space, 4.5f, 4.25f)!!, 1.0e-3f)
            assertEquals(1.5f, rayHitYDown(space, 4.5f, 4.75f)!!, 1.0e-3f)
            assertEquals(1.25f, rayHitYDown(space, 10.5f, 10.5f)!!, 1.0e-3f)
            assertTrue(hasRayHit(space, Vector3f(11.5f, 2.25f, 10.5f), Vector3f(13.5f, 2.25f, 10.5f)))
        }

        // 同尺寸合并盒复用同一个 BoxCollisionShape 实例
        val boxA = BlockMerger.MergedBox(0, 0, 0, 32, 2, 32).toCollisionShape(shapeManager)
        val boxB = BlockMerger.MergedBox(0, 4, 0, 32, 6, 32).toCollisionShape(shapeManager)
        assertSame(boxA, boxB, "相同半轴尺寸的合并盒应共享 BoxCollisionShape 实例")
    }
}
