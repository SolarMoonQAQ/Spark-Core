package cn.solarmoon.spark_core.api.terrain;

/**
 * 挖掘轮廓的纯几何边缘形态（不包含世界级崩塌阈值或恢复时间）。
 *
 * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}：{@code 0} 表示平整几何切口（如光束），
 *                  {@code 0.3~0.5} 表示粗糙崩裂边缘（如弹孔、爆破缺口）
 * @param seed      世界空间噪声种子，确保跨方块边界的毛刺连续
 */
public record VoxelCarveProfile(float roughness, int seed) {

    /** 平整无毛刺切口（适用于激光/光束切割）。 */
    public static final VoxelCarveProfile CLEAN = new VoxelCarveProfile(0f, 0);

    public VoxelCarveProfile {
        if (!Float.isFinite(roughness)) {
            roughness = 0f;
        } else {
            roughness = Math.max(0f, Math.min(1f, roughness));
        }
    }

    /** 创建一个带粗糙毛刺的挖掘轮廓。 */
    public static VoxelCarveProfile rough(float roughness, int seed) {
        return new VoxelCarveProfile(roughness, seed);
    }
}
