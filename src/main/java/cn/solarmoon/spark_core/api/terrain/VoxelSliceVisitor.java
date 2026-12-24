package cn.solarmoon.spark_core.api.terrain;

/**
 * 微体素射线切片遍历回调。
 */
@FunctionalInterface
public interface VoxelSliceVisitor {

    /**
     * 每遇到一个包含实心微体素的切片回调一次（严格按 {@link VoxelRaySlice#startDistance()} 升序）。
     *
     * @param slice 当前切片只读视图（仅本次回调内有效）
     * @return {@code true} 继续沿射线前进；{@code false} 立即终止遍历
     */
    boolean onSolidSlice(VoxelRaySlice slice);
}
