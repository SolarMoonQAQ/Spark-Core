package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.NativeLoader
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.collision.PhysicsRayTestResult
import com.jme3.bullet.collision.shapes.CollisionShape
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
 * 验证 [BlockShapeManager] 按真实 `VoxelShape.toAabbs()` 构建多子盒地形形状，
 * 覆盖直梯/内外角楼梯/倒置楼梯、上下半砖、空心炼药锅、高碰撞栅栏、超薄地毯边距与子盒池复用。
 */
class BlockShapeManagerTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrap() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            NativeLoader.load(SparkCore.MOD_ID)
        }
    }

    private fun withSingleBlockSpace(
        manager: BlockShapeManager,
        state: BlockState,
        testBody: (PhysicsSpace) -> Unit
    ) {
        val space = PhysicsSpace(PhysicsSpace.BroadphaseType.DBVT)
        val shape = manager.getCollisionShape(state)
        val body = PhysicsRigidBody(shape, 0f)
        // 与 PhysicsChunkSection 一致：方块中心在 (0.5, 0.5, 0.5)，方块占据 [0, 1]³
        body.setPhysicsLocation(Vector3f(0.5f, 0.5f, 0.5f))
        space.addCollisionObject(body)
        try {
            testBody(space)
        } finally {
            space.removeCollisionObject(body)
        }
    }

    private fun rayHitYDown(space: PhysicsSpace, x: Float, z: Float, startY: Float = 2.0f, endY: Float = -1.0f): Float? {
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
    fun `直楼梯生成真实台阶形状而非完整方块`() {
        val manager = BlockShapeManager()
        val stair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)

        assertEquals(0, manager.getMergeableShapeType(stair))
        assertFalse(manager.isMergeableShape(stair))
        assertFalse(manager.isXZFullShape(stair))

        val pieces = manager.getBoxPieces(stair)
        assertEquals(2, pieces.size, "直楼梯应拆成底板 + 高台阶 2 个子盒")
        assertTrue(manager.getCollisionShape(stair) is CompoundCollisionShape)

        // 朝北直楼梯：高台阶在北侧 z∈[0, 0.5]，低踏面在南侧 z∈[0.5, 1.0]
        withSingleBlockSpace(manager, stair) { space ->
            val highY = rayHitYDown(space, 0.5f, 0.25f)
            val lowY = rayHitYDown(space, 0.5f, 0.75f)
            assertEquals(1.0f, highY!!, 1.0e-3f, "高台阶顶面应为 y=1.0")
            assertEquals(0.5f, lowY!!, 1.0e-3f, "低踏面顶面应为 y=0.5，而不是完整方块的 1.0")

            // 水平射线穿过南侧上方缺口 (y=0.75, z=0.75) 必须无阻挡
            assertFalse(
                hasRayHit(space, Vector3f(-0.5f, 0.75f, 0.75f), Vector3f(1.5f, 0.75f, 0.75f)),
                "楼梯上方缺口应可穿透"
            )
            // 水平射线穿过北侧高台阶 (y=0.75, z=0.25) 必须命中
            assertTrue(
                hasRayHit(space, Vector3f(-0.5f, 0.75f, 0.25f), Vector3f(1.5f, 0.75f, 0.25f)),
                "楼梯高台阶侧面应有碰撞"
            )
        }
    }

    @Test
    fun `倒置楼梯与内外角楼梯匹配原版 VoxelShape 象限`() {
        val manager = BlockShapeManager()

        // 倒置直梯（朝北、上半）：顶层完整 [0.5, 1.0]，下层仅北侧 [0, 0.5] 有实心
        val topStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.TOP)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
        withSingleBlockSpace(manager, topStair) { space ->
            assertFalse(
                hasRayHit(space, Vector3f(-0.5f, 0.25f, 0.75f), Vector3f(1.5f, 0.25f, 0.75f)),
                "倒置楼梯下方缺口应可穿透"
            )
            assertTrue(
                hasRayHit(space, Vector3f(-0.5f, 0.25f, 0.25f), Vector3f(1.5f, 0.25f, 0.25f)),
                "倒置楼梯下方实心半块应命中"
            )
        }

        // 内角楼梯（3 个象限高 1.0，1 个象限低 0.5）
        val innerStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)
        withSingleBlockSpace(manager, innerStair) { space ->
            val quadrants = listOf(0.25f to 0.25f, 0.75f to 0.25f, 0.25f to 0.75f, 0.75f to 0.75f)
                .map { (x, z) -> rayHitYDown(space, x, z)!! }
            assertEquals(3, quadrants.count { kotlin.math.abs(it - 1.0f) < 1.0e-3f }, "内角楼梯应有 3 个高象限")
            assertEquals(1, quadrants.count { kotlin.math.abs(it - 0.5f) < 1.0e-3f }, "内角楼梯应有 1 个低象限")
        }

        // 外角楼梯（1 个象限高 1.0，3 个象限低 0.5）
        val outerStair = Blocks.OAK_STAIRS.defaultBlockState()
            .setValue(StairBlock.FACING, Direction.NORTH)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.OUTER_RIGHT)
        withSingleBlockSpace(manager, outerStair) { space ->
            val quadrants = listOf(0.25f to 0.25f, 0.75f to 0.25f, 0.25f to 0.75f, 0.75f to 0.75f)
                .map { (x, z) -> rayHitYDown(space, x, z)!! }
            assertEquals(1, quadrants.count { kotlin.math.abs(it - 1.0f) < 1.0e-3f }, "外角楼梯应有 1 个高象限")
            assertEquals(3, quadrants.count { kotlin.math.abs(it - 0.5f) < 1.0e-3f }, "外角楼梯应有 3 个低象限")
        }
    }

    @Test
    fun `半砖可合并类型与直接获取碰撞形状的上下偏移均正确`() {
        val manager = BlockShapeManager()
        val lowerSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM)
        val upperSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP)
        val doubleSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE)

        assertEquals(3, manager.getMergeableShapeType(lowerSlab), "下半砖类型应匹配 BlockMerger.TYPE_LOWER_HALF=3")
        assertEquals(2, manager.getMergeableShapeType(upperSlab), "上半砖类型应匹配 BlockMerger.TYPE_UPPER_HALF=2")
        assertEquals(1, manager.getMergeableShapeType(doubleSlab), "双层半砖应识别为完整方块=1")
        assertTrue(manager.isMergeableShape(lowerSlab))
        assertTrue(manager.isMergeableShape(upperSlab))

        withSingleBlockSpace(manager, lowerSlab) { space ->
            assertEquals(0.5f, rayHitYDown(space, 0.5f, 0.5f)!!, 1.0e-3f)
            assertFalse(hasRayHit(space, Vector3f(-0.5f, 0.75f, 0.5f), Vector3f(1.5f, 0.75f, 0.5f)))
            assertTrue(hasRayHit(space, Vector3f(-0.5f, 0.25f, 0.5f), Vector3f(1.5f, 0.25f, 0.5f)))
        }

        withSingleBlockSpace(manager, upperSlab) { space ->
            assertEquals(1.0f, rayHitYDown(space, 0.5f, 0.5f)!!, 1.0e-3f)
            assertTrue(hasRayHit(space, Vector3f(-0.5f, 0.75f, 0.5f), Vector3f(1.5f, 0.75f, 0.5f)))
            assertFalse(hasRayHit(space, Vector3f(-0.5f, 0.25f, 0.5f), Vector3f(1.5f, 0.25f, 0.5f)))
        }
    }

    @Test
    fun `炼药锅空心内腔与栅栏超高碰撞及地毯薄盒边距正确`() {
        val manager = BlockShapeManager()

        // 炼药锅：中心底部为 y=0.25（4/16），而非外包盒顶面 1.0
        val cauldron = Blocks.CAULDRON.defaultBlockState()
        assertTrue(manager.getBoxPieces(cauldron).size > 1)
        withSingleBlockSpace(manager, cauldron) { space ->
            val centerBottom = rayHitYDown(space, 0.5f, 0.5f)!!
            assertEquals(0.25f, centerBottom, 1.0e-3f, "炼药锅中心空腔应下探到锅底 y=0.25")
        }

        // 栅栏：碰撞高度 1.5 格，y=1.25 处应可命中立柱，偏离立柱的边缘应穿透
        val fence = Blocks.OAK_FENCE.defaultBlockState()
        withSingleBlockSpace(manager, fence) { space ->
            assertTrue(hasRayHit(space, Vector3f(-0.5f, 1.25f, 0.5f), Vector3f(1.5f, 1.25f, 0.5f)))
            assertFalse(hasRayHit(space, Vector3f(-0.5f, 0.5f, 0.1f), Vector3f(1.5f, 0.5f, 0.1f)))
        }

        // 地毯：厚度 1/16（半高 0.03125 < 默认边距 0.04），边距应收敛到半高；楼梯保持默认 0.04
        val carpet = Blocks.WHITE_CARPET.defaultBlockState()
        val carpetPieces = manager.getBoxPieces(carpet)
        assertEquals(1, carpetPieces.size)
        assertEquals(0.03125f, carpetPieces[0].shape.margin, 1.0e-5f)

        val stair = Blocks.OAK_STAIRS.defaultBlockState()
        for (piece in manager.getBoxPieces(stair)) {
            assertEquals(CollisionShape.getDefaultMargin(), piece.shape.margin, 1.0e-5f)
        }
    }

    @Test
    fun `相同尺寸子盒跨方块状态复用且 clear 后可正常重建`() {
        val manager = BlockShapeManager()
        val northStair = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.NORTH)
        val southStair = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.SOUTH)

        val northBottom = manager.getBoxPieces(northStair).first { it.offsetY < 0f }
        val southBottom = manager.getBoxPieces(southStair).first { it.offsetY < 0f }
        assertSame(northBottom.shape, southBottom.shape, "同尺寸底板子盒应复用同一个 BoxCollisionShape 实例")

        assertTrue(manager.getBoxPieces(Blocks.AIR.defaultBlockState()).isEmpty())

        manager.clear()
        assertEquals(2, manager.getBoxPieces(northStair).size)
    }
}
