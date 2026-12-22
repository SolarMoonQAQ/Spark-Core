package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 值类型与凸包工具的基础契约：{@link Vec2}、{@link Circle2D}、{@link ConvexHull2D}。
 *
 * <p>原 {@code BeltPath2DTest} 只覆盖凸包周长基线，本类补充记录类的不可变性/校验、除零容差、
 * 单位化退化、凸包返回列表的不可变性与输入不被修改、近重复点合并、非有限点/段数非法异常，
 * 以及 {@link ConvexHull2D#sampleCircles} 的缓冲所有权与零半径语义。</p>
 */
class GeometryValueTypesTest {
    private static void assertVec(Vec2 expected, Vec2 actual, double delta) {
        assertEquals(expected.x(), actual.x(), delta, "x");
        assertEquals(expected.y(), actual.y(), delta, "y");
    }

    @Test
    void vec2ArithmeticNormalisationAndDivisionContract() {
        assertEquals(new Vec2(3, 4), new Vec2(1, 2).add(new Vec2(2, 2)));
        assertEquals(new Vec2(-1, 1), new Vec2(1, 2).sub(new Vec2(2, 1)));
        assertEquals(new Vec2(-1, -2), new Vec2(1, 2).negate());
        assertEquals(new Vec2(2, 4), new Vec2(1, 2).mul(2));
        assertEquals(new Vec2(.5, 1), new Vec2(1, 2).div(2));
        assertEquals(11.0, new Vec2(1, 2).dot(new Vec2(3, 4)), 0.0);
        assertEquals(-2.0, new Vec2(1, 2).cross(new Vec2(3, 4)), 0.0);
        assertEquals(25.0, new Vec2(3, 4).lengthSquared(), 0.0);
        assertEquals(5.0, new Vec2(3, 4).length(), 0.0);
        assertEquals(5.0, new Vec2(3, 4).distance(Vec2.ZERO), 0.0);

        assertEquals(Vec2.ZERO, Vec2.ZERO);
        assertEquals(new Vec2(1, 0), Vec2.UNIT_X);
        assertEquals(new Vec2(0, 1), Vec2.UNIT_Y);

        assertThrows(ArithmeticException.class, () -> new Vec2(1, 2).div(0.0));
        assertThrows(ArithmeticException.class, () -> new Vec2(1, 2).div(-0.0));
        assertThrows(ArithmeticException.class, () -> Vec2.ZERO.div(1e-12), "|scalar| <= 1e-12 视为除零");
        assertThrows(ArithmeticException.class, () -> Vec2.UNIT_X.div(-1e-12));
        assertEquals(5e11, new Vec2(1, 0).div(2e-12).x(), 1e-3, "略大于 1e-12 的标量正常相除");

        assertSame(Vec2.ZERO, Vec2.ZERO.normalized(), "零向量单位化返回 ZERO 而不是抛异常");
        assertSame(Vec2.ZERO, new Vec2(1e-13, -1e-13).normalized(), "长度不超过 1e-12 视为零向量");
        assertVec(new Vec2(.6, .8), new Vec2(3, 4).normalized(), 1e-15);
        assertEquals(1.0, new Vec2(3, 4).normalized().length(), 1e-15);

        assertVec(new Vec2(0, 1), Vec2.UNIT_X.leftNormal(), 0.0);
        assertEquals(Double.doubleToRawLongBits(-0.0), Double.doubleToRawLongBits(Vec2.UNIT_X.leftNormal().x()),
                "leftNormal 的 x 分量沿用 -y，保留零的负号");
        assertEquals(new Vec2(0, -1), Vec2.UNIT_X.rightNormal(), "顺时针旋转 90°（逆时针闭环外法线）");
        assertVec(new Vec2(0, 1), Vec2.UNIT_X.rotate(Math.PI / 2), 1e-15);
        assertEquals(Math.PI / 2, new Vec2(0, 1).angle(), 0.0);
        assertEquals(Math.PI, new Vec2(-1, 0).angle(), 0.0);
        assertEquals(-Math.PI / 2, new Vec2(0, -1).angle(), 0.0);
        assertVec(new Vec2(2, 0), Vec2.fromAngle(0, 2), 1e-15);
        assertVec(new Vec2(0, 2), Vec2.fromAngle(Math.PI / 2, 2), 1e-15);
        assertVec(new Vec2(-2, 0), Vec2.fromAngle(Math.PI, 2), 1e-15);

        assertTrue(new Vec2(0, 0).isFinite());
        assertFalse(new Vec2(Double.NaN, 0).isFinite());
        assertFalse(new Vec2(0, Double.POSITIVE_INFINITY).isFinite());
        assertFalse(new Vec2(Double.NEGATIVE_INFINITY, 0).isFinite());
    }

    @Test
    void circle2DValidatesFiniteCenterAndNonNegativeRadius() {
        Circle2D zero = new Circle2D(1, 2, 0);
        assertEquals(new Vec2(1, 2), zero.center());
        assertEquals(new Vec2(1, 2), zero.pointAt(.7), "零半径圆周点即圆心");

        Circle2D circle = new Circle2D(1, 2, 3);
        assertEquals(1.0, circle.x(), 0.0);
        assertEquals(2.0, circle.y(), 0.0);
        assertEquals(3.0, circle.radius(), 0.0);
        assertVec(new Vec2(4, 2), circle.pointAt(0), 1e-15);
        assertVec(new Vec2(1, 5), circle.pointAt(Math.PI / 2), 1e-15);
        assertVec(new Vec2(-2, 2), circle.pointAt(Math.PI), 1e-15);

        assertThrows(IllegalArgumentException.class, () -> new Circle2D(Double.NaN, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, Double.NaN, 1));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(Double.POSITIVE_INFINITY, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, Double.NEGATIVE_INFINITY, 1));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, 0, -1));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, 0, -1e-12));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, 0, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new Circle2D(0, 0, Double.POSITIVE_INFINITY));
    }

    @Test
    void convexHullReturnsImmutableCcwHullAndDoesNotModifyInput() {
        List<Vec2> input = new ArrayList<>(List.of(
                new Vec2(0, 0), new Vec2(2, 0), new Vec2(2, 2), new Vec2(0, 2), new Vec2(1, 1)));
        List<Vec2> original = List.copyOf(input);
        List<Vec2> hull = ConvexHull2D.hull(input);

        assertEquals(original, input, "hull 不得修改调用方输入列表");
        assertEquals(4, hull.size(), "内部点与共线边点不进入凸包");
        for (int i = 0; i < hull.size(); i++) {
            assertTrue(ConvexHull2D.cross(hull.get(i), hull.get((i + 1) % hull.size()),
                    hull.get((i + 2) % hull.size())) > 0, "凸包应严格逆时针");
        }
        assertThrows(UnsupportedOperationException.class, () -> hull.add(Vec2.ZERO));
        assertEquals(List.of(), ConvexHull2D.hull(null));
        assertEquals(List.of(), ConvexHull2D.hull(List.of()));
        assertEquals(List.of(new Vec2(1, 2)), ConvexHull2D.hull(List.of(new Vec2(1, 2))));
        assertThrows(UnsupportedOperationException.class, () -> ConvexHull2D.hull(null).add(Vec2.ZERO));

        List<Vec2> nearDuplicates = ConvexHull2D.hull(List.of(
                new Vec2(0, 0), new Vec2(5e-13, -5e-13), new Vec2(2, 0), new Vec2(2, 2)));
        assertEquals(3, nearDuplicates.size(), "x、y 差均在 1e-12 内的近重复点合并");
        assertEquals(List.of(new Vec2(0, 0), new Vec2(2, 0), new Vec2(2, 2)), nearDuplicates);

        List<Vec2> collinear = ConvexHull2D.hull(List.of(new Vec2(2, 2), new Vec2(0, 0), new Vec2(1, 1)));
        assertEquals(List.of(new Vec2(0, 0), new Vec2(2, 2)), collinear, "共线点只保留两端");
        assertEquals(4 * Math.sqrt(2), ConvexHull2D.perimeter(collinear), 1e-12,
                "perimeter 把点列当闭合折线：两点时往返两条同长线段都计入");

        assertTrue(ConvexHull2D.cross(new Vec2(0, 0), new Vec2(1, 0), new Vec2(0, 1)) > 0);
        assertEquals(0.0, ConvexHull2D.cross(new Vec2(0, 0), new Vec2(1, 0), new Vec2(2, 0)), 0.0);

        assertThrows(IllegalArgumentException.class,
                () -> ConvexHull2D.hull(List.of(new Vec2(0, 0), new Vec2(Double.NaN, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> ConvexHull2D.hull(List.of(new Vec2(0, 0), new Vec2(0, Double.POSITIVE_INFINITY))));
        assertThrows(NullPointerException.class,
                () -> ConvexHull2D.hull(Arrays.asList(new Vec2(0, 0), null)));
    }

    @Test
    void circleSamplingOwnershipZeroRadiusAndPerimeterEdgeCases() {
        List<Circle2D> circles = List.of(new Circle2D(1, 2, 0), new Circle2D(0, 0, .5));
        assertThrows(IllegalArgumentException.class, () -> ConvexHull2D.sampleCircles(circles, 2));
        assertThrows(IllegalArgumentException.class, () -> ConvexHull2D.sampleCircles(circles, -1));
        assertThrows(IllegalArgumentException.class, () -> ConvexHull2D.hullOfCircles(circles, 2));
        assertThrows(IllegalArgumentException.class, () -> ConvexHull2D.convexPerimeter(circles, 2));

        List<Vec2> samples = ConvexHull2D.sampleCircles(circles, 4);
        assertEquals(5, samples.size(), "零半径圆只贡献圆心，非零圆贡献 segments 个逆时针样点");
        assertEquals(new Vec2(1, 2), samples.get(0));
        assertVec(new Vec2(.5, 0), samples.get(1), 1e-15);
        assertVec(new Vec2(0, .5), samples.get(2), 1e-15);
        assertVec(new Vec2(-.5, 0), samples.get(3), 1e-15);
        assertVec(new Vec2(0, -.5), samples.get(4), 1e-15);
        samples.add(new Vec2(9, 9));
        assertEquals(6, samples.size(), "sampleCircles 返回调用方拥有的可变新列表");

        List<Circle2D> mutableCircles = new ArrayList<>(circles);
        List<Vec2> hull = ConvexHull2D.hullOfCircles(mutableCircles, 16);
        assertEquals(circles, mutableCircles, "采样不得修改输入圆组");
        assertTrue(hull.size() >= 3);
        assertTrue(hull.contains(new Vec2(1, 2)), "远离圆心的零半径圆圆心应作为凸包顶点保留");
        assertThrows(UnsupportedOperationException.class, () -> hull.add(Vec2.ZERO));

        assertEquals(0.0, ConvexHull2D.perimeter(null), 0.0);
        assertEquals(0.0, ConvexHull2D.perimeter(List.of()), 0.0);
        assertEquals(0.0, ConvexHull2D.perimeter(List.of(Vec2.ZERO)), 0.0);
        assertEquals(4.0, ConvexHull2D.perimeter(List.of(new Vec2(0, 0), new Vec2(2, 0), new Vec2(2, 0))), 0.0,
                "perimeter 不去重零长边，闭合回程仍计入 2 m");
        assertEquals(0.0, ConvexHull2D.convexPerimeter(List.of(), 8), 0.0);

        List<Vec2> sampled = ConvexHull2D.sampleCircles(new ArrayList<>(), 8);
        assertTrue(sampled.isEmpty());
    }

    @Test
    void sampleRecordCarriesExternalMeshArcLengthsWithoutNormalizingThem() {
        BeltPath2D path = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)), 1e-9, false);
        double length = path.length();
        double pitch = .2;
        double start = length - .05;
        double meshArc = start + .75 * pitch;
        assertTrue(meshArc >= length, "构造的啮合样本累计弧长应跨过弧长零点");

        // 外部布局器（如后续 BeltLinkLayout）的啮合段不是基础边：edgeIndex=-1，弧长未按路径长度取模。
        BeltPath2D.Sample mesh = new BeltPath2D.Sample(
                path.sampleAt(start).point(), Vec2.UNIT_X, Vec2.UNIT_Y, -1, meshArc);
        assertEquals(-1, mesh.edgeIndex());
        assertEquals(meshArc, mesh.arcLength(), 0.0, "Sample 记录必须原样保留外部样本的未归一化弧长");
        assertTrue(mesh.arcLength() >= length);

        // 消费者若要与路径内弧长比较，需自行按 path.length() 回绕；BeltPath2D.sampleAt 也接受未回绕输入。
        double wrapped = mesh.arcLength() % length;
        assertEquals(meshArc - length, wrapped, 1e-12);
        assertEquals(path.sampleAt(wrapped).point(), path.sampleAt(mesh.arcLength()).point());
        assertTrue(path.sampleAt(mesh.arcLength()).arcLength() < length,
                "BeltPath2D.sampleAt 自身返回的 arcLength 仍是 [0, length) 内的路径值");
    }
}
