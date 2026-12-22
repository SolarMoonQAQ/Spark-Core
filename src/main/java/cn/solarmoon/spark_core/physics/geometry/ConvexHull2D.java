package cn.solarmoon.spark_core.physics.geometry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 平面点集/圆组的二维凸包工具。
 *
 * <p>来源：Machine-Max {@code util/geometry} 包（基线提交 {@code e2efdfbd}）。本副本只改包名并保持
 * 算法、容差与公开 API 不变；MM 与 Spark-Core 共享 34 个原用例的 {@code BeltPath2DTest} 作为
 * 行为契约（Spark-Core 的补充测试仅存在于本仓库），修改时请同步核对 MM 原副本。</p>
 *
 * <p>用于履带包络的凸包基线、两轮退化布局的对照以及测试。输入点集是无序的；{@link #hull(List)}
 * 输出逆时针凸包，共线点被剔除。这里只提供凸包本身，<b>不会</b>被 {@link BeltPath2D#build} 自动
 * 回退调用：是否回退由适配层根据 {@link BeltPath2D#hasOverlappingWheels(List)} 或
 * {@link BeltPath2D.DegenerateLayoutException} 显式决定，以免抹掉非凸包络的抬轮凹口。</p>
 *
 * <p>纯 Java、无状态，所有方法可并发调用；输出列表若标注不可变则调用方不能修改。长度单位为米、
 * 角度为弧度；内部的绝对容差 {@code EPS = 1e-12} 与固定圆采样是对极小半径和近整数节数边界敏感的
 * 来源，适配层应自行限制轮半径下限。</p>
 */
public final class ConvexHull2D {
    private static final double EPS = 1e-12;

    private ConvexHull2D() {
    }

    private static final Comparator<Vec2> POINT_ORDER = Comparator
            .comparingDouble(Vec2::x)
            .thenComparingDouble(Vec2::y);

    /**
     * 三点定向叉积，等价于 {@code (a - o) × (b - o)}。
     *
     * @param o 起点/参考点，不能为 {@code null}
     * @param a 第一个点，不能为 {@code null}
     * @param b 第二个点，不能为 {@code null}
     * @return 正值表示 {@code o -> a -> b} 逆时针左转，负值表示右转，零表示共线
     */
    public static double cross(Vec2 o, Vec2 a, Vec2 b) {
        return (a.x() - o.x()) * (b.y() - o.y()) - (a.y() - o.y()) * (b.x() - o.x());
    }

    /**
     * 计算无序点集的二维凸包。
     *
     * <p>先按 X、再按 Y 排序，坐标差均在 {@code 1e-12} 内的点合并；再用单调链去除共线点。
     * 输入列表不会被修改，返回不可变列表；元素为 {@code null} 时由排序/遍历抛
     * {@link NullPointerException}。</p>
     *
     * @param points 无序点集，允许 {@code null} 或空列表
     * @return 逆时针排列的不可变凸包顶点列表；输入为空或 {@code null} 返回空列表，
     *         单点/两点去重后按原样返回
     * @throws IllegalArgumentException 当某个非空点含 NaN 或无穷大时抛出
     */
    public static List<Vec2> hull(List<Vec2> points) {
        if (points == null || points.isEmpty()) {
            return List.of();
        }
        List<Vec2> sorted = new ArrayList<>(points);
        sorted.sort(POINT_ORDER);

        List<Vec2> unique = new ArrayList<>(sorted.size());
        for (Vec2 point : sorted) {
            if (!point.isFinite()) {
                throw new IllegalArgumentException("point must be finite: " + point);
            }
            Vec2 last = unique.isEmpty() ? null : unique.get(unique.size() - 1);
            if (last == null || Math.abs(point.x() - last.x()) > EPS
                    || Math.abs(point.y() - last.y()) > EPS) {
                unique.add(point);
            }
        }
        if (unique.size() <= 1) {
            return List.copyOf(unique);
        }

        List<Vec2> lower = new ArrayList<>();
        for (Vec2 point : unique) {
            while (lower.size() >= 2
                    && cross(lower.get(lower.size() - 2), lower.get(lower.size() - 1), point) <= EPS) {
                lower.remove(lower.size() - 1);
            }
            lower.add(point);
        }

        List<Vec2> upper = new ArrayList<>();
        for (int i = unique.size() - 1; i >= 0; i--) {
            Vec2 point = unique.get(i);
            while (upper.size() >= 2
                    && cross(upper.get(upper.size() - 2), upper.get(upper.size() - 1), point) <= EPS) {
                upper.remove(upper.size() - 1);
            }
            upper.add(point);
        }

        lower.remove(lower.size() - 1);
        upper.remove(upper.size() - 1);
        lower.addAll(upper);
        return List.copyOf(lower);
    }

    /**
     * 按固定段数在圆边界上采样点。
     *
     * <p>每个圆从极角 0 开始按逆时针取 {@code segments} 个等角样点（不重复首点）；半径不超过
     * {@code 1e-12} 的圆只贡献圆心。采样点位于圆周上，用其凸包近似圆组外轮廓时结果是内接多边形，
     * 周长会略小于解析值，随 {@code segments} 增大而收敛。</p>
     *
     * @param circles  待采样的圆组，不能为 {@code null}，元素不能为 {@code null}；可为空列表
     * @param segments 每个非零半径圆的采样段数，必须 {@code >= 3}
     * @return 新建的可变点列表，按输入圆顺序依次追加；调用方拥有并可按需修改
     * @throws IllegalArgumentException 当 {@code segments < 3} 时抛出
     * @throws NullPointerException     当 {@code circles} 或其元素为 {@code null} 时抛出
     */
    public static List<Vec2> sampleCircles(List<Circle2D> circles, int segments) {
        if (segments < 3) {
            throw new IllegalArgumentException("segments must be >= 3");
        }
        List<Vec2> points = new ArrayList<>(circles.size() * segments);
        for (Circle2D circle : circles) {
            if (circle.radius() <= EPS) {
                points.add(circle.center());
                continue;
            }
            for (int i = 0; i < segments; i++) {
                points.add(circle.pointAt((Math.PI * 2.0 * i) / segments));
            }
        }
        return points;
    }

    /**
     * 圆组采样点的凸包。
     *
     * @param circles  圆组，不能为 {@code null}，元素不能为 {@code null}
     * @param segments 每个非零半径圆的采样段数，必须 {@code >= 3}
     * @return 逆时针不可变凸包列表；圆组为空时返回空列表
     * @throws IllegalArgumentException 当 {@code segments < 3} 时抛出
     * @throws NullPointerException     当 {@code circles} 或其元素为 {@code null} 时抛出
     * @see #sampleCircles(List, int)
     */
    public static List<Vec2> hullOfCircles(List<Circle2D> circles, int segments) {
        return hull(sampleCircles(circles, segments));
    }

    /**
     * 把点列当作闭合折线计算周长。
     *
     * <p>按给定顺序累加相邻点距离，并包含末点到首点的闭合边；不排序、不去重、不校验自交，
     * 因此点列应当是已排好序的边界（如 {@link #hull(List)} 的结果）。两个点时两条方向相反的同一条
     * 线段都会被计入。</p>
     *
     * @param points 闭合折线顶点；{@code null} 或少于 2 个点时返回 0
     * @return 周长（长度单位与坐标一致，履带几何为米）；坐标含 NaN 时结果按 IEEE 754 传播
     */
    public static double perimeter(List<Vec2> points) {
        if (points == null || points.size() < 2) {
            return 0;
        }
        double length = 0;
        for (int i = 0; i < points.size(); i++) {
            length += points.get(i).distance(points.get((i + 1) % points.size()));
        }
        return length;
    }

    /**
     * 圆组采样凸包的周长，用作履带包络长度的凸包基线。
     *
     * @param circles  圆组，不能为 {@code null}，元素不能为 {@code null}
     * @param segments 每个非零半径圆的采样段数，必须 {@code >= 3}
     * @return 内接凸包折线的周长（米）；圆组为空或凸包不足两点时为 0
     * @throws IllegalArgumentException 当 {@code segments < 3} 时抛出
     * @throws NullPointerException     当 {@code circles} 或其元素为 {@code null} 时抛出
     */
    public static double convexPerimeter(List<Circle2D> circles, int segments) {
        return perimeter(hullOfCircles(circles, segments));
    }
}
