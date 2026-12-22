package cn.solarmoon.spark_core.physics.terrain.climb;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划 §7.4 的 {@link ClimbRange} 行为锁定测试：只固定当前实现（照搬 Machine-Max）的数学与边界语义，
 * 不修改算法来“修正”NaN、非有限值或异常行为。
 */
class ClimbRangeContractTest {

    @Test
    void firstBlockYFloorsAfterSubtractingSearchMarginAndSaturatesNonFinite() {
        // 0.1f 的向下搜索留量：恰好 0.1f 时从 Y=0 开始，略小一点就落到 Y=-1。
        assertEquals(-1, ClimbRange.firstBlockY(0f));
        assertEquals(-1, ClimbRange.firstBlockY(-0.00004f));
        assertEquals(-1, ClimbRange.firstBlockY(Math.nextDown(0.1f)));
        assertEquals(0, ClimbRange.firstBlockY(0.1f));
        assertEquals(0, ClimbRange.firstBlockY(Math.nextUp(0.1f)));
        assertEquals(1, ClimbRange.firstBlockY(1.75f));
        assertEquals(-2, ClimbRange.firstBlockY(-1.75f));
        // Java 浮点转 int 的饱和规则：NaN -> 0，正/负无穷 -> int 边界。
        assertEquals(0, ClimbRange.firstBlockY(Float.NaN));
        assertEquals(Integer.MAX_VALUE, ClimbRange.firstBlockY(Float.POSITIVE_INFINITY));
        assertEquals(Integer.MIN_VALUE, ClimbRange.firstBlockY(Float.NEGATIVE_INFINITY));
    }

    @Test
    void exactStepHeightIsAllowedAndStrictlyHigherRejectsTheWholeColumn() {
        // bottomY=1.0 -> searchY=0.9；第一列起点 firstY=floor(0.9)=0。
        // y=0 顶高 1.0（不高于当前底部但严格高于 searchY），y=1 顶高 2.0（恰好升高 1.0）。
        java.util.function.ToDoubleFunction<BlockPos> exact = pos -> switch (pos.getY()) {
            case 0 -> 1.0;
            case 1 -> 2.0;
            default -> Double.NaN;
        };
        Set<BlockPos> allowed = collect(new ClimbRange(1.0f, 1.0f), 3, 4, exact);
        assertEquals(Set.of(new BlockPos(3, 0, 4), new BlockPos(3, 1, 4)), allowed);

        Set<BlockPos> rejected = new HashSet<>();
        rejected.add(new BlockPos(9, 9, 9));
        new ClimbRange(1.0f, Math.nextDown(1.0f)).collect(3, 4, exact, rejected);
        // 第二格超限 -> 整列（包括已经通过的 y=0）都不加入，既有结果保持不变。
        assertEquals(Set.of(new BlockPos(9, 9, 9)), rejected);
    }

    @Test
    void zeroStepHeightAllowsOnlyTopsAtOrBelowBottomAndStillRejectsWholeColumn() {
        // y=0 顶高 1.0：严格高于 searchY=0.9，升高 0 <= 0，允许。
        Set<BlockPos> flat = collect(new ClimbRange(1.0f, 0f), 0, 0,
                pos -> pos.getY() == 0 ? 1.0 : Double.NaN);
        assertEquals(Set.of(new BlockPos(0, 0, 0)), flat);

        // y=0 合格，但 y=1 顶高 1.5 升高 0.5 > 0 -> 整列放弃。
        Set<BlockPos> stepped = collect(new ClimbRange(1.0f, 0f), 0, 0,
                pos -> pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 1.5 : Double.NaN);
        assertTrue(stepped.isEmpty());
    }

    @Test
    void topAtIsQueriedUpwardFromFirstBlockYAndStopsAtFirstNonFiniteTop() {
        List<BlockPos> visited = new ArrayList<>();
        // bottomY=0.25 -> firstY=floor(0.15)=0；start=0 顶高 1，1 顶高 2，2 返回 NaN 终止。
        Set<BlockPos> result = new HashSet<>();
        new ClimbRange(0.25f, 2f).collect(-7, 8, pos -> {
            visited.add(pos);
            return switch (pos.getY()) {
                case 0 -> 1.0;
                case 1 -> 2.0;
                default -> Double.NaN;
            };
        }, result);

        assertEquals(List.of(new BlockPos(-7, 0, 8), new BlockPos(-7, 1, 8), new BlockPos(-7, 2, 8)), visited);
        assertEquals(Set.of(new BlockPos(-7, 0, 8), new BlockPos(-7, 1, 8)), result);
        // 返回的坐标是独立不可变 BlockPos，与回调收到的对象解耦。
        assertFalse(result.contains(new BlockPos(-7, 2, 8)));
    }

    @Test
    void nanStepHeightDisablesNeitherClimbingNorTheRiseLimit() {
        // stepHeight=NaN：<0 为 false（未禁用）；rise > NaN 恒 false（不限高）。
        // bottomY=0 -> firstY=-1、searchY=-0.1；顶高从 y=-1 的 0.0 递增到 y=5 的 6.0，y=6 为 NaN。
        Set<BlockPos> result = collect(new ClimbRange(0f, Float.NaN), 2, -3,
                pos -> pos.getY() <= 5 ? pos.getY() + 1.0 : Double.NaN);
        Set<BlockPos> expected = new HashSet<>();
        for (int y = -1; y <= 5; y++) expected.add(new BlockPos(2, y, -3));
        assertEquals(expected, result);
    }

    @Test
    void nanBottomYStartsAtZeroAndTreatsEveryFiniteRisingColumnAsClimbable() {
        // bottomY=NaN -> firstBlockY=0、searchY=NaN；top<=searchY 与 top-bottomY>stepHeight 均恒 false。
        // 因此从 Y=0 起连续有限顶高的列全部被收集，不受 stepHeight=1.25 限制。
        Set<BlockPos> result = collect(new ClimbRange(Float.NaN, 1.25f), 1, 2,
                pos -> pos.getY() >= 0 && pos.getY() <= 3 ? pos.getY() * 10.0 + 1.0 : Double.NaN);
        assertEquals(Set.of(new BlockPos(1, 0, 2), new BlockPos(1, 1, 2),
                new BlockPos(1, 2, 2), new BlockPos(1, 3, 2)), result);
    }

    @Test
    void negativeZeroStepHeightIsNotTreatedAsDisabled() {
        // -0.0f < 0f 为 false；允许升高量 <= 0 的列。
        Set<BlockPos> result = collect(new ClimbRange(1.0f, -0.0f), 0, 0,
                pos -> pos.getY() == 0 ? 1.0 : Double.NaN);
        assertEquals(Set.of(new BlockPos(0, 0, 0)), result);
    }

    @Test
    void topBelowOrEqualSearchMarginTerminatesWithoutCollectingOrRaising() {
        // 贴着底部下方/等于 searchY 的顶高不算有效地表；从 firstY 开始就非有限时结果为“空集”（不是仅第一格）。
        Set<BlockPos> firstIsGap = collect(new ClimbRange(0.5f, 1.25f), 0, 0,
                pos -> pos.getY() == 0 ? Double.NaN : pos.getY() + 1.0);
        assertTrue(firstIsGap.isEmpty());

        // 顶高恰好等于 searchY=0.4 时终止扫描：firstY=floor(0.4)=0，y=0 顶高 0.4 -> 结束，不收集。
        Set<BlockPos> equalsMargin = collect(new ClimbRange(0.5f, 1.25f), 0, 0,
                pos -> pos.getY() == 0 ? 0.4 : Double.NaN);
        assertTrue(equalsMargin.isEmpty());

        // 顶高略高于 searchY 的独立支撑面（低于 bottomY）可以作为起点，且仍计入步高差。
        Set<BlockPos> belowPart = collect(new ClimbRange(0.5f, 1.25f), 0, 0, pos -> switch (pos.getY()) {
            case 0 -> 0.4001;
            case 1 -> 1.75;
            default -> Double.NaN;
        });
        assertEquals(Set.of(new BlockPos(0, 0, 0), new BlockPos(0, 1, 0)), belowPart);
    }

    @Test
    void exceptionsPropagateAndDoNotCommitTheCurrentColumn() {
        Set<BlockPos> result = new HashSet<>();
        result.add(new BlockPos(9, 9, 9));
        IllegalStateException boom = new IllegalStateException("boom");
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                new ClimbRange(0.5f, 2f).collect(0, 0, pos -> {
                    if (pos.getY() == 0) return 1.0;
                    throw boom;
                }, result));
        assertTrue(thrown == boom);
        // 当前列在回调抛异常前尚未写入结果；先前已有的元素保持。
        assertEquals(Set.of(new BlockPos(9, 9, 9)), result);

        assertThrows(NullPointerException.class, () ->
                new ClimbRange(0f, 1f).collect(0, 0, null, new HashSet<>()));
        // result 为 null 时只有整列通过并实际调用 add 才会被解引用；首格即非有限时扫描直接结束、不会抛异常。
        assertTrue(collect(new ClimbRange(0f, 1f), 0, 0, pos -> Double.NaN).isEmpty());
        assertThrows(NullPointerException.class, () ->
                new ClimbRange(0.5f, 1f).collect(0, 0, pos -> pos.getY() == 0 ? 1.0 : Double.NaN, null));
    }

    private static Set<BlockPos> collect(ClimbRange range, int x, int z,
                                         java.util.function.ToDoubleFunction<BlockPos> topAt) {
        Set<BlockPos> blocks = new HashSet<>();
        range.collect(x, z, topAt, blocks);
        return blocks;
    }
}
