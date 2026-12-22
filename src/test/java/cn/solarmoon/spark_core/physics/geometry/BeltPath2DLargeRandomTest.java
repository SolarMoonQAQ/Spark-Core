package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 更大规模随机轮组的回归测试（12 / 16 / 24 / 32 轮）。
 *
 * <p>原 {@code BeltPath2DTest} 的随机用例最多 7 轮、60 组；计划 §6.5 要求补“更大随机轮组”的缺口。
 * 本类用固定种子生成 12–32 轮履带，逐组检查闭环不自交、不切入任何轮盘、包住全部轮心且圆弧扫角
 * 与整体绕向一致，并覆盖显式顺时针入口。</p>
 *
 * <p>复杂度提示：{@code OrderedBeltSolver} 每跨段可见性约 {@code O(n³)}、整轮最坏约 {@code O(n⁴)}，
 * 另有 {@code O(m²)} 自交检查。这里每组只做一次构建与轻量校验，轮数与组数经过取舍，使本类在普通
 * 开发机上保持在秒级以内；它不是性能基准，真实帧耗时仍需在适配层用目标硬件测量。种子固定，
 * 不依赖系统时间或随机并行顺序，结果可重复。</p>
 */
class BeltPath2DLargeRandomTest {
    private static final double EPS = 1e-9;

    @Test
    void wideRandomTracksFromTwelveToThirtyTwoWheelsStayValid() {
        int[] wheelCounts = {12, 16, 24, 32};
        int[] samplesPerSize = {12, 10, 8, 6};
        for (int size = 0; size < wheelCounts.length; size++) {
            int wheelCount = wheelCounts[size];
            for (int sample = 0; sample < samplesPerSize[size]; sample++) {
                List<Circle2D> circles = wideRow(wheelCount,
                        new Random(0x5EED0000L + wheelCount * 100L + sample));
                BeltPath2D path = BeltPath2D.build(circles, EPS, false);
                assertValidLoop(path, "wide n=" + wheelCount + " sample=" + sample);
                assertEquals(wheelCount, path.inputCircles().size());
                assertTrue(path.length() > wheelCount, "32 轮级长履带的周长应随轮数增长");
                assertTrue(path.signedArea() > 0, "显式逆时针入口应得到正有向面积");
                assertFalse(path.reversedFromInput());
                assertTrue(path.linkCount(.2, 4) % 4 == 0);
            }
        }
    }

    @Test
    void compactRollerCoasterTracksFromTwelveToThirtyTwoWheelsStayValid() {
        int[] wheelCounts = {12, 16, 24, 32};
        int[] samplesPerSize = {10, 8, 6, 5};
        for (int size = 0; size < wheelCounts.length; size++) {
            int wheelCount = wheelCounts[size];
            for (int sample = 0; sample < samplesPerSize[size]; sample++) {
                List<Circle2D> circles = compactRollerCoaster(wheelCount,
                        new Random(0xC0FFEE00L + wheelCount * 100L + sample));
                BeltPath2D path = BeltPath2D.build(circles, EPS, false);
                assertValidLoop(path, "compact n=" + wheelCount + " sample=" + sample);
                assertTrue(path.signedArea() > 0);
                assertFalse(path.vertices().isEmpty());
                assertTrue(path.sampleAt(path.length() * .83).point().isFinite());
            }
        }
    }

    @Test
    void explicitClockwiseLargeTrackFollowsSavedWinding() {
        for (int sample = 0; sample < 8; sample++) {
            List<Circle2D> circles = wideRow(12, new Random(0x5EED0000L + 12 * 100L + sample));
            BeltPath2D counterClockwise = BeltPath2D.build(circles, EPS, false);
            BeltPath2D clockwise = BeltPath2D.build(circles, EPS, true);

            assertValidLoop(counterClockwise, "ccw sample=" + sample);
            assertValidLoop(clockwise, "cw sample=" + sample);
            assertTrue(counterClockwise.signedArea() > 0);
            assertTrue(clockwise.signedArea() < 0, "显式 clockwise=true 必须保持顺时针带路");
            assertFalse(counterClockwise.reversedFromInput());
            assertFalse(clockwise.reversedFromInput(), "三轮及以上不反转输入成员表");
            assertEquals(circles, clockwise.inputCircles());
            // 非凸随机轮组允许两个绕向因接触拓扑/采样弧长略有差异，但都必须包住全部轮心且不自交，
            // 以上 assertValidLoop 与 signedArea 符号断言即为契约；不在此锁定两绕向长度相等。
        }
    }

    @Test
    void thirtyTwoWheelDeterministicTrackExercisesBothContactsAndArcSampling() {
        List<Circle2D> circles = wideRow(32, new Random(0x5EED0000L + 3200L + 3));
        BeltPath2D path = BeltPath2D.build(circles, EPS, false);

        assertValidLoop(path, "deterministic n=32");
        assertEquals(32, path.inputCircles().size());
        assertTrue(path.arcs().size() >= 2, "两端轮至少各有一段凸包弧");
        assertFalse(path.pointContacts().isEmpty(), "随机起伏的中间轮应产生至少一个凹/直点接触");
        assertFalse(path.vertices().isEmpty(), "接触顶点序列非空");
        assertTrue(path.vertices().stream().anyMatch(vertex -> vertex.type() == BeltPath2D.VertexType.CONVEX));
        assertTrue(path.vertices().stream().anyMatch(vertex -> vertex.type() == BeltPath2D.VertexType.CONCAVE
                || vertex.type() == BeltPath2D.VertexType.STRAIGHT));
        assertTrue(path.length() > 30, "32 轮、约 1.2 m 间距的履带周长应超过 30 m");
        assertTrue(path.signedArea() > 0);
        // 弧采样约 1° 一点，整圈折线点数应远大于轮数。
        assertTrue(path.points().size() > 32 * 4);
        for (int i = 0; i < 64; i++) {
            BeltPath2D.Sample sample = path.sampleAt(i * path.length() / 64.0);
            assertTrue(sample.point().isFinite());
            assertEquals(1.0, sample.tangent().length(), 1e-9);
            assertEquals(1.0, sample.normal().length(), 1e-9);
            assertEquals(0.0, path.distanceToBoundary(sample.point()), 1e-6);
        }
    }

    /** 宽间距履带：X 间距 1.2 m，中间轮高度 U[-0.2, 0.4] m，半径 U[0.25, 0.45] m，首尾轮接地。 */
    private static List<Circle2D> wideRow(int count, Random random) {
        List<Circle2D> circles = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            circles.add(new Circle2D(i * 1.2,
                    i == 0 || i == count - 1 ? 0 : random.nextDouble() * .6 - .2,
                    .25 + random.nextDouble() * .2));
        }
        return circles;
    }

    /** 紧凑起伏履带：X 间距 1.1 m（仍大于最大半径和 0.9 m，圆盘不重叠），中间轮高度 U[-0.15, 0.45] m。 */
    private static List<Circle2D> compactRollerCoaster(int count, Random random) {
        List<Circle2D> circles = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            circles.add(new Circle2D(i * 1.1,
                    i == 0 || i == count - 1 ? 0 : random.nextDouble() * .6 - .15,
                    .25 + random.nextDouble() * .2));
        }
        return circles;
    }

    private static void assertValidLoop(BeltPath2D path, String label) {
        assertFalse(selfIntersects(path.points()), label + ": belt crosses itself");
        double clearance = minWheelClearance(path, path.inputCircles());
        assertTrue(clearance >= -1e-4, label + ": belt cuts a wheel, clearance=" + clearance);
        for (Circle2D circle : path.inputCircles()) {
            assertTrue(path.containsPoint(circle.center()), label + ": wheel center outside belt: " + circle);
        }
        double sign = Math.signum(path.signedArea());
        assertTrue(sign != 0, label + ": zero signed area");
        for (BeltPath2D.ArcContact arc : path.arcs()) {
            assertTrue(sign * arc.sweep() >= 0, label + ": arc reverses the belt direction, wheel=" + arc.wheelIndex());
            assertTrue(arc.contactLength() >= 0);
        }
        double length = path.length();
        for (int i = 0; i < 8; i++) {
            BeltPath2D.Sample sample = path.sampleAt((i + .3) * length / 8.0);
            assertEquals(0.0, sample.tangent().dot(sample.normal()), 1e-9, label + ": tangent/normal not orthogonal");
        }
    }

    private static double distancePointSegment(Vec2 point, Vec2 a, Vec2 b) {
        Vec2 ab = b.sub(a);
        double lengthSq = ab.lengthSquared();
        if (lengthSq <= EPS * EPS) {
            return point.distance(a);
        }
        double t = point.sub(a).dot(ab) / lengthSq;
        t = Math.max(0, Math.min(1, t));
        return point.distance(a.add(ab.mul(t)));
    }

    private static double minWheelClearance(BeltPath2D path, List<Circle2D> circles) {
        double worst = Double.POSITIVE_INFINITY;
        for (Circle2D circle : circles) {
            for (BeltPath2D.Edge edge : path.edges()) {
                worst = Math.min(worst,
                        distancePointSegment(circle.center(), edge.start(), edge.end()) - circle.radius());
            }
        }
        return worst;
    }

    private static boolean selfIntersects(List<Vec2> points) {
        int n = points.size();
        for (int i = 0; i < n; i++) {
            Vec2 a = points.get(i);
            Vec2 b = points.get((i + 1) % n);
            if (a.distance(b) <= EPS) {
                continue;
            }
            for (int j = i + 1; j < n; j++) {
                if (j == i || j == (i + 1) % n || i == (j + 1) % n) {
                    continue;
                }
                Vec2 c = points.get(j);
                Vec2 d = points.get((j + 1) % n);
                if (c.distance(d) <= EPS) {
                    continue;
                }
                if (segmentsIntersect(a, b, c, d)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean segmentsIntersect(Vec2 a, Vec2 b, Vec2 c, Vec2 d) {
        Vec2 ab = b.sub(a);
        Vec2 cd = d.sub(c);
        double denominator = ab.cross(cd);
        if (Math.abs(denominator) <= 1e-12) {
            return false;
        }
        Vec2 ac = c.sub(a);
        double t = ac.cross(cd) / denominator;
        double u = ac.cross(ab) / denominator;
        return t > 1e-9 && t < 1 - 1e-9 && u > 1e-9 && u < 1 - 1e-9;
    }
}
