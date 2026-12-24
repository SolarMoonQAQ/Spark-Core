package cn.solarmoon.spark_core.api.terrain;

/**
 * 一次微体素挖掘的聚合统计结果（可能跨越多个相邻方块）。
 *
 * @param affectedBlocks    实际有新实心微体素被挖掉的方块数
 * @param newlyCarvedVoxels 本次总计新挖掉的实心微体素数
 * @param collapsedBlocks   本次挖掘触发全局崩塌阈值的方块数
 */
public record VoxelCarveResult(
    int affectedBlocks,
    int newlyCarvedVoxels,
    int collapsedBlocks
) {
    public static final VoxelCarveResult EMPTY = new VoxelCarveResult(0, 0, 0);

    public boolean hasCarved() {
        return newlyCarvedVoxels > 0;
    }
}
