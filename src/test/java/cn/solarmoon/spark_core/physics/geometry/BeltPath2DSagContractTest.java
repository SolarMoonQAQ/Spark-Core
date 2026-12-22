package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BeltPath2D#withSag}、{@link BeltPath2D#limitSag} 与 {@link BeltPath2D.SagBuffer} 的契约补充测试。
 *
 * <p>原 {@code BeltPath2DTest} 已覆盖基本垂度、轮盘阻挡、对侧跨段相交失败与凸包回退返回自身；
 * 本类补齐计划 §6.5 要求的缺口：{@code heights} 的逐段写回/尾部保留/失败清零、圆弧与 NaN 归零、
 * 凸包回退不改写 heights 也不触碰缓冲、{@code SagBuffer} 复用后旧形变路径的别名失效、
 * 缓冲扩容与缩回、失败采样仍覆写共享缓冲，以及 {@code MAX_SAG_HEIGHT} 不被自动套用的边界。</p>
 */
class BeltPath2DSagContractTest {
    private static final List<Circle2D> STADIUM = List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4));
    private static final Vec2 DOWN = new Vec2(0, -1);

    private static BeltPath2D stadium() {
        return BeltPath2D.build(STADIUM, 1e-9, false);
    }

    /** 在该双轮 stadium 中，下行程直线段起点 y = -0.4，上行程直线段起点 y = +0.4。 */
    private static int straightIndex(BeltPath2D path, boolean upper) {
        for (int i = 0; i < path.segments().size(); i++) {
            BeltPath2D.Segment segment = path.segments().get(i);
            if (segment.isStraight() && (segment.start().y() > 0) == upper) {
                return i;
            }
        }
        throw new AssertionError("straight span not found: upper=" + upper);
    }

    private static void assertPositiveZero(double value, String message) {
        assertEquals(Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(value), message);
    }

    /** 与 {BeltPath2DLargeRandomTest} 相同的可重复宽履带轮组生成器（此处仅用 12 轮验证缓冲扩容）。 */
    private static List<Circle2D> wideRow(int count, Random random) {
        List<Circle2D> circles = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            circles.add(new Circle2D(i * 1.2,
                    i == 0 || i == count - 1 ? 0 : random.nextDouble() * .6 - .2,
                    .25 + random.nextDouble() * .2));
        }
        return circles;
    }

    @Test
    void withSagLimitsByWheelsButDoesNotApplyMaxSagHeightCapItself() {
        BeltPath2D base = stadium();
        int lower = straightIndex(base, false);
        double[] heights = new double[base.segments().size()];
        heights[lower] = 0.5;

        // 下行程的外法线朝下，朝外的垂度不会靠近任何轮盘，因此 limitSag 原样保留 0.5 m。
        // MAX_SAG_HEIGHT 只约束 freeSagHeight；withSag 不会把它当作硬上限（接入时需自行限幅）。
        BeltPath2D sagged = base.withSag(DOWN, heights, new BeltPath2D.SagBuffer());

        assertEquals(0.5, heights[lower], 0.0, "limitSag/withSag 只收紧轮盘余隙，不应用 MAX_SAG_HEIGHT");
        assertNotSame(base, sagged);
        assertEquals(0.12, BeltPath2D.MAX_SAG_HEIGHT, 0.0);
        assertTrue(sagged.length() > base.length() + 0.1, "0.5 m 垂度应实际改变周长");
        for (Circle2D wheel : STADIUM) {
            assertTrue(sagged.containsPoint(wheel.center()), "向外垂度后轮心仍应在闭环内");
        }
        assertEquals(0.12, BeltPath2D.freeSagHeight(10.0, 1.0), 0.0, "freeSagHeight 才是 0.12 m 的饱和上限");
        assertEquals(base.length(), BeltPath2D.build(STADIUM, 1e-9, false).length(), 0.0, "基础路径不应被修改");
    }

    @Test
    void freeSagHeightAndSagSlopeBoundFollowTheQuarticModel() {
        assertEquals(.08, BeltPath2D.freeSagHeight(2.0, 1.0), 1e-15);
        assertEquals(.12, BeltPath2D.freeSagHeight(10.0, 1.0), 0.0);
        assertEquals(.06, BeltPath2D.freeSagHeight(10.0, .5), 1e-15);
        assertEquals(.12, BeltPath2D.freeSagHeight(10.0, -1.0), 0.0, "取重力投影的绝对值");
        assertEquals(0.0, BeltPath2D.freeSagHeight(10.0, 0.0), 0.0);
        assertEquals(0.0, BeltPath2D.freeSagHeight(10.0, 1e-6), 0.0, "投影不大于 1e-6 时取零");
        assertTrue(BeltPath2D.freeSagHeight(10.0, 1e-6 + 1e-12) > 0);

        double quarticSlope = 16.0 / (3.0 * Math.sqrt(3.0));
        assertEquals(quarticSlope * .12, BeltPath2D.sagSlopeBound(1.0, .12), 1e-15);
        assertEquals(quarticSlope * .12 / 2.0, BeltPath2D.sagSlopeBound(2.0, .12), 1e-15);
        assertEquals(0.0, BeltPath2D.sagSlopeBound(2.0, 0.0), 0.0);
    }

    @Test
    void withSagSanitizesPerSegmentHeightsAndPreservesTrailingEntriesOnSuccess() {
        BeltPath2D base = stadium();
        int lower = straightIndex(base, false);
        int upper = straightIndex(base, true);
        int arc = -1;
        for (int i = 0; i < base.segments().size(); i++) {
            if (!base.segments().get(i).isStraight()) {
                arc = i;
                break;
            }
        }
        assertTrue(arc >= 0);

        double[] heights = {0, 0, 0, 0, 7.0, -3.0};
        heights[arc] = Double.NaN;               // 圆弧段上的候选值一律清零
        heights[lower] = Double.POSITIVE_INFINITY; // 直线段非有限候选值 -> limitSag 返回 0
        heights[upper] = .12;                     // 唯一有效段
        BeltPath2D sagged = base.withSag(DOWN, heights, new BeltPath2D.SagBuffer());

        assertNotSame(base, sagged);
        assertPositiveZero(heights[arc], "圆弧段候选垂度应被写回 +0.0");
        assertPositiveZero(heights[lower], "无穷大候选垂度应被写回 +0.0");
        assertEquals(.12, heights[upper], 0.0, "有效直线段写回限幅后的正垂度");
        assertEquals(7.0, heights[4], 0.0, "heights 超出段数的尾部在成功路径中不被触碰");
        assertEquals(-3.0, heights[5], 0.0, "heights 超出段数的尾部在成功路径中不被触碰");

        // 没有任何正垂度：返回同一基础实例、不新建形变路径，前 segments.size() 项全部为 +0.0，尾部保持原值。
        double[] noValid = {Double.NaN, Double.POSITIVE_INFINITY, -0.2, 0.0, 7.0, -3.0};
        assertSame(base, base.withSag(DOWN, noValid, new BeltPath2D.SagBuffer()));
        for (int i = 0; i < base.segments().size(); i++) {
            assertPositiveZero(noValid[i], "无有效垂度时第 " + i + " 项应为 +0.0");
        }
        assertEquals(7.0, noValid[4], 0.0, "提前返回不清尾");
        assertEquals(-3.0, noValid[5], 0.0, "提前返回不清尾");

        double[] tooShort = new double[base.segments().size() - 1];
        assertThrows(ArrayIndexOutOfBoundsException.class,
                () -> base.withSag(DOWN, tooShort, new BeltPath2D.SagBuffer()),
                "heights 短于段数时应显式失败，而不是静默忽略缺失段");
    }

    @Test
    void hullFallbackReturnsSameInstanceWithoutTouchingHeightsOrBuffer() {
        BeltPath2D base = stadium();
        BeltPath2D.SagBuffer buffer = new BeltPath2D.SagBuffer();
        int upper = straightIndex(base, true);
        double[] valid = new double[base.segments().size()];
        valid[upper] = .12;
        BeltPath2D deformed = base.withSag(DOWN, valid, buffer);
        assertNotSame(base, deformed);
        List<Vec2> snapshot = deformed.points();
        double snapshotLength = deformed.length();
        double snapshotArea = deformed.signedArea();

        BeltPath2D hull = BeltPath2D.convexFallback(STADIUM);
        assertTrue(hull.segments().isEmpty());
        double[] heights = {.12, -1.0, Double.NaN, 5.0};
        long nanBits = Double.doubleToRawLongBits(heights[2]);
        long negativeBits = Double.doubleToRawLongBits(heights[1]);

        // 凸包回退无有效语义段：立即返回 this，不读取/不校验 heights 长度、不清零、不触碰缓冲。
        assertSame(hull, hull.withSag(DOWN, heights, buffer));
        assertEquals(.12, heights[0], 0.0);
        assertEquals(negativeBits, Double.doubleToRawLongBits(heights[1]));
        assertEquals(nanBits, Double.doubleToRawLongBits(heights[2]));
        assertEquals(5.0, heights[3], 0.0);
        assertEquals(snapshot, deformed.points(), "凸包提前返回不得覆写共享缓冲");
        assertEquals(snapshotLength, deformed.length(), 0.0);
        assertEquals(snapshotArea, deformed.signedArea(), 0.0);

        double[] shortHeights = {.12};
        assertSame(hull, hull.withSag(DOWN, shortHeights, null), "凸包提前返回不访问缓冲，null 缓冲也不会触发 NPE");
        assertArrayEquals(new double[]{.12}, shortHeights, 0.0);
    }

    @Test
    void reusingSagBufferRewritesPreviouslyReturnedDeformedPathQueries() {
        BeltPath2D base = stadium();
        BeltPath2D.SagBuffer buffer = new BeltPath2D.SagBuffer();
        int upper = straightIndex(base, true);

        double[] large = new double[base.segments().size()];
        large[upper] = .12;
        BeltPath2D older = base.withSag(DOWN, large, buffer);
        assertNotSame(base, older);
        assertEquals(.12, large[upper], 0.0);
        List<Vec2> snapshotPoints = older.points();
        double snapshotLength = older.length();
        double snapshotArea = older.signedArea();

        double[] small = new double[base.segments().size()];
        small[upper] = .04;
        BeltPath2D newer = base.withSag(DOWN, small, buffer);
        assertNotSame(base, newer);
        assertNotSame(older, newer);
        assertTrue(newer.length() < older.length() - 1e-4, "较小垂度应得到较短周长");
        assertEquals(snapshotLength, older.length(), 0.0, "旧形变路径的 length() 保持创建时快照");
        assertEquals(snapshotArea, older.signedArea(), 0.0, "旧形变路径的 signedArea() 保持创建时快照");

        // 旧路径的采样/集合查询直接读取共享缓冲，因此现在反映的是 newer 的内容，旧快照不再可用。
        assertNotEquals(snapshotPoints, older.points(), "缓冲复用后旧形变路径的 points() 必须已经改变");
        assertEquals(newer.points(), older.points(), "旧形变路径读到的是新缓冲的当前点列");
        assertEquals(newer.edges(), older.edges(), "旧形变路径的 edges() 按当前缓冲重新生成");
        assertEquals(newer.sampleAt(1.0), older.sampleAt(1.0));
        double probe = newer.length() * .6;
        assertEquals(newer.sampleAt(probe), older.sampleAt(probe));
        for (int i = 0; i < 32; i++) {
            double distance = (i + .25) * newer.length() / 32;
            assertEquals(newer.sampleAt(distance).point(), older.sampleAt(distance).point());
        }
        // 基础路径始终不可变，不受缓冲复用影响。
        assertEquals(BeltPath2D.build(STADIUM, 1e-9, false).length(), base.length(), 0.0);
        assertEquals(8.513242223531684, base.length(), 1e-12);
        assertTrue(base.points().size() < older.points().size());
    }

    @Test
    void failedSagStillOverwritesSharedBufferAndClearsWholeHeightsArray() {
        BeltPath2D base = stadium();
        BeltPath2D.SagBuffer shared = new BeltPath2D.SagBuffer();
        int upper = straightIndex(base, true);
        double[] valid = new double[base.segments().size()];
        valid[upper] = .12;
        BeltPath2D held = base.withSag(DOWN, valid, shared);
        assertNotSame(base, held);
        List<Vec2> heldSnapshot = held.points();
        double heldLength = held.length();

        // 半径 0.03 m、间距 3 m 的两轮：只给上行程 0.12 m 垂度会让上行程穿过下行程，
        // 整圈校验（自交/包围）失败并返回基础路径。该调用仍会覆写共享缓冲。
        BeltPath2D tiny = BeltPath2D.build(List.of(new Circle2D(0, 0, .03), new Circle2D(3, 0, .03)), 1e-9, false);
        int tinyUpper = straightIndex(tiny, true);
        double[] failing = new double[tiny.segments().size() + 2];
        failing[tinyUpper] = .12;
        failing[tiny.segments().size()] = 7.0;
        failing[tiny.segments().size() + 1] = -3.0;

        assertSame(tiny, tiny.withSag(DOWN, failing, shared), "相交失败应返回基础包络自身");
        for (int i = 0; i < failing.length; i++) {
            assertPositiveZero(failing[i], "整圈校验失败时 Arrays.fill 会把整个 heights（含尾部）清零: i=" + i);
        }
        assertNotEquals(heldSnapshot, held.points(), "失败的 withSag 只要进入采样阶段就已覆写共享缓冲");
        assertEquals(heldLength, held.length(), 0.0, "旧路径长度快照不随失败调用更新");

        // 失败后缓冲仍可复用：重新做一次有效垂度，旧路径再次跟随新缓冲。
        double[] again = new double[base.segments().size()];
        again[upper] = .06;
        BeltPath2D recovered = base.withSag(DOWN, again, shared);
        assertNotSame(base, recovered);
        assertEquals(.06, again[upper], 0.0);
        assertEquals(recovered.points(), held.points());
        assertNotEquals(heldLength, recovered.length(), 1e-6);
        assertTrue(recovered.length() < heldLength, "失败后重新施加 0.06 m 垂度的新路径周长小于旧快照");
        double recoveredProbe = recovered.length() * .5;
        assertEquals(recoveredProbe, recovered.distanceAt(recovered.sampleAt(recoveredProbe).point()), 1e-8,
                "失败后恢复复用的缓冲仍应支持弧长往返换算");
    }

    @Test
    void sagBufferGrowsForLargerPathAndCanBeReusedForSmallerPathAgain() {
        BeltPath2D base = stadium();
        BeltPath2D.SagBuffer grow = new BeltPath2D.SagBuffer();
        int upper = straightIndex(base, true);

        double[] smallHeights = new double[base.segments().size()];
        smallHeights[upper] = .05;
        BeltPath2D small = base.withSag(DOWN, smallHeights, grow);
        assertNotSame(base, small);
        List<Vec2> smallSnapshot = small.points();
        double smallLength = small.length();

        // 12 轮随机坡道：段数与采样点数都超过双轮 stadium，触发缓冲数组扩容。
        Random random = new Random(0xB317);
        BeltPath2D bigBase = BeltPath2D.build(wideRow(12, random), 1e-9, false);
        double[] bigHeights = bigBase.segments().stream()
                .mapToDouble(span -> span.isStraight() && span.direction().y() >= 0 ? .1 : 0)
                .toArray();
        BeltPath2D big = bigBase.withSag(DOWN, bigHeights, grow);

        assertNotSame(bigBase, big);
        assertTrue(big.points().size() > smallSnapshot.size(), "12 轮路径应有更多采样点并触发扩容");
        assertNotEquals(bigBase.length(), big.length(), 1e-9);
        assertEquals(big.points(), small.points(), "扩容后旧的小路径跟随同一缓冲的当前内容");
        assertNotEquals(smallSnapshot, small.points());
        assertEquals(smallLength, small.length(), 0.0, "旧小路径的 length() 仍是旧快照");
        double bigLength = big.length();

        // 同一大缓冲再次服务双轮小路径（缩回）：不抛数组越界、结果与首次小垂度一致。
        double[] shrinkHeights = new double[base.segments().size()];
        shrinkHeights[upper] = .03;
        BeltPath2D smallAgain = base.withSag(DOWN, shrinkHeights, grow);
        assertNotSame(base, smallAgain);
        assertEquals(smallSnapshot.size(), smallAgain.points().size());
        assertEquals(smallAgain.points(), big.points(), "大路径的 points() 现在读到小路径的缓冲内容");
        assertEquals(smallAgain.edges(), big.edges());
        assertEquals(bigLength, big.length(), 0.0, "大路径的 length() 保持旧快照");
        assertTrue(smallAgain.length() < bigLength);
        assertTrue(smallAgain.sampleAt(smallAgain.length() * .5).point().isFinite());
        assertEquals(smallAgain.length() * .5,
                smallAgain.distanceAt(smallAgain.sampleAt(smallAgain.length() * .5).point()), 1e-8,
                "缩回复用后弧长往返换算仍然自洽");
    }

    @Test
    void earlyReturnWithoutDeformationLeavesBufferIntactAndPreservesTrailingHeights() {
        BeltPath2D base = stadium();
        BeltPath2D.SagBuffer keep = new BeltPath2D.SagBuffer();
        int upper = straightIndex(base, true);
        double[] prime = new double[base.segments().size()];
        prime[upper] = .12;
        BeltPath2D deformed = base.withSag(DOWN, prime, keep);
        assertNotSame(base, deformed);
        List<Vec2> snapshot = deformed.points();
        double snapshotLength = deformed.length();
        double snapshotArea = deformed.signedArea();

        List<Vec2> earlyGravities = List.of(Vec2.ZERO, new Vec2(Double.NaN, 0), new Vec2(1, 0));
        for (Vec2 gravity : earlyGravities) {
            double[] heights = {.12, .12, .12, .12, 7.0, -3.0};
            assertSame(base, base.withSag(gravity, heights, keep), "无有效正垂度时应提前返回基础包络: " + gravity);
            for (int i = 0; i < base.segments().size(); i++) {
                assertPositiveZero(heights[i], "提前返回前已把基础段候选值写回 0: i=" + i);
            }
            assertEquals(7.0, heights[4], 0.0, "提前返回不触碰尾部");
            assertEquals(-3.0, heights[5], 0.0, "提前返回不触碰尾部");
            assertEquals(snapshot, deformed.points(), "未进入采样阶段的调用不得覆写共享缓冲: " + gravity);
            assertEquals(snapshotLength, deformed.length(), 0.0);
            assertEquals(snapshotArea, deformed.signedArea(), 0.0);
        }

        // 再次确认被保留的路径仍真实来自最初的有效形变。
        assertEquals(.12, prime[upper], 0.0);
        assertTrue(deformed.length() > base.length() + 1e-3);
        assertEquals(base.length(), BeltPath2D.build(STADIUM, 1e-9, false).length(), 0.0,
                "重新构建的基础路径长度应保持不变");
        assertEquals(base.signedArea(), BeltPath2D.build(STADIUM, 1e-9, false).signedArea(), 0.0);
    }
}
