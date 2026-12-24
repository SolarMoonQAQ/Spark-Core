package cn.solarmoon.spark_core.api.terrain;

import cn.solarmoon.spark_core.physics.terrain.voxel.LevelVoxelDamageManager;
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBitMath;
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBlockProvider;
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSliceWalker;
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelSolidMaskCache;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * 地形 16×16×16 微体素破坏的主线程对外统一入口。
 * <p>
 * 适用于主线程调用方（如自建爆炸、光束武器、AI 视线等）。
 * 物理线程调用方（如投射物）请使用 {@code physicsLevel.getTerrainVoxels()}。
 */
public final class TerrainVoxelDamage {

    private TerrainVoxelDamage() {
    }

    // ==================== 只读查询（主线程） ====================

    /** O(1) 快速判断指定方块是否存在微体素空洞损伤。 */
    public static boolean hasDamage(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null && mgr.hasDamage(pos);
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null && bridge.hasDamage(level, pos);
    }

    /** 获取指定方块的剩余实心微体素比例；未受损返回 {@code 1.0f}，空气/无碰撞返回 {@code 0.0f}。 */
    public static float getRemainingSolidRatio(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            return LevelVoxelDamageManager.get(serverLevel).getRemainingSolidRatio(pos);
        }
        BlockState state = level.getBlockState(pos);
        int totalSolid = VoxelSolidMaskCache.getSolidCount(state);
        if (totalSolid <= 0) return 0f;
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        long[] holes = bridge != null ? bridge.getHoleMask(level, pos.getX(), pos.getY(), pos.getZ()) : null;
        if (holes == null) return 1f;
        int remaining = VoxelBitMath.countRemainingSolid(VoxelSolidMaskCache.getMask(state), holes);
        return (float) remaining / (float) totalSolid;
    }

    /**
     * 沿 {@code start → end} 逐片吐出含实心体素的横向切片（严格从近到远，零 GC）。
     *
     * @param level       所在世界（主线程）
     * @param start       射线起点（世界坐标，米）
     * @param end         射线终点（世界坐标，米）
     * @param probeRadius 探测截面半径（米）：{@code 0} 为中心细线；大口径/粗光束传实际半径
     * @param visitor     切片回调，返回 {@code false} 立即终止遍历
     */
    public static void walkSolidSlices(
        @NotNull Level level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float probeRadius,
        @NotNull VoxelSliceVisitor visitor
    ) {
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager.get(serverLevel).walkSolidSlices(start, end, probeRadius, visitor);
            return;
        }
        VoxelSliceWalker.walk(new ClientReadOnlyProvider(level), start, end, probeRadius, visitor);
    }

    // ==================== 点挖洞（球形 / 弹坑，仅服务端主线程） ====================

    /**
     * 以 {@code center} 为球心挖出球形缺口（自动跨越受影响的相邻方块边界）。
     * 适用于跳弹凹坑、表面撞击坑、爆炸边缘削切。
     */
    public static @NotNull VoxelCarveResult carveSphere(
        @NotNull ServerLevel level,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSphere(center, radius, profile);
    }

    /**
     * 单方块限定版球形挖洞（不越界波及相邻方块）。
     * 适用于爆炸结算按方块分桶做边缘削切的场景。
     */
    public static @NotNull VoxelCarveResult carveSphereInBlock(
        @NotNull ServerLevel level,
        @NotNull BlockPos blockPos,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSphereInBlock(blockPos, center, radius, profile);
    }

    /**
     * 批量逐块球壳雕刻（不越界波及列表外的相邻方块）：
     * 适用于带有掩体遮挡与混合材质差异的爆炸薄壳，所有方块共享同一爆心 {@code origin} 与随机种子，
     * 并在实时网络同步时按 Section 合并为极轻量的确定性原语（每块仅 4 字节）。
     */
    public static @NotNull VoxelCarveResult carveSpherePerBlock(
        @NotNull ServerLevel level,
        @NotNull Vec3 origin,
        @NotNull Map<BlockPos, Float> blockRadii,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSpherePerBlock(origin, blockRadii, profile);
    }

    // ==================== 线挖洞（圆柱 / 变径圆台，仅服务端主线程） ====================

    /**
     * 沿 {@code start → end} 挖出等半径圆柱通道（自动跨越受影响的相邻方块边界）。
     * 适用于击穿、半穿透盲孔、跳弹擦痕、光束切割。
     */
    public static @NotNull VoxelCarveResult carveTunnel(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveTunnel(start, end, radius, profile);
    }

    /**
     * 沿 {@code start → end} 挖出变径圆台/锥形通道（入口 {@code startRadius} → 出口 {@code endRadius}）。
     * 适用于大口径穿甲弹“入口紧致 + 背面崩落扩口”、聚能射流等效果。
     */
    public static @NotNull VoxelCarveResult carveCone(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveCone(start, end, startRadius, endRadius, profile);
    }

    /** 清除指定方块的微体素损伤（方块替换/破坏时由 Spark-Core 自动调用，也可手动清理）。 */
    public static void clearBlock(@NotNull ServerLevel level, @NotNull BlockPos pos) {
        LevelVoxelDamageManager.get(level).clearBlock(pos);
    }

    private static final class ClientReadOnlyProvider implements VoxelBlockProvider {
        private final Level level;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        ClientReadOnlyProvider(Level level) {
            this.level = level;
        }

        @Override
        public @Nullable BlockState getSolidBlockState(int bx, int by, int bz) {
            cursor.set(bx, by, bz);
            if (!level.isLoaded(cursor)) return null;
            BlockState state = level.getBlockState(cursor);
            return VoxelSolidMaskCache.getSolidCount(state) > 0 ? state : null;
        }

        @Override
        public long @NotNull [] getOriginalSolidMask(@NotNull BlockState state) {
            return VoxelSolidMaskCache.getMask(state);
        }

        @Override
        public boolean isFullSolidCube(@NotNull BlockState state) {
            return VoxelSolidMaskCache.isFullCube(state);
        }

        @Override
        public boolean hasHoleDamage(int bx, int by, int bz) {
            LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
            return bridge != null && bridge.getHoleMask(level, bx, by, bz) != null;
        }

        @Override
        public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
            LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
            long[] mask = bridge != null ? bridge.getHoleMask(level, bx, by, bz) : null;
            return mask != null && VoxelBitMath.isBitSet(mask, localIndex);
        }
    }
}
