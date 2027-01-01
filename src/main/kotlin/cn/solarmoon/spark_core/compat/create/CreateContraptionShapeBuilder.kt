package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.physics.platform.collisionBoxes
import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.VoxelShape
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 装置结构快照。主线程一次求出依赖邻块的形状，射线与物理碰撞共享同一组方块。 */
internal class CreateContraptionShapeBuilder(contraption: Contraption) {
    /** 同一份装置结构的所有逻辑位姿共享物理挂载结果。 */
    val installed = AtomicBoolean()
    val states: Map<BlockPos, BlockState>
    val shapes: Map<BlockPos, VoxelShape>
    private val pieces = IdentityHashMap<VoxelShape, List<AABB>>()

    /** 物理线程按形状实例共用格内子盒，材质更新可能沿用现有刚体。 */
    fun boxes(shape: VoxelShape): List<AABB> = pieces.getOrPut(shape) { shape.collisionBoxes() }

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
            val boxes = boxes(shape)
            for (i in boxes.indices) {
                val piece = boxes[i]
                val box = manager.getOrCreateBoxShape(
                    (piece.xsize / 2).toFloat(), (piece.ysize / 2).toFloat(), (piece.zsize / 2).toFloat()
                )
                result.addChildShape(box,
                    (pos.x + (piece.minX + piece.maxX) / 2 - 0.5).toFloat(),
                    (pos.y + (piece.minY + piece.maxY) / 2 - 0.5).toFloat(),
                    (pos.z + (piece.minZ + piece.maxZ) / 2 - 0.5).toFloat())
                children.add(pos)
            }
        }
        return result
    }
}
