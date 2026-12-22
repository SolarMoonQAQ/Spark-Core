package cn.solarmoon.spark_core.physics.geometry;

/**
 * 平面圆：轮心坐标加半径（不可变值对象）。
 *
 * <p>来源：Machine-Max {@code util/geometry} 包（基线提交 {@code e2efdfbd}）。本副本只改包名，
 * 算法、校验与公开 API 与原实现一致；MM 与 Spark-Core 共享 34 个原用例的 {@code BeltPath2DTest}
 * 作为行为契约（Spark-Core 的补充测试仅存在于本仓库），修改时请同步核对 MM 原副本。</p>
 *
 * <p>履带几何统一使用米。圆心必须为有限数，半径必须有限且 {@code >= 0}；这些约束由紧凑构造器
 * 立即校验，因此合法的 {@code Circle2D} 不会把 NaN/无穷大带进后续求解。半径为零的圆在凸包采样中
 * 只贡献圆心，而 {@link BeltPath2D#build} 会拒绝半径 {@code <= 1e-9} 的轮子。本记录不可变，
 * 可安全跨线程只读共享。</p>
 *
 * @param x      圆心横坐标（米）
 * @param y      圆心纵坐标（米）
 * @param radius 半径（米），必须有限且非负
 */
public record Circle2D(double x, double y, double radius) {
    /**
     * 校验圆心与半径。
     *
     * @param x      圆心横坐标（米），必须有限
     * @param y      圆心纵坐标（米），必须有限
     * @param radius 半径（米），必须有限且非负
     * @throws IllegalArgumentException 当圆心含 NaN/无穷大、半径非有限或半径为负时抛出
     */
    public Circle2D {
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
            throw new IllegalArgumentException("circle center must be finite");
        }
        if (!Double.isFinite(radius) || radius < 0) {
            throw new IllegalArgumentException("circle radius must be finite and >= 0");
        }
    }

    /**
     * 返回圆心坐标。
     *
     * @return 新的 {@link Vec2}，与记录分量一致
     */
    public Vec2 center() {
        return new Vec2(x, y);
    }

    /**
     * 取圆周上指定极角的点。
     *
     * @param radians 极角（弧度），从圆心指向 X 轴正方向起逆时针量取
     * @return 圆周上的点（米）；半径为零时返回圆心
     */
    public Vec2 pointAt(double radians) {
        return new Vec2(x + Math.cos(radians) * radius, y + Math.sin(radians) * radius);
    }
}
