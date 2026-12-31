package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.shapes.VoxelShape

/** 装置结构快照。主线程一次求出依赖邻块的形状，射线与物理碰撞共享同一组方块。 */
internal class CreateContraptionShapeBuilder(contraption: Contraption) {
    val states: Map<BlockPos, BlockState>
    val shapes: Map<BlockPos, VoxelShape>

    init {
        val world = contraption.contraptionWorld
        val blocks = HashMap<BlockPos, BlockState>()
        val colliders = HashMap<BlockPos, VoxelShape>()
        for ((pos, info) in contraption.blocks) {
            val state = info.state()
            if (state.isAir) continue
            blocks[pos] = state
            val shape = state.getCollisionShape(world, pos)
            if (!shape.isEmpty) colliders[pos] = shape
        }
        states = blocks
        shapes = colliders
    }

    /**
     * 物理线程按局部零号方块的中心构造碰撞体，子盒复用当前维度的形状池。
     * @param manager 当前维度的碰撞形状管理器
     * @param children 按子形状顺序输出对应的局部方块坐标
     * @return 当前结构的复合形状，调用方仅挂载非空结构
     */
    fun build(manager: BlockShapeManager, children: MutableList<BlockPos>): CompoundCollisionShape {
        val result = CompoundCollisionShape(shapes.size)
        for ((pos, shape) in shapes) {
            shape.forAllBoxes { x0, y0, z0, x1, y1, z1 ->
                if (x1 <= x0 || y1 <= y0 || z1 <= z0) return@forAllBoxes
                val box = manager.getOrCreateBoxShape(
                    ((x1 - x0) / 2).toFloat(), ((y1 - y0) / 2).toFloat(), ((z1 - z0) / 2).toFloat()
                )
                result.addChildShape(box,
                    (pos.x + (x0 + x1) / 2 - 0.5).toFloat(),
                    (pos.y + (y0 + y1) / 2 - 0.5).toFloat(),
                    (pos.z + (z0 + z1) / 2 - 0.5).toFloat())
                children.add(pos)
            }
        }
        return result
    }
}
