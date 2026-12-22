/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.util.terrain.StepHeightField，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原测试辅助类的包名/注释适配副本；修改前必须与 Machine-Max 原副本同步核对，原测试辅助变化时同步更新。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

/**
 * 使用合成硬质台阶为高度场测试提供输入数据。
 * <p>测试仍经过生产实现中的平滑、插值与法线计算，不依赖区块快照。
 * 从 Machine-Max {@code util.terrain.StepHeightField} 迁移，只调整包名。</p>
 */
public final class StepHeightField {
    /**
     * 构造沿世界 X 方向从零高度升至指定高度的合成台阶高度场。
     *
     * <p>网格为半径 3（7×7）、原点默认 {@code (0, 0)}；列 {@code x < 3} 为高度 0，{@code x >= 3} 为给定高度，
     * 全部为 HARD。构造后已调用一次 {@link LocalHeightField#smooth()}（每个材质三轮平滑）。
     * 例如高度 {@code h} 时，平滑后列 {@code x = 3, 4, 5, 6} 的高度分别为
     * {@code h/6, 11h/18, 26h/27, h}。</p>
     *
     * @param height 台阶上表面的高度，单位为方块（世界 Y，米）
     * @return 已完成三轮平滑处理、可直接用于接触求解的高度场
     */
    public static LocalHeightField atX3(float height) {
        var field = new LocalHeightField(3);
        for (int x = 0; x < 7; x++) {
            for (int z = 0; z < 7; z++) {
                field.setColumn(x, z, LocalHeightField.SurfaceType.HARD, x < 3 ? 0f : height);
            }
        }
        field.smooth();
        return field;
    }
}
