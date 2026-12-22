package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异常分类、凸包回退边界、输入容差与查询入口契约。
 *
 * <p>锁定计划 §6.4 的关键约定：非法输入与几何求解失败抛<b>普通</b> {@code IllegalArgumentException}；
 * 仅相邻轮心重合在拓扑构建阶段暴露时抛 {@code DegenerateLayoutException}；{@code build} 不会自动
 * 回退凸包，重叠轮组必须由适配层显式调用 {@code convexFallback}；两轮重叠/包含仍是合法布局。
 * 同时覆盖容差、弧长回绕/非法参数与凸包回退的圆弧恢复。</p>
 */
class BeltPath2DExceptionContractTest {
    private static final double PI = Math.PI;
    private static final List<Circle2D> STADIUM = List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4));

    private static Circle2D circle(double x, double y, double r) {
        return new Circle2D(x, y, r);
    }

    private static void assertPlainIllegalArgument(Executable action, String label) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, action, label);
        assertEquals(IllegalArgumentException.class, error.getClass(),
                label + " 应为普通 IllegalArgumentException，而不是 DegenerateLayoutException 等子类: " + error);
    }

    private static List<Circle2D> overlappingTriple() {
        // 前两轮圆盘重叠；第三轮远离。总轮数 >= 3 时有序点接触模型拒绝该输入。
        return List.of(circle(0, 0, .4), circle(.3, 0, .4), circle(1.6, .1, .3));
    }

    @Test
    void malformedInputsFailWithPlainIllegalArgumentException() {
        List<Circle2D> nullList = null;
        assertPlainIllegalArgument(() -> BeltPath2D.build(nullList), "build(null)");
        assertPlainIllegalArgument(() -> BeltPath2D.build(nullList, 1e-9), "build(null, eps)");
        assertPlainIllegalArgument(() -> BeltPath2D.build(nullList, 1e-9, false), "build(null, eps, false)");
        assertPlainIllegalArgument(() -> BeltPath2D.build(List.of()), "empty wheel list");
        assertPlainIllegalArgument(() -> BeltPath2D.build(List.of(circle(0, 0, .4))), "single wheel");
        assertPlainIllegalArgument(() -> BeltPath2D.build(Arrays.asList(circle(0, 0, .4), null)), "null wheel element");
        assertPlainIllegalArgument(() -> BeltPath2D.build(List.of(circle(0, 0, 0), circle(1, 0, .4))), "zero radius");
        assertPlainIllegalArgument(() -> BeltPath2D.build(List.of(circle(0, 0, 1e-10), circle(1, 0, .4))),
                "radius below 1e-9 threshold");
        assertPlainIllegalArgument(() -> BeltPath2D.build(List.of(circle(0, 0, 1e-9), circle(2, 0, .4))),
                "radius equal to 1e-9 threshold is rejected");

        List<Circle2D> validPair = List.of(circle(0, 0, .4), circle(2, 0, .4));
        for (double epsilon : new double[]{0.0, -0.0, -1e-9, Double.NaN, Double.NEGATIVE_INFINITY}) {
            assertPlainIllegalArgument(() -> BeltPath2D.build(validPair, epsilon), "turnEpsilon=" + epsilon);
            assertPlainIllegalArgument(() -> BeltPath2D.build(validPair, epsilon, false), "explicit turnEpsilon=" + epsilon);
        }

        List<Circle2D> overlapping = overlappingTriple();
        assertTrue(BeltPath2D.hasOverlappingWheels(overlapping));
        for (boolean clockwise : new boolean[]{false, true}) {
            assertPlainIllegalArgument(() -> BeltPath2D.build(overlapping, 1e-9, clockwise),
                    "overlapping wheels, clockwise=" + clockwise);
        }
        assertPlainIllegalArgument(() -> BeltPath2D.build(overlapping), "overlapping wheels convenience build");
        assertPlainIllegalArgument(() -> BeltPath2D.build(overlapping, 1e-9), "overlapping wheels convenience build with eps");
        IllegalArgumentException overlap = assertThrows(IllegalArgumentException.class, () -> BeltPath2D.build(overlapping));
        assertTrue(overlap.getMessage() != null && overlap.getMessage().contains("overlap"),
                "重叠轮盘的普通 IAE 应保留 overlap 诊断消息");
    }

    @Test
    void convexFallbackRejectsInvalidCirclesOrDegenerateHullWithPlainIllegalArgumentException() {
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(null), "fallback(null)");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(null, true), "fallback(null, true)");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(List.of()), "fallback(empty)");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(List.of(circle(0, 0, .4))), "fallback(single)");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(List.of(circle(0, 0, 0), circle(2, 0, .4))),
                "fallback zero radius");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(List.of(circle(0, 0, 1e-10), circle(2, 0, .4))),
                "fallback radius <= 1e-9");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(Arrays.asList(circle(0, 0, .4), null)),
                "fallback null element");
        // 半径 1e-7 m 的轮子虽通过半径 > 1e-9 的校验，但采样点尺度接近凸包的绝对容差 1e-12，
        // 共线判定会把整个凸包削到不足 3 个顶点，回退必须显式失败而不是返回退化折线。
        IllegalArgumentException degenerateHull = assertThrows(IllegalArgumentException.class,
                () -> BeltPath2D.convexFallback(List.of(circle(0, 0, 1e-7), circle(0, 0, 1e-7))));
        assertEquals(IllegalArgumentException.class, degenerateHull.getClass());
        assertTrue(degenerateHull.getMessage() != null && degenerateHull.getMessage().contains("degenerate"),
                "退化凸包应保留 degenerate 诊断消息");
        assertPlainIllegalArgument(() -> BeltPath2D.convexFallback(List.of(circle(0, 0, 1e-7), circle(0, 0, 1e-7)), true),
                "fallback degenerate tiny circles clockwise");
        // 正常尺寸的同心重复圆则只是同一圆边界的重复采样，凸包仍是该圆的多边形近似，不视为退化。
        BeltPath2D duplicateSampling = BeltPath2D.convexFallback(List.of(circle(0, 0, .4), circle(0, 0, .4)));
        assertTrue(duplicateSampling.isConvex());
        assertEquals(128, duplicateSampling.points().size(), "两个同心重复圆各自采样的点经去重后仍是 128 边形");
    }

    @Test
    void adjacentCoincidentCentersAreReportedAsDedicatedDegenerateLayoutException() {
        // 半径足够小使“圆盘重叠”宽容差（1e-6 m）不触发，从而让相邻轮心重合进入拓扑构建阶段。
        double tiny = 1e-7;
        List<Circle2D> coincidentAtStart = List.of(circle(0, 0, tiny), circle(0, 0, tiny), circle(1, 0, tiny));
        List<Circle2D> coincidentAtTail = List.of(circle(1, 0, tiny), circle(0, 0, tiny), circle(0, 0, tiny));
        for (List<Circle2D> circles : List.of(coincidentAtStart, coincidentAtTail)) {
            assertFalse(BeltPath2D.hasOverlappingWheels(circles), "极小半径使重叠宽容差判定为不重叠");
            for (boolean clockwise : new boolean[]{false, true}) {
                BeltPath2D.DegenerateLayoutException explicit = assertThrows(BeltPath2D.DegenerateLayoutException.class,
                        () -> BeltPath2D.build(circles, 1e-9, clockwise));
                assertEquals(BeltPath2D.DegenerateLayoutException.class, explicit.getClass());
                assertTrue(explicit instanceof IllegalArgumentException, "DegenerateLayoutException 必须继承 IllegalArgumentException");
                assertTrue(explicit.getMessage() != null && !explicit.getMessage().isBlank());
            }
            BeltPath2D.DegenerateLayoutException convenience = assertThrows(BeltPath2D.DegenerateLayoutException.class,
                    () -> BeltPath2D.build(circles));
            assertEquals(BeltPath2D.DegenerateLayoutException.class, convenience.getClass());
            assertThrows(BeltPath2D.DegenerateLayoutException.class, () -> BeltPath2D.build(circles, 1e-9));
        }
    }

    @Test
    void overlappingWheelsNeverFallBackAutomaticallyAndFallbackFollowsWinding() {
        List<Circle2D> overlapping = new ArrayList<>(overlappingTriple());
        List<Circle2D> expected = List.copyOf(overlapping);
        assertTrue(BeltPath2D.hasOverlappingWheels(overlapping));

        // build 只抛普通 IAE，不返回凸包；适配层才可显式选择 fallback。
        assertPlainIllegalArgument(() -> BeltPath2D.build(overlapping, 1e-9, false), "build overlapping must fail");

        BeltPath2D fallback = BeltPath2D.convexFallback(overlapping);
        overlapping.clear(); // 回退路径必须复制输入，不能引用调用方的可变列表。
        assertEquals(expected, fallback.inputCircles());
        assertEquals(expected, fallback.orderedCircles());
        assertTrue(fallback.segments().isEmpty());
        assertTrue(fallback.arcs().isEmpty());
        assertTrue(fallback.pointContacts().isEmpty());
        assertTrue(fallback.vertices().size() >= 3, "凸包回退保留每个圆被采到凸包上的边界顶点");
        for (BeltPath2D.Vertex vertex : fallback.vertices()) {
            assertEquals(-1, vertex.wheelIndex(), "凸包顶点不对应真实接触轮");
            assertEquals(BeltPath2D.VertexType.STRAIGHT, vertex.type());
            assertEquals(0.0, vertex.turn(), 0.0);
        }
        assertTrue(fallback.isConvex());
        assertTrue(fallback.signedArea() > 0, "默认凸包回退为逆时针");
        assertTrue(fallback.length() > 0);
        assertTrue(fallback.sampleAt(fallback.length() * .37).point().isFinite());
        assertTrue(fallback.linkCount(.2) > 0);
        assertThrows(UnsupportedOperationException.class, () -> fallback.inputCircles().add(circle(9, 9, .1)));
        assertThrows(UnsupportedOperationException.class, () -> fallback.points().add(Vec2.ZERO));
        assertThrows(UnsupportedOperationException.class, () -> fallback.arcs().add(null));

        BeltPath2D clockwise = BeltPath2D.convexFallback(expected, true);
        assertTrue(clockwise.isConvex());
        assertTrue(clockwise.signedArea() < 0, "clockwise=true 输出顺时针凸包");
        assertEquals(-fallback.signedArea(), clockwise.signedArea(), 1e-12);
        assertEquals(fallback.length(), clockwise.length(), 1e-12, "绕向不改变周长");
        List<Vec2> reversed = new ArrayList<>(fallback.points());
        Collections.reverse(reversed);
        assertEquals(reversed, clockwise.points(), "顺时针回退是逆时针点列的反序");
        assertEquals(reversed.get(0), clockwise.sampleAt(0).point());
        assertSame(clockwise, clockwise.withSag(new Vec2(0, -1), new double[]{.12, .12}, new BeltPath2D.SagBuffer()),
                "凸包回退路径的 withSag 返回自身");
    }

    @Test
    void twoWheelLayoutsMayStillOverlapOrBeContained() {
        List<Circle2D> overlappingPair = List.of(circle(0, 0, 1), circle(.5, 0, 1));
        assertTrue(BeltPath2D.hasOverlappingWheels(overlappingPair), "重叠判定对两轮也返回 true");
        BeltPath2D overlapping = BeltPath2D.build(overlappingPair, 1e-9, false);
        assertTrue(overlapping.isConvex());
        assertEquals(2, overlapping.arcs().size());
        assertTrue(overlapping.pointContacts().isEmpty());
        // 两个单位圆相距 0.5：两条水平外公切线各长 0.5，左右各包半圆 => 2π + 1。
        assertEquals(2 * Math.PI + 1.0, overlapping.length(), 0.005);
        assertTrue(overlapping.signedArea() > Math.PI);
        assertEquals(4, overlapping.segments().size(), "两轮重叠仍由两段圆弧与两段直线组成");
        assertFalse(overlapping.reversedFromInput());

        List<Circle2D> containedPair = List.of(circle(0, 0, 1), circle(.2, 0, .2));
        assertTrue(BeltPath2D.hasOverlappingWheels(containedPair));
        BeltPath2D contained = BeltPath2D.build(containedPair, 1e-9, false);
        assertTrue(contained.isConvex());
        assertEquals(1, contained.arcs().size(), "小轮被包含时退化为外圆整圆");
        assertEquals(2 * Math.PI, contained.length(), 0.01);
        assertEquals(0, contained.pointContacts().size());
    }

    @Test
    void hasOverlappingWheelsUsesStrictToleranceAndDoesNotSilentlyAcceptNull() {
        assertFalse(BeltPath2D.hasOverlappingWheels(List.of()));
        assertFalse(BeltPath2D.hasOverlappingWheels(List.of(circle(0, 0, .4))));
        assertFalse(BeltPath2D.hasOverlappingWheels(List.of(circle(0, 0, .4), circle(.8, 0, .4))),
                "恰好外切不算重叠");
        assertFalse(BeltPath2D.hasOverlappingWheels(List.of(circle(0, 0, .4), circle(.800001, 0, .4))),
                "有间隙不算重叠");
        assertTrue(BeltPath2D.hasOverlappingWheels(List.of(circle(0, 0, .4), circle(.799998, 0, .4))),
                "圆心距 < r1+r2-1e-6 才算重叠");
        assertTrue(BeltPath2D.hasOverlappingWheels(List.of(circle(0, 0, .4), circle(.7, 0, .4))));
        assertThrows(NullPointerException.class, () -> BeltPath2D.hasOverlappingWheels(null));
        assertThrows(NullPointerException.class,
                () -> BeltPath2D.hasOverlappingWheels(Arrays.asList(circle(0, 0, .4), null)));
    }

    @Test
    void sampleAtWrapsFiniteArcLengthsAndRejectsNonFiniteOnes() {
        BeltPath2D path = BeltPath2D.build(STADIUM, 1e-9, false);
        double length = path.length();
        assertEquals(0.0, path.sampleAt(0).point().distance(path.sampleAt(length).point()), 1e-9);
        assertEquals(0.0, path.sampleAt(0).tangent().distance(path.sampleAt(length).tangent()), 1e-9);
        assertEquals(0.0, path.sampleAt(-.25).point().distance(path.sampleAt(length - .25).point()), 1e-9,
                "负弧长按闭环向前回绕");
        assertEquals(0.0, path.sampleAt(-.25).tangent().distance(path.sampleAt(length - .25).tangent()), 1e-9);
        assertEquals(0.0, path.sampleAt(-length).point().distance(path.sampleAt(0).point()), 1e-9);
        assertEquals(0.0, path.sampleAt(length * 3.5).point().distance(path.sampleAt(length * .5).point()), 1e-9,
                "超过一周的弧长按周长取模");
        assertEquals(length - .25, path.sampleAt(-.25).arcLength(), 1e-9, "Sample.arcLength 为归一化后的弧长");
        assertEquals(.5 * length, path.sampleAt(length * 3.5).arcLength(), 1e-9);
        for (double raw : new double[]{-5 * length - .25, -1e-12, -0.0, 0.0, length * .5,
                length - 1e-9, length, length + .3, 10 * length + .17}) {
            BeltPath2D.Sample sample = path.sampleAt(raw);
            assertTrue(sample.arcLength() >= 0.0 && sample.arcLength() < length,
                    "sampleAt 返回的 arcLength 必须回绕到 [0, length): raw=" + raw + ", actual=" + sample.arcLength());
            assertEquals(0.0, path.sampleAt(sample.arcLength()).point().distance(sample.point()), 1e-9,
                    "返回的 arcLength 可直接再次传入 sampleAt 并回到同一点: raw=" + raw);
        }

        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            assertPlainIllegalArgument(() -> path.sampleAt(invalid), "sampleAt(" + invalid + ")");
        }
    }

    @Test
    void linkCountRejectsNonPositiveOrNaNAndSaturatesPeriodHandling() {
        BeltPath2D path = BeltPath2D.build(STADIUM, 1e-9, false);
        for (double invalid : new double[]{0.0, -0.0, -0.2, Double.NaN, Double.NEGATIVE_INFINITY}) {
            assertPlainIllegalArgument(() -> path.linkCount(invalid), "linkCount(" + invalid + ")");
            assertPlainIllegalArgument(() -> path.linkCount(invalid, 3), "linkCount(" + invalid + ", 3)");
        }
        // 正无穷节长在现有实现中不抛异常：链路长度/∞ 取整为 0，再被下限抬到 1 或一个周期 K。
        assertEquals(1, path.linkCount(Double.POSITIVE_INFINITY));
        assertEquals(3, path.linkCount(Double.POSITIVE_INFINITY, 3));
        // 非正周期按 1 处理，与单节公式一致（原 34 用例已覆盖 0/1）。
        assertEquals(path.linkCount(.2), path.linkCount(.2, -5));
        assertTrue(path.linkCount(.2, 3) >= 3);
        assertTrue(path.linkCount(.2, 3) % 3 == 0);
    }

    @Test
    void wheelContactFallsBackToRimRecoveryForConvexHullAndRejectsUnknownWheel() {
        BeltPath2D path = BeltPath2D.build(STADIUM, 1e-9, false);
        BeltPath2D.ArcContact explicitArc = path.arcs().stream()
                .filter(arc -> arc.wheelIndex() == 0).findFirst().orElseThrow();
        assertSame(explicitArc, path.wheelContact(0), "有显式圆弧时直接返回 arcs() 中同一记录");
        assertThrows(IndexOutOfBoundsException.class, () -> path.wheelContact(2));
        assertThrows(IndexOutOfBoundsException.class, () -> path.wheelContact(-1));

        // 凸包回退没有 arcs()，按折线上连续落在轮缘上的顶点恢复近似圆弧。
        BeltPath2D hull = BeltPath2D.convexFallback(STADIUM);
        for (int wheel = 0; wheel < 2; wheel++) {
            BeltPath2D.ArcContact recovered = hull.wheelContact(wheel);
            assertNotNull(recovered, "凸包外露轮应能恢复包裹段: wheel=" + wheel);
            assertEquals(wheel, recovered.wheelIndex());
            assertEquals(PI, Math.abs(recovered.sweep()), 1e-9, "stadium 两端的凸包弧各约半圆");
            assertEquals(.4 * PI, recovered.contactLength(), 1e-9);
            assertTrue(recovered.contactPoints().size() >= 60, "恢复的弧应保留凸包上的轮缘采样点");
        }

        // 被外圆完全遮住的内部轮没有轮缘顶点暴露在凸包上，恢复失败返回 null。
        BeltPath2D nested = BeltPath2D.convexFallback(List.of(circle(0, 0, 1), circle(0, 0, .2), circle(3, 0, .5)));
        assertNotNull(nested.wheelContact(0));
        assertNull(nested.wheelContact(1), "被包住的内轮不应恢复出接触弧");
        assertNotNull(nested.wheelContact(2));
    }
}
