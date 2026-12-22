package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BeltPath2D} 的纯 JUnit 行为契约（自 Machine-Max {@code util/geometry} 迁移并补充
 * 凸包边界、{@code DegenerateLayoutException}、凸包轮缘恢复与 {@code SagBuffer} 扩容缩回等用例）。
 *
 * <p>不启动 Minecraft，也不加载 Bullet；只检查 2D 几何。覆盖凸布局、平地、2 轮 stadium/包含、
 * 抬起/降低负重轮、锚定顺序（三角形 vs 抬起中间轮）、反向输入、弧长采样、无自交/不切入轮子
 * 与非法输入。</p>
 */
class BeltPath2DTest {
    @Test
    void sagPreservesTangenciesAndBuildsAConsistentDistanceIndex() {
        var wheels = List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4));
        for (boolean clockwise : new boolean[]{false, true}) {
            var base = BeltPath2D.build(wheels, 1e-9, clockwise);
            assertEquals(4, base.segments().size());
            Vec2 down = new Vec2(0, -1);
            double[] heights = base.segments().stream()
                    .mapToDouble(span -> span.isStraight() && span.start().y() > 0 ? .12 : 0).toArray();
            var render = base.withSag(down, heights, new BeltPath2D.SagBuffer());
            assertNotEquals(base, render);
            assertEquals(.01163, render.length() - base.length(), 3e-6);
            var upper = base.segments().stream()
                    .filter(span -> span.isStraight() && span.start().y() > 0).findFirst().orElseThrow();
            double start = render.distanceAt(upper.start());
            double end = render.distanceAt(upper.end());
            double spanLength = forwardArcDiff(start, end, render.length());
            var middle = render.sampleAt(start + spanLength / 2);
            assertEquals(1.5, middle.point().x(), 1e-9);
            assertEquals(.28, middle.point().y(), 1e-9);
            assertEquals(0, render.sampleAt(start).tangent().distance(upper.direction()), 1e-8);
            assertEquals(0, render.sampleAt(end).tangent().distance(upper.direction()), 1e-8);
            assertEquals(0, render.sampleAt(start).point().distance(upper.start()), 1e-8);
            assertEquals(0, render.sampleAt(end).point().distance(upper.end()), 1e-8);
            for (int i = 0; i < 100; i++) {
                double distance = (i + .3) * render.length() / 100;
                assertEquals(distance, render.distanceAt(render.sampleAt(distance).point()), 1e-8);
            }
            assertFalse(selfIntersects(render.points()));
            for (var wheel : wheels) assertTrue(render.containsPoint(wheel.center()));
        }
    }

    @Test
    void sagStopsBeforeAnInteriorWheelAndIgnoresParallelGravityAndHullFallback() {
        var wheels = List.of(new Circle2D(0, 0, .4), new Circle2D(1.5, .13, .22),
                new Circle2D(3, 0, .4));
        var base = BeltPath2D.build(wheels, 1e-9, false);
        var span = base.segments().stream()
                .filter(s -> s.isStraight() && s.start().y() > .39 && s.end().y() > .39)
                .findFirst().orElseThrow();
        Vec2 down = new Vec2(0, -1);
        double[] heights = new double[base.segments().size()];
        int index = base.segments().indexOf(span);
        heights[index] = .12;
        var buffer = new BeltPath2D.SagBuffer();
        var sagged = base.withSag(down, heights, buffer);
        assertTrue(heights[index] > .048 && heights[index] <= .0495 + 1e-9);
        assertTrue(sagged.length() > base.length());
        double start = sagged.distanceAt(span.start());
        double end = sagged.distanceAt(span.end());
        Vec2 midpoint = sagged.sampleAt(start + forwardArcDiff(start, end, sagged.length()) / 2).point();
        assertTrue(midpoint.distance(wheels.get(1).center()) >= .2205 - 1e-9);

        heights[index] = .12;
        assertEquals(base, base.withSag(span.direction(), heights, buffer));
        heights[index] = .12;
        assertEquals(base, base.withSag(Vec2.ZERO, heights, buffer));
        var hull = BeltPath2D.convexFallback(wheels);
        assertTrue(hull.segments().isEmpty());
        assertEquals(hull, hull.withSag(down, heights, buffer));
    }

    @Test
    void sagRejectsCrossingTheOppositeSpan() {
        var base = BeltPath2D.build(List.of(new Circle2D(0, 0, .03), new Circle2D(3, 0, .03)));
        double[] heights = base.segments().stream()
                .mapToDouble(span -> span.isStraight() && span.start().y() > 0 ? .12 : 0).toArray();
        assertEquals(base, base.withSag(new Vec2(0, -1), heights, new BeltPath2D.SagBuffer()));
        for (double height : heights) assertEquals(0, height);
    }

    private static final double EPS = 1e-9;
    private static final double PI = Math.PI;

    private static List<Circle2D> track(double road2Y) {
        return List.of(
                new Circle2D(-2.0, 1.0, 0.40),   // 0 sprocket
                new Circle2D(-1.5, -0.6, 0.35),  // 1 road1
                new Circle2D(0.0, road2Y, 0.35), // 2 road2
                new Circle2D(1.5, -0.6, 0.35),   // 3 road3
                new Circle2D(2.0, 1.0, 0.40)     // 4 idler
        );
    }

    private static List<Circle2D> square() {
        return List.of(
                new Circle2D(0, 0, 0.2),
                new Circle2D(2, 0, 0.2),
                new Circle2D(2, 2, 0.2),
                new Circle2D(0, 2, 0.2)
        );
    }

    private static BeltPath2D.PointContact pointContact(BeltPath2D path, int wheelIndex) {
        return path.pointContacts().stream()
                .filter(contact -> contact.wheelIndex() == wheelIndex)
                .findFirst()
                .orElse(null);
    }

    private static BeltPath2D.ArcContact arcContact(BeltPath2D path, int wheelIndex) {
        return path.arcs().stream()
                .filter(arc -> arc.wheelIndex() == wheelIndex)
                .findFirst()
                .orElse(null);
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

    private static double boundaryArcAt(BeltPath2D path, Vec2 point) {
        double bestDistance = Double.POSITIVE_INFINITY;
        double bestArc = 0;
        for (BeltPath2D.Edge edge : path.edges()) {
            double distance = distancePointSegment(point, edge.start(), edge.end());
            if (distance < bestDistance) {
                bestDistance = distance;
                Vec2 ab = edge.end().sub(edge.start());
                double t = Math.max(0, Math.min(1,
                        point.sub(edge.start()).dot(ab) / ab.lengthSquared()));
                bestArc = edge.startDistance() + t * edge.length();
            }
        }
        return bestArc;
    }

    private static double forwardArcDiff(double a, double b, double length) {
        double diff = (b - a) % length;
        if (diff < 0) {
            diff += length;
        }
        return diff;
    }

    private static double normalizeAngle(double angle) {
        while (angle > PI) {
            angle -= 2 * PI;
        }
        while (angle < -PI) {
            angle += 2 * PI;
        }
        return angle;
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

    private static boolean polygonContains(List<Vec2> points, Vec2 point) {
        boolean inside = false;
        for (int i = 0, j = points.size() - 1; i < points.size(); j = i++) {
            Vec2 a = points.get(i);
            Vec2 b = points.get(j);
            if (((a.y() > point.y()) != (b.y() > point.y()))
                    && (point.x() < (b.x() - a.x()) * (point.y() - a.y())
                    / (b.y() - a.y()) + a.x())) {
                inside = !inside;
            }
        }
        return inside;
    }

    private static double minDistanceToWheel(BeltPath2D path, Circle2D circle) {
        double best = Double.POSITIVE_INFINITY;
        for (Vec2 point : path.points()) {
            best = Math.min(best, point.distance(circle.center()));
        }
        return best;
    }

    @Test
    void squareHasFourQuarterArcs() {
        BeltPath2D path = BeltPath2D.build(square());

        assertTrue(path.isConvex());
        assertTrue(path.pointContacts().isEmpty());
        assertEquals(4, path.arcs().size());
        for (BeltPath2D.ArcContact arc : path.arcs()) {
            assertEquals(PI / 2, Math.abs(arc.sweep()), 1e-5);
            assertEquals(0.2 * PI / 2, arc.contactLength(), 1e-5);
        }
        assertEquals(8 + 2 * PI * 0.2, path.length(), 0.005);
        assertTrue(path.signedArea() > 0);
    }

    @Test
    void flatTrackUsesPointContactForStraightMiddleWheelAndMatchesConvexHull() {
        List<Circle2D> circles = track(-0.6);
        BeltPath2D path = BeltPath2D.build(circles);

        assertTrue(path.isConvex());
        assertEquals(1, path.pointContacts().size());
        BeltPath2D.PointContact contact = pointContact(path, 2);
        assertNotNull(contact);
        assertEquals(0.0, contact.point().x(), 1e-7);
        assertEquals(-0.95, contact.point().y(), 1e-7);
        assertEquals(null, arcContact(path, 2));

        double hull = ConvexHull2D.convexPerimeter(circles, 64);
        assertEquals(12.7396, hull, 0.01);
        assertEquals(hull, path.length(), 0.01);
        assertEquals(64, path.linkCount(0.2));
    }

    @Test
    void linkCountRoundsToWholePeriods() {
        BeltPath2D path = BeltPath2D.build(track(-0.6));
        int single = path.linkCount(0.2);

        // K = 1 与旧公式逐字一致
        assertEquals(single, path.linkCount(0.2, 1));
        assertEquals(single, path.linkCount(0.2, 0));

        for (int period : new int[]{2, 3, 4}) {
            int count = path.linkCount(0.2, period);
            assertEquals(0, count % period, "K=" + period + " 时 N 必须是 K 的整数倍");
            assertTrue(count >= period, "N 至少要能摆满一个重复单元：K=" + period);
            // 单元数按单元长度取整，节数与单节型号的差不超过半个单元
            assertTrue(Math.abs(count - single) <= period / 2.0 + 1.0,
                    "K=" + period + " 时节数偏离由单元长度决定：" + count + " vs " + single);
        }

        // 路径比一个单元还短时至少摆满一个单元
        assertEquals(3, path.linkCount(path.length() / 2.0, 3));
    }

    @Test
    void raisedTwoCentimetersIsNonConvexWithSinglePointContact() {
        List<Circle2D> circles = track(-0.58);
        BeltPath2D path = BeltPath2D.build(circles);
        double hull = ConvexHull2D.convexPerimeter(circles, 64);

        assertFalse(path.isConvex());
        BeltPath2D.PointContact contact = pointContact(path, 2);
        assertNotNull(contact);
        assertEquals(0.0, contact.point().x(), 1e-7);
        assertEquals(-0.93, contact.point().y(), 1e-7);
        assertEquals(null, arcContact(path, 2));
        assertTrue(path.length() > hull);
        assertTrue(path.length() - hull < 0.01);
        assertTrue(minDistanceToWheel(path, circles.get(2)) <= 0.35 + 1e-6);
        assertTrue(minDistanceToWheel(path, circles.get(2)) >= 0.35 - 1e-6);
        assertTrue(minWheelClearance(path, circles) >= -1e-4);
        assertFalse(selfIntersects(path.points()));
    }

    @Test
    void raisedThirtyCentimetersKeepsTheWheelInsteadOfBridgingIt() {
        List<Circle2D> circles = track(-0.30);
        BeltPath2D path = BeltPath2D.build(circles);
        double hullLength = ConvexHull2D.convexPerimeter(circles, 64);
        List<Vec2> hullPoints = ConvexHull2D.hullOfCircles(circles, 64);

        assertFalse(path.isConvex());
        BeltPath2D.PointContact contact = pointContact(path, 2);
        assertNotNull(contact);
        assertEquals(0.0, contact.point().x(), 1e-7);
        assertEquals(-0.65, contact.point().y(), 1e-7);
        assertTrue(path.length() > hullLength + 0.05);
        assertTrue(path.length() - hullLength < 0.1);
        assertTrue(minDistanceToWheel(path, circles.get(2)) <= 0.35 + 1e-6);
        assertTrue(minDistanceToWheel(path, circles.get(2)) >= 0.35 - 1e-6);
        assertTrue(minWheelClearance(path, circles) >= -1e-4);
        assertFalse(selfIntersects(path.points()));

        // 凸包从下面跨过去；非凸包络在凹口处是空的。
        assertTrue(polygonContains(hullPoints, new Vec2(0, -0.8)));
        assertFalse(path.containsPoint(new Vec2(0, -0.8)));
    }

    @Test
    void liftedMiddleWheelBetweenGroundWheelsGetsConcavePointContact() {
        List<Circle2D> circles = List.of(
                new Circle2D(-1.0, 0.0, 0.4),  // 0 主动轮，接地
                new Circle2D(0.0, 0.2, 0.4),   // 1 顶起，夹在两接地轮之间
                new Circle2D(1.0, 0.0, 0.4)    // 2 接地
        );
        BeltPath2D path = BeltPath2D.build(circles);

        assertFalse(path.isConvex());
        assertFalse(path.reversedFromInput());
        BeltPath2D.PointContact contact = pointContact(path, 1);
        assertNotNull(contact);
        assertEquals(0.0, contact.point().x(), 1e-7);
        assertEquals(-0.2, contact.point().y(), 1e-7);
        // 同一轮高过回程边，因此还会在上行程以圆弧出现一次。
        assertNotNull(arcContact(path, 1));
        assertNotNull(arcContact(path, 0));
        assertNotNull(arcContact(path, 2));
        assertTrue(minWheelClearance(path, circles) >= -1e-4);
        assertFalse(selfIntersects(path.points()));
    }

    @Test
    void liftedWheelGetsASecondContactOnTheReturnRun() {
        // 三个等半径轮：中间轮抬起 0.2 m 后顶部高过 B->A 闭合边。
        // 下行程仍在轮底点接触；回程在轮顶再加一段圆弧，同一轮出现两次。
        List<Circle2D> circles = List.of(
                new Circle2D(-1.0, 0.0, 0.4),
                new Circle2D(0.0, 0.2, 0.4),
                new Circle2D(1.0, 0.0, 0.4)
        );
        BeltPath2D path = BeltPath2D.build(circles);

        assertEquals(4, path.vertices().size());
        assertEquals(1, path.pointContacts().size());
        assertEquals(3, path.arcs().size());
        assertEquals(1, pointContact(path, 1).wheelIndex());
        assertEquals(1, arcContact(path, 1).wheelIndex());
        assertTrue(path.sampleAt(path.length() * 0.37).point().isFinite());
        assertTrue(minWheelClearance(path, circles) >= -1e-4);
        assertFalse(selfIntersects(path.points()));
    }

    @Test
    void degenerateEndCapStaysConvexAcrossPoseJitter() {
        // 前三个轮心严格共线、第四个把平面撑开：端帽处轮心折线回折，转角是 ±π。
        // 这是“几个不可动轮在悬挂压到极限时落到一条直线上”的形态。转角符号只由
        // 共线的哪一侧决定，微小位姿噪声会翻掉它；带路必须始终绕过该轮并包住所有轮心。
        for (double idlerY : new double[]{-0.15, -0.05, 0.05, 0.15}) {
            List<Circle2D> circles = List.of(
                    new Circle2D(0.0, 0.0, 0.4),    // 0 主动轮
                    new Circle2D(-1.45, 0.0, 0.4),  // 1 左端帽，内部下标
                    new Circle2D(4.55, 0.0, 0.4),   // 2 回程轮
                    new Circle2D(6.55, idlerY, 0.4) // 3 最后一个成员
            );
            BeltPath2D path = BeltPath2D.build(circles);

            BeltPath2D.Vertex endCap = path.vertices().get(1);
            assertEquals(1, endCap.wheelIndex());
            assertEquals(BeltPath2D.VertexType.CONVEX, endCap.type(),
                    "end cap flipped at idlerY=" + idlerY);
            assertTrue(Math.abs(endCap.turn()) > Math.PI * 0.75,
                    "end cap turn should be near pi at idlerY=" + idlerY);
            assertNotNull(arcContact(path, 1), "end cap lost its arc at idlerY=" + idlerY);
            for (Circle2D circle : circles) {
                assertTrue(path.containsPoint(circle.center()),
                        "wheel center left outside the loop at idlerY=" + idlerY);
            }
            assertFalse(selfIntersects(path.points()));
        }
    }

    @Test
    void triangularThreeWheelsKeepTheGroundRunDirect() {
        List<Circle2D> circles = List.of(
                new Circle2D(0.0, 1.0, 0.4),   // 0 主动轮，三角顶点
                new Circle2D(-1.0, 0.0, 0.4),  // 1 接地
                new Circle2D(1.0, 0.0, 0.4)    // 2 接地
        );
        BeltPath2D path = BeltPath2D.build(circles);

        assertTrue(path.isConvex());
        assertTrue(path.pointContacts().isEmpty());
        assertEquals(3, path.arcs().size());
        assertNull(pointContact(path, 0));
        assertNull(pointContact(path, 1));
        assertNull(pointContact(path, 2));
        assertTrue(minWheelClearance(path, circles) >= -1e-4);
        assertFalse(selfIntersects(path.points()));
    }

    @Test
    void sameCentersWithDifferentAnchoredOrderGiveDifferentPaths() {
        Circle2D left = new Circle2D(-1.0, 0.0, 0.4);
        Circle2D middle = new Circle2D(0.0, 0.2, 0.4);
        Circle2D right = new Circle2D(1.0, 0.0, 0.4);

        BeltPath2D lifted = BeltPath2D.build(List.of(left, middle, right));
        BeltPath2D triangle = BeltPath2D.build(List.of(left, right, middle));

        assertFalse(lifted.isConvex());
        assertTrue(triangle.isConvex());
        assertNotNull(pointContact(lifted, 1));
        assertNotNull(arcContact(lifted, 1));
        assertNull(pointContact(triangle, 1));
        assertNotNull(arcContact(triangle, 1));
        assertNotEquals(lifted.length(), triangle.length(), 1e-6);
        assertNotEquals(lifted.signedArea(), triangle.signedArea(), 1e-6);
    }

    @Test
    void loweredThirtyCentimetersUsesArcContact() {
        List<Circle2D> circles = track(-0.90);
        BeltPath2D path = BeltPath2D.build(circles);

        assertTrue(path.isConvex());
        assertTrue(path.pointContacts().isEmpty());
        BeltPath2D.ArcContact arc = arcContact(path, 2);
        assertNotNull(arc);
        assertEquals(22.62, Math.toDegrees(arc.sweep()), 0.02);
        assertEquals(0.1382, arc.contactLength(), 0.001);
        assertEquals(12.8000, path.length(), 0.005);
    }

    @Test
    void reversedInputKeepsLengthAndFollowsInputDirection() {
        List<Circle2D> clockwise = new ArrayList<>(track(-0.30));
        Collections.reverse(clockwise);

        BeltPath2D ccw = BeltPath2D.build(track(-0.30));
        BeltPath2D path = BeltPath2D.build(clockwise);

        // 3 个及以上不反转输入：输出方向跟随锚定顺序，反向输入得到顺时针带路。
        assertFalse(ccw.reversedFromInput());
        assertFalse(path.reversedFromInput());
        assertEquals(ccw.length(), path.length(), 1e-6);
        assertTrue(ccw.signedArea() > 0);
        assertTrue(path.signedArea() < 0);
        assertEquals(ccw.linkCount(0.2), path.linkCount(0.2));
    }

    @Test
    void arcSweepEndsAtItsGeometricEndpoint() {
        BeltPath2D path = BeltPath2D.build(track(-0.30));
        for (BeltPath2D.ArcContact arc : path.arcs()) {
            Circle2D circle = path.inputCircles().get(arc.wheelIndex());
            Vec2 end = arc.contactPoints().get(arc.contactPoints().size() - 1);
            double endAngle = Math.atan2(end.y() - circle.y(), end.x() - circle.x());
            double delta = normalizeAngle(endAngle - (arc.startAngle() + arc.sweep()));
            assertEquals(0.0, delta, 1e-6,
                    "arc sweep does not land on its endpoint for wheel " + arc.wheelIndex());
        }
    }

    @Test
    void sampleAtIsArcLengthParameterized() {
        BeltPath2D path = BeltPath2D.build(track(-0.30));
        double length = path.length();
        int count = path.linkCount(0.2);

        assertEquals(0.0, path.sampleAt(0).point().distance(path.sampleAt(length).point()), 1e-7);
        double maxSpacingError = 0;
        for (int i = 0; i < count; i++) {
            Vec2 a = path.sampleAt(i * length / count).point();
            Vec2 b = path.sampleAt((i + 1) * length / count).point();
            double arcA = boundaryArcAt(path, a);
            double arcB = boundaryArcAt(path, b);
            maxSpacingError = Math.max(maxSpacingError,
                    Math.abs(forwardArcDiff(arcA, arcB, length) - length / count));
        }
        assertEquals(0.0, maxSpacingError, 1e-6);

        for (int i = 0; i < 64; i++) {
            BeltPath2D.Sample sample = path.sampleAt((i + 0.37) * length / 64);
            assertEquals(1.0, sample.tangent().length(), 1e-9);
            assertEquals(1.0, sample.normal().length(), 1e-9);
            assertEquals(0.0, sample.tangent().dot(sample.normal()), 1e-9);
            assertEquals(0.0, path.distanceToBoundary(sample.point()), 1e-6);
        }
    }

    @Test
    void pathsDoNotCutWheelsOrSelfIntersect() {
        for (double road2Y : new double[]{-0.6, -0.58, -0.30, -0.90}) {
            List<Circle2D> circles = track(road2Y);
            BeltPath2D path = BeltPath2D.build(circles);
            assertTrue(minWheelClearance(path, circles) >= -1e-4,
                    "path cuts a wheel at road2Y=" + road2Y);
            assertFalse(selfIntersects(path.points()),
                    "path self-intersects at road2Y=" + road2Y);
        }
    }

    @Test
    void invalidInputsThrow() {
        assertThrows(IllegalArgumentException.class,
                () -> BeltPath2D.build(List.of(new Circle2D(0, 0, 1))));
        assertThrows(IllegalArgumentException.class,
                () -> BeltPath2D.build(List.of(
                        new Circle2D(0, 0, 1),
                        new Circle2D(1, 0, 1),
                        new Circle2D(2, 0, 1)
                )));
        assertThrows(IllegalArgumentException.class,
                () -> BeltPath2D.build(List.of(
                        new Circle2D(0, 0, 1),
                        new Circle2D(1, 0, 0),
                        new Circle2D(0, 1, 1)
                )));
    }

    @Test
    void twoEqualWheelsFormAStadium() {
        List<Circle2D> circles = List.of(
                new Circle2D(-1.5, 0, 1),
                new Circle2D(1.5, 0, 1)
        );
        BeltPath2D path = BeltPath2D.build(circles);

        assertTrue(path.isConvex());
        assertTrue(path.pointContacts().isEmpty());
        assertEquals(2, path.arcs().size());
        for (BeltPath2D.ArcContact arc : path.arcs()) {
            assertEquals(PI, arc.sweep(), 1e-6);
            assertEquals(PI, arc.contactLength(), 1e-6);
        }
        assertEquals(2 * PI + 6, path.length(), 0.005);
        assertEquals(ConvexHull2D.convexPerimeter(circles, 2048), path.length(), 0.005);
    }

    @Test
    void twoUnequalWheelsUseExternalTangents() {
        List<Circle2D> circles = List.of(
                new Circle2D(-2, 0, 2),
                new Circle2D(2, 0, 1)
        );
        BeltPath2D path = BeltPath2D.build(circles);

        double expected = twoCirclePerimeter(2, 1, 4);
        assertTrue(path.isConvex());
        assertEquals(2, path.arcs().size());
        assertEquals(expected, path.length(), 0.005);
        assertEquals(ConvexHull2D.convexPerimeter(circles, 2048), path.length(), 0.01);
    }

    @Test
    void twoContainedWheelsFallBackToOuterCircle() {
        List<Circle2D> circles = List.of(
                new Circle2D(0, 0, 3),
                new Circle2D(0.5, 0, 1)
        );
        BeltPath2D path = BeltPath2D.build(circles);

        assertTrue(path.isConvex());
        assertEquals(1, path.arcs().size());
        assertEquals(2 * PI * 3, path.length(), 0.01);
        assertEquals(PI * 9, Math.abs(path.signedArea()), 0.1);
    }

    @Test
    void twoWheelClockwiseInputKeepsLengthAndNormalizes() {
        List<Circle2D> forward = List.of(
                new Circle2D(-2, 0, 2),
                new Circle2D(2, 0, 1)
        );
        List<Circle2D> backward = List.of(forward.get(1), forward.get(0));

        BeltPath2D a = BeltPath2D.build(forward);
        BeltPath2D b = BeltPath2D.build(backward);

        assertFalse(a.reversedFromInput());
        assertTrue(b.reversedFromInput());
        assertEquals(a.length(), b.length(), 1e-9);
    }

    @Test
    void convexFallbackHandlesThreeCollinearWheels() {
        List<Circle2D> circles = List.of(
                new Circle2D(0, 0, 0.4),
                new Circle2D(1.2, 0, 0.4),
                new Circle2D(2.4, 0, 0.4)
        );

        BeltPath2D path = BeltPath2D.convexFallback(circles);

        assertEquals(0, path.arcs().size());
        assertEquals(0, path.pointContacts().size());
        assertTrue(path.isConvex());
        assertEquals(ConvexHull2D.convexPerimeter(circles, 128), path.length(), 0.01);
        assertTrue(path.sampleAt(0).point().isFinite());
        assertTrue(path.sampleAt(path.length() * 0.37).point().isFinite());
        assertTrue(path.linkCount(0.2) > 0);
    }

    private static double twoCirclePerimeter(double r1, double r2, double distance) {
        double dr = r1 - r2;
        double phi = Math.acos(dr / distance);
        return 2 * Math.sqrt(distance * distance - dr * dr)
                + r1 * (2 * PI - 2 * phi)
                + r2 * (2 * phi);
    }

    private static List<Circle2D> row(double... heights) {
        List<Circle2D> circles = new ArrayList<>();
        for (int i = 0; i < heights.length; i++) circles.add(new Circle2D(i, heights[i], 0.4));
        return circles;
    }

    private static void assertValidLoop(BeltPath2D path) {
        assertFalse(selfIntersects(path.points()), "belt crosses itself");
        assertTrue(minWheelClearance(path, path.inputCircles()) >= -1e-4, "belt cuts a wheel");
        for (Circle2D circle : path.inputCircles()) {
            assertTrue(path.containsPoint(circle.center()), "wheel center is outside the belt: " + circle);
        }
        double sign = Math.signum(path.signedArea());
        for (BeltPath2D.ArcContact arc : path.arcs()) {
            assertTrue(sign * arc.sweep() >= 0, "arc reverses the belt direction");
        }
    }

    @Test
    void collinearWheelsHaveAnOrderedPathWithMiddlePointContacts() {
        BeltPath2D path = BeltPath2D.build(row(0, 0, 0, 0, 0));
        assertValidLoop(path);
        assertEquals(2, path.arcs().size());
        assertEquals(3, path.pointContacts().size());
        assertEquals(8 + 2 * PI * .4, path.length(), 0.001);
    }

    @Test
    void raisedMiddleOfFiveKeepsBothContactsAndShortShoulderArcs() {
        BeltPath2D path = BeltPath2D.build(row(0, 0, .2, 0, 0));
        assertValidLoop(path);
        assertNotNull(pointContact(path, 2));
        assertNotNull(arcContact(path, 2));
        assertTrue(Math.abs(arcContact(path, 1).sweep()) < PI / 4);
        assertTrue(Math.abs(arcContact(path, 3).sweep()) < PI / 4);
        assertTrue(path.length() < 11);
    }

    @Test
    void multipleRaisedWheelsSupportTheReturnRun() {
        for (List<Circle2D> circles : List.of(row(0, .2, 0, .2, 0), row(0, .2, .2, 0, 0))) {
            BeltPath2D path = BeltPath2D.build(circles);
            assertValidLoop(path);
            for (int i = 1; i < circles.size() - 1; i++) {
                if (circles.get(i).y() > 0) {
                    assertNotNull(pointContact(path, i));
                    Circle2D wheel = circles.get(i);
                    assertTrue(path.points().stream().anyMatch(p -> Math.abs(p.distance(wheel.center()) - .4) < 1e-6
                            && p.y() >= wheel.y()));
                }
            }
        }
    }

    @Test
    void anUpperSpanBetweenTwoMembersAlsoRoutesAroundRoadWheels() {
        List<Circle2D> circles = List.of(new Circle2D(-3, 0, .4),
                new Circle2D(-1, .8, .4), new Circle2D(1, .8, .4),
                new Circle2D(3, 0, .4), new Circle2D(0, .3, .2));
        BeltPath2D path = BeltPath2D.build(circles, EPS, false);
        assertValidLoop(path);
        assertNotNull(pointContact(path, 1));
        assertNotNull(pointContact(path, 2));
        assertNotNull(arcContact(path, 1));
        assertNotNull(arcContact(path, 2));
    }

    @Test
    void largerRadiusDeterminesWrappingEvenWhenItsCenterIsRaised() {
        List<Circle2D> circles = List.of(new Circle2D(-1, 0, .3),
                new Circle2D(0, .1, .6), new Circle2D(1, 0, .3));
        BeltPath2D path = BeltPath2D.build(circles);
        assertValidLoop(path);
        assertNull(pointContact(path, 1));
        assertTrue(path.arcs().stream().filter(a -> a.wheelIndex() == 1).count() >= 2);
    }

    @Test
    void wheelsCompletelyBeyondTheOldReturnLineStayEnclosed() {
        for (double height : new double[]{.001, .02, .2, .6, .8, 1, 2, 3, 10}) {
            BeltPath2D path = BeltPath2D.build(row(0, 0, height, 0, 0), EPS, false);
            assertValidLoop(path);
            assertNotNull(pointContact(path, 2));
            assertNotNull(arcContact(path, 2));
        }
    }

    @Test
    void zeroSignedCenterAreaDoesNotMeanCollinear() {
        BeltPath2D path = BeltPath2D.build(row(0, .2, 0, -.2, 0), EPS, false);
        assertValidLoop(path);
        assertNotNull(pointContact(path, 1));
        assertNotNull(arcContact(path, 3));
    }

    @Test
    void savedTraversalIsInvariantUnderPlaneRotationAndReflection() {
        List<Circle2D> input = row(0, 0, .2, 0, 0);
        BeltPath2D baseline = BeltPath2D.build(input, EPS, false);
        for (int degrees = 0; degrees < 360; degrees += 15) {
            double angle = Math.toRadians(degrees);
            List<Circle2D> rotated = input.stream().map(c -> {
                Vec2 center = c.center().rotate(angle).add(new Vec2(17, -31));
                return new Circle2D(center.x(), center.y(), c.radius());
            }).toList();
            BeltPath2D path = BeltPath2D.build(rotated, EPS, false);
            assertValidLoop(path);
            assertEquals(baseline.length(), path.length(), 1e-5);
            assertNotNull(pointContact(path, 2));
            assertNotNull(arcContact(path, 2));
        }
        List<Circle2D> swapped = input.stream().map(c -> new Circle2D(c.y(), c.x(), c.radius())).toList();
        BeltPath2D reflected = BeltPath2D.build(swapped, EPS, true);
        assertValidLoop(reflected);
        assertEquals(baseline.length(), reflected.length(), 1e-5);
        assertNotNull(pointContact(reflected, 2));
        assertNotNull(arcContact(reflected, 2));
    }

    @Test
    void varyingRoadWheelRadiiAndHeightsKeepAValidOrderedLoop() {
        Random random = new Random(0xB317);
        for (int sample = 0; sample < 60; sample++) {
            List<Circle2D> circles = new ArrayList<>();
            for (int i = 0; i < 7; i++) {
                circles.add(new Circle2D(i * 1.2, i == 0 || i == 6 ? 0 : random.nextDouble() * .6 - .2,
                        .25 + random.nextDouble() * .2));
            }
            assertValidLoop(BeltPath2D.build(circles, EPS, false));
        }
    }

    @Test
    void convexHullBaselineMatchesAnalyticCases() {
        List<Circle2D> one = List.of(new Circle2D(0, 0, 1));
        assertEquals(2 * PI, ConvexHull2D.convexPerimeter(one, 2048), 0.001);

        List<Circle2D> stadium = List.of(
                new Circle2D(-1.5, 0, 1),
                new Circle2D(1.5, 0, 1)
        );
        assertEquals(2 * PI + 2 * 3, ConvexHull2D.convexPerimeter(stadium, 2048), 0.01);

        List<Vec2> collinear = ConvexHull2D.hull(Arrays.asList(
                new Vec2(0, 0), new Vec2(1, 0), new Vec2(2, 0)
        ));
        assertEquals(2, collinear.size());
        assertEquals(4.0, ConvexHull2D.perimeter(collinear), 1e-9);
    }

    @Test
    void convexHullMergesNearDuplicatesAndHandlesZeroRadiusCircles() {
        List<Vec2> nearDuplicates = ConvexHull2D.hull(List.of(
                new Vec2(0, 0), new Vec2(5e-13, -5e-13), new Vec2(2, 0), new Vec2(2, 2)));
        assertEquals(List.of(new Vec2(0, 0), new Vec2(2, 0), new Vec2(2, 2)), nearDuplicates);

        List<Circle2D> circles = List.of(new Circle2D(1, 2, 0), new Circle2D(0, 0, .5));
        List<Vec2> samples = ConvexHull2D.sampleCircles(circles, 4);
        assertEquals(5, samples.size());
        assertEquals(new Vec2(1, 2), samples.get(0));

        List<Vec2> hull = ConvexHull2D.hullOfCircles(circles, 16);
        assertTrue(hull.contains(new Vec2(1, 2)));
    }

    @Test
    void limitSagReturnsZeroForArcSegmentsAndInvalidInputs() {
        BeltPath2D base = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)), EPS, false);
        BeltPath2D.Segment upper = base.segments().stream()
                .filter(s -> s.isStraight() && s.start().y() > 0).findFirst().orElseThrow();
        BeltPath2D.Segment arc = base.segments().stream()
                .filter(s -> !s.isStraight()).findFirst().orElseThrow();

        assertEquals(0.0, base.limitSag(arc, new Vec2(0, -1), .12), 0.0);
        assertEquals(0.0, base.limitSag(upper, Vec2.ZERO, .12), 0.0);
        assertEquals(0.0, base.limitSag(upper, new Vec2(Double.NaN, -1), .12), 0.0);
        assertEquals(0.0, base.limitSag(upper, new Vec2(0, -1), Double.NaN), 0.0);
        assertEquals(0.0, base.limitSag(upper, new Vec2(0, -1), -0.1), 0.0);
    }

    @Test
    void adjacentCoincidentCentersThrowDegenerateLayoutException() {
        double tiny = 1e-7;
        List<Circle2D> coincident = List.of(
                new Circle2D(0, 0, tiny), new Circle2D(0, 0, tiny), new Circle2D(1, 0, tiny));
        assertFalse(BeltPath2D.hasOverlappingWheels(coincident));
        BeltPath2D.DegenerateLayoutException error = assertThrows(
                BeltPath2D.DegenerateLayoutException.class, () -> BeltPath2D.build(coincident, EPS, false));
        assertTrue(error instanceof IllegalArgumentException);
    }

    @Test
    void convexFallbackRecoversExposedWheelContactsAndSkipsNestedWheel() {
        BeltPath2D hull = BeltPath2D.convexFallback(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)));
        for (int wheel = 0; wheel < 2; wheel++) {
            BeltPath2D.ArcContact recovered = hull.wheelContact(wheel);
            assertNotNull(recovered);
            assertEquals(wheel, recovered.wheelIndex());
            assertEquals(PI, Math.abs(recovered.sweep()), 1e-9);
            assertEquals(.4 * PI, recovered.contactLength(), 1e-9);
        }

        BeltPath2D nested = BeltPath2D.convexFallback(
                List.of(new Circle2D(0, 0, 1), new Circle2D(0, 0, .2), new Circle2D(3, 0, .5)));
        assertNotNull(nested.wheelContact(0));
        assertNull(nested.wheelContact(1));
        assertNotNull(nested.wheelContact(2));
    }

    @Test
    void sagBufferGrowsForLargerPathAndReusesCleanlyWhenShrinkingBack() {
        BeltPath2D base = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)), EPS, false);
        BeltPath2D.SagBuffer buffer = new BeltPath2D.SagBuffer();
        Vec2 down = new Vec2(0, -1);

        double[] smallHeights = base.segments().stream()
                .mapToDouble(s -> s.isStraight() && s.start().y() > 0 ? .05 : 0).toArray();
        BeltPath2D small = base.withSag(down, smallHeights, buffer);
        assertNotSame(base, small);
        int smallPointCount = small.points().size();

        Random random = new Random(0xB317);
        List<Circle2D> wideWheels = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            wideWheels.add(new Circle2D(i * 1.2,
                    i == 0 || i == 11 ? 0 : random.nextDouble() * .6 - .2,
                    .25 + random.nextDouble() * .2));
        }
        BeltPath2D bigBase = BeltPath2D.build(wideWheels, EPS, false);
        double[] bigHeights = bigBase.segments().stream()
                .mapToDouble(s -> s.isStraight() && s.direction().y() >= 0 ? .1 : 0).toArray();
        BeltPath2D big = bigBase.withSag(down, bigHeights, buffer);
        assertNotSame(bigBase, big);
        assertTrue(big.points().size() > smallPointCount);

        double[] shrinkHeights = base.segments().stream()
                .mapToDouble(s -> s.isStraight() && s.start().y() > 0 ? .03 : 0).toArray();
        BeltPath2D smallAgain = base.withSag(down, shrinkHeights, buffer);
        assertNotSame(base, smallAgain);
        assertEquals(smallPointCount, smallAgain.points().size());
        double mid = smallAgain.length() * .5;
        assertEquals(mid, smallAgain.distanceAt(smallAgain.sampleAt(mid).point()), 1e-8);
    }
}
