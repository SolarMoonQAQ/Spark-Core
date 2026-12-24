package cn.solarmoon.spark_core.api.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 射线在微体素网格中推进时的单个横向切片视图。
 * <p>
 * 沿主步进轴每 1/16 格产生一片（未受损的完整方块可合并为整段单片）。
 * 该对象由遍历器内部复用，仅在单次 {@link VoxelSliceVisitor#onSolidSlice(VoxelRaySlice)}
 * 回调期间有效；若调用方需保存坐标，请调用 {@code blockPos(i).immutable()}。
 */
public interface VoxelRaySlice {

    /** 本片起点距射线起点的距离（米 / 方块）。 */
    double startDistance();

    /** 本片终点距射线起点的距离（米 / 方块）。 */
    double endDistance();

    /** 本片沿射线方向的推进厚度 {@code endDistance() - startDistance()}（米 / 方块）。 */
    default double thickness() {
        return endDistance() - startDistance();
    }

    /** 探测截面覆盖的微体素总数 K（细射线为 1；大口径按截面圆盘计为 5 / 13 / 29 等）。 */
    int footprintVoxelCount();

    /** 本片截面中实际仍为实心的微体素总数 M（严格满足 {@code 0 < M <= K}）。 */
    int solidVoxelCount();

    /** 截面实心占比 {@code M / K}，范围 {@code (0, 1]}。 */
    default float solidFillRatio() {
        int footprint = footprintVoxelCount();
        return footprint > 0 ? (float) solidVoxelCount() / footprint : 0f;
    }

    /** 本片涉及的不同方块条目数（通常为 1，跨方块接缝时一般为 2~4）。 */
    int entryCount();

    /** 第 {@code index} 个方块条目的坐标（复用对象，请勿在回调外直接持有引用）。 */
    BlockPos blockPos(int index);

    /** 第 {@code index} 个方块条目的状态（可用于查询材质/硬度/护甲）。 */
    BlockState blockState(int index);

    /** 第 {@code index} 个方块条目在本片中占据的实心微体素数（全部条目之和等于 {@link #solidVoxelCount()}）。 */
    int solidVoxelCount(int index);

    /** 本片中心进入点（世界坐标）。 */
    Vec3 entryPoint();

    /** 本片对应的主步进进入面朝向。 */
    Direction entryFace();
}
