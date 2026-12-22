/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.common.mech.part.ClimbRangeTest，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原测试的包名/注释适配副本；修改前必须与 Machine-Max 原副本同步核对，原测试变化时同步更新，不得静默弱化断言。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从 Machine-Max {@code ClimbRangeTest} 迁移的原测试（4 个用例），只调整包名。
 * <p>锁定可爬范围在真实历史步进数据上的行为：半砖保留第三半格、整格在底部进入范围时重新放行、
 * 0.1 米向下搜索留量不改变步高上限、断崖结束扫描且负步高禁用。</p>
 */
class ClimbRangeTest {
    private static Set<BlockPos> column(float bottom, double top) {
        Set<BlockPos> blocks = new HashSet<>();
        new ClimbRange(bottom, 1.25f).collect(12, -12, pos ->
                pos.getY() < top ? Math.min(top, pos.getY() + 1) : Double.NaN, blocks);
        return blocks;
    }

    @Test
    void fastSmallWheelKeepsTheThirdHalfStep() {
        // 07 半砖第 1163 步。按整格下取整曾把 1.188 m 算成 1.6 m。
        assertEquals(Set.of(new BlockPos(12, 0, -12), new BlockPos(12, 1, -12)),
                column(0.387545f - 0.07525f, 1.5));
    }

    @Test
    void fullStepRejoinsAsSoonAsTheBottomRisesIntoRange() {
        // 07 整格第 1343、1344 步。首步仍超限，不能放行下层，下一步整列可爬。
        assertTrue(column(0.808700f - 0.07525f, 2).isEmpty());
        assertEquals(2, column(0.878845f - 0.07525f, 2).size());
        assertTrue(column(0.749f, 2).isEmpty());
        assertEquals(2, column(0.75f, 2).size());
    }

    @Test
    void searchMarginFindsFloorWithoutChangingTheHeightLimit() {
        for (float bottom : new float[]{-0.00004f, 0, 0.00004f}) {
            assertEquals(Set.of(new BlockPos(12, -1, -12), new BlockPos(12, 0, -12)),
                    column(bottom, 1));
            assertTrue(column(bottom, 1.5).isEmpty());
        }
        assertEquals(2, column(-1.75f, -0.5).size());
    }

    @Test
    void gapStopsTheColumnAndDisabledClimbingAddsNothing() {
        Set<BlockPos> blocks = new HashSet<>();
        new ClimbRange(0, -1).collect(0, 0, pos -> 0, blocks);
        assertTrue(blocks.isEmpty());
        new ClimbRange(0, 2).collect(0, 0,
                pos -> pos.getY() == 0 ? Double.NaN : pos.getY() + 1, blocks);
        assertEquals(Set.of(new BlockPos(0, -1, 0)), blocks);
    }

    @Test
    void exactStepHeightIsAllowedAndStrictlyHigherRejectsTheWholeColumn() {
        java.util.function.ToDoubleFunction<BlockPos> exact = pos -> switch (pos.getY()) {
            case 0 -> 1.0;
            case 1 -> 2.0;
            default -> Double.NaN;
        };
        Set<BlockPos> allowed = new HashSet<>();
        new ClimbRange(1.0f, 1.0f).collect(3, 4, exact, allowed);
        assertEquals(Set.of(new BlockPos(3, 0, 4), new BlockPos(3, 1, 4)), allowed);

        Set<BlockPos> rejected = new HashSet<>();
        rejected.add(new BlockPos(9, 9, 9));
        new ClimbRange(1.0f, Math.nextDown(1.0f)).collect(3, 4, exact, rejected);
        assertEquals(Set.of(new BlockPos(9, 9, 9)), rejected);
    }

    @Test
    void zeroStepHeightAllowsFlatTopOnlyAndSearchMarginBoundaryStopsScan() {
        assertEquals(-1, ClimbRange.firstBlockY(Math.nextDown(0.1f)));
        assertEquals(0, ClimbRange.firstBlockY(0.1f));

        Set<BlockPos> flat = new HashSet<>();
        new ClimbRange(1.0f, 0f).collect(0, 0, pos -> pos.getY() == 0 ? 1.0 : Double.NaN, flat);
        assertEquals(Set.of(new BlockPos(0, 0, 0)), flat);

        Set<BlockPos> stepped = new HashSet<>();
        new ClimbRange(1.0f, 0f).collect(0, 0,
                pos -> pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 1.5 : Double.NaN, stepped);
        assertTrue(stepped.isEmpty());

        Set<BlockPos> equalsMargin = new HashSet<>();
        new ClimbRange(0.5f, 1.25f).collect(0, 0, pos -> pos.getY() == 0 ? 0.4 : Double.NaN, equalsMargin);
        assertTrue(equalsMargin.isEmpty());

        Set<BlockPos> aboveMargin = new HashSet<>();
        new ClimbRange(0.5f, 1.25f).collect(0, 0, pos -> switch (pos.getY()) {
            case 0 -> 0.4001;
            case 1 -> 1.75;
            default -> Double.NaN;
        }, aboveMargin);
        assertEquals(Set.of(new BlockPos(0, 0, 0), new BlockPos(0, 1, 0)), aboveMargin);
    }

    @Test
    void climbableEndYMatchesCollectIntervalAndRejectsInvalidColumns() {
        java.util.function.ToDoubleFunction<BlockPos> twoSteps = pos -> switch (pos.getY()) {
            case 0 -> 1.0;
            case 1 -> 2.0;
            default -> Double.NaN;
        };
        ClimbRange valid = new ClimbRange(1.0f, 1.0f);
        assertEquals(0, ClimbRange.firstBlockY(valid.bottomY()));
        assertEquals(2, valid.climbableEndY(5, -3, twoSteps));

        // 超过步高上限时返回空区间 [firstY, firstY)
        ClimbRange tooTall = new ClimbRange(1.0f, 0.9f);
        assertEquals(0, tooTall.climbableEndY(5, -3, twoSteps));

        // 禁用或非有限 bottomY 返回空区间
        ClimbRange disabled = new ClimbRange(1.0f, -1f);
        assertEquals(0, disabled.climbableEndY(5, -3, twoSteps));
        ClimbRange nanBottom = new ClimbRange(Float.NaN, 1.0f);
        assertEquals(ClimbRange.firstBlockY(Float.NaN), nanBottom.climbableEndY(5, -3, twoSteps));
    }
}
