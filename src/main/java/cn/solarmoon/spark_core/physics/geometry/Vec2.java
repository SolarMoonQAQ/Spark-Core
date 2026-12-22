package cn.solarmoon.spark_core.physics.geometry;

/**
 * 纯二维双精度向量（不可变值对象）。
 *
 * <p>来源：Machine-Max {@code util/geometry} 包（基线提交 {@code e2efdfbd}）。本副本只改包名并保持
 * 算法、容差与公开 API 不变；MM 与 Spark-Core 共享 34 个原用例的 {@code BeltPath2DTest} 作为行为契约
 * （Spark-Core 的补充测试仅存在于本仓库），修改时请同步核对 MM 原副本、避免两份履带几何实现漂移。</p>
 *
 * <p>本包只做纯 Java 几何计算，不依赖 Minecraft、JME 或 JOML，服务端物理推导与客户端渲染可以共用。
 * 单位由调用方决定：履带几何统一使用米（长度）、弧度（角度）与平方米（面积）。坐标按数学惯例
 * Y 轴向上；正角旋转为逆时针。记录本身及其计算都不修改入参，可安全跨线程只读共享；但坐标若含
 * NaN/无穷大，运算结果也按 IEEE 754 传播，本类不替调用方校验有限性。</p>
 *
 * <p><b>为何保留独立类型（2026-12-22 复核）：</b>本类不替换为 {@code net.minecraft.world.phys.Vec2}。
 * 它是履带几何按 MM 基线原样迁入的双精度数值类型：几何/履带求解依赖这里的 double 精度
 * （容差低至 {@code 1e-12}）以及 {@code cross}/{@code rotate}/{@code leftNormal}/{@code rightNormal}/
 * {@code fromAngle} 等运算和不可变 record 值语义。Minecraft 1.20.1 的 {@code Vec2} 是 float 分量，
 * 缺少上述大部分运算，单位化零点为 {@code 1e-4F} 而非 {@code 1e-12}，且只有 {@code equals(Vec2)}
 * 重载而没有值语义的 {@code equals(Object)}/{@code hashCode}；替换它等于把算法改成 float 重写并偏离
 * MM 基线。普通 JUnit 可以加载不触碰注册表/Bootstrap 的 Minecraft 轻量数据类，所以“单测能否加载
 * Minecraft 类”不是保留本类的原因；不依赖 Minecraft 只是本包的边界属性。模组侧确有需要时，在
 * 适配层完成与 MC/JME 向量的转换。</p>
 *
 * @param x 横坐标（单位由调用方约定，履带几何为米）
 * @param y 纵坐标（单位由调用方约定，履带几何为米）
 */
public record Vec2(double x, double y) {
    /** 坐标原点 {@code (0, 0)}。 */
    public static final Vec2 ZERO = new Vec2(0, 0);
    /** X 轴单位向量 {@code (1, 0)}。 */
    public static final Vec2 UNIT_X = new Vec2(1, 0);
    /** Y 轴单位向量 {@code (0, 1)}。 */
    public static final Vec2 UNIT_Y = new Vec2(0, 1);
    private static final double EPS = 1e-12;

    /**
     * 向量加法。
     *
     * @param other 加数，不能为 {@code null}
     * @return 新的和向量 {@code (x + other.x, y + other.y)}
     */
    public Vec2 add(Vec2 other) {
        return new Vec2(x + other.x, y + other.y);
    }

    /**
     * 向量减法。
     *
     * @param other 减数，不能为 {@code null}
     * @return 新的差向量 {@code (x - other.x, y - other.y)}
     */
    public Vec2 sub(Vec2 other) {
        return new Vec2(x - other.x, y - other.y);
    }

    /**
     * 取反向量。
     *
     * @return 新的向量 {@code (-x, -y)}
     */
    public Vec2 negate() {
        return new Vec2(-x, -y);
    }

    /**
     * 按标量缩放。
     *
     * @param scalar 缩放系数；0 得到零向量，负数方向反转
     * @return 新的缩放向量
     */
    public Vec2 mul(double scalar) {
        return new Vec2(x * scalar, y * scalar);
    }

    /**
     * 按标量除法。
     *
     * <p>与 {@link #normalized()} 不同，这里把绝对值不超过 {@code 1e-12} 的标量视为零并抛出异常，
     * 不返回零向量，以免调用方静默得到退化结果。</p>
     *
     * @param scalar 除数；调用方应传入有限非零值（本方法只拒绝 {@code |scalar| <= 1e-12}，不会拦截 NaN/无穷大）
     * @return 新的商向量
     * @throws ArithmeticException 当 {@code |scalar| <= 1e-12} 时抛出（异常消息为 {@code division by zero}）
     */
    public Vec2 div(double scalar) {
        if (Math.abs(scalar) <= EPS) {
            throw new ArithmeticException("division by zero");
        }
        return new Vec2(x / scalar, y / scalar);
    }

    /**
     * 点积（内积）。
     *
     * @param other 另一个向量，不能为 {@code null}
     * @return {@code x * other.x + y * other.y}
     */
    public double dot(Vec2 other) {
        return x * other.x + y * other.y;
    }

    /**
     * 二维叉积的标量分量。
     *
     * @param other 另一个向量，不能为 {@code null}
     * @return {@code x * other.y - y * other.x}；从本向量转到 {@code other} 逆时针为正
     */
    public double cross(Vec2 other) {
        return x * other.y - y * other.x;
    }

    /**
     * 长度平方，避免开方。
     *
     * @return {@code x² + y²}
     */
    public double lengthSquared() {
        return x * x + y * y;
    }

    /**
     * 欧几里得长度，使用 {@link Math#hypot(double, double)} 避免中间溢出。
     *
     * @return 非负向量长度
     */
    public double length() {
        return Math.hypot(x, y);
    }

    /**
     * 两点间欧几里得距离。
     *
     * @param other 目标点，不能为 {@code null}
     * @return 非负距离
     */
    public double distance(Vec2 other) {
        return Math.hypot(x - other.x, y - other.y);
    }

    /**
     * 单位化；零向量返回 {@link #ZERO}，调用侧对零向量单独处理。
     *
     * <p>长度不超过 {@code 1e-12} 的向量一律视为零向量，因此不会抛出除零异常。</p>
     *
     * @return 长度为 1 的新向量；退化输入返回 {@link #ZERO}
     */
    public Vec2 normalized() {
        double length = length();
        if (length <= EPS) {
            return ZERO;
        }
        return new Vec2(x / length, y / length);
    }

    /**
     * 逆时针旋转 90°。
     *
     * @return 新的法向量 {@code (-y, x)}；当 {@code y} 为 {@code +0.0} 时其 x 分量为 {@code -0.0}
     */
    public Vec2 leftNormal() {
        return new Vec2(-y, x);
    }

    /**
     * 顺时针旋转 90°；逆时针闭环的外法线方向。
     *
     * @return 新的法向量 {@code (y, -x)}
     */
    public Vec2 rightNormal() {
        return new Vec2(y, -x);
    }

    /**
     * 绕原点逆时针旋转指定角度。
     *
     * @param radians 旋转角（弧度），在 Y 轴向上的坐标系中逆时针为正
     * @return 新的旋转结果
     */
    public Vec2 rotate(double radians) {
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);
        return new Vec2(x * cos - y * sin, x * sin + y * cos);
    }

    /**
     * 极角。
     *
     * @return 与 X 轴正方向的夹角（弧度），取值区间 {@code (-π, π]}，等价于 {@code atan2(y, x)}
     */
    public double angle() {
        return Math.atan2(y, x);
    }

    /**
     * 判断两个分量是否都是有限数。
     *
     * @return 当且仅当 {@code x}、{@code y} 均非 NaN 且非无穷大时为 {@code true}
     */
    public boolean isFinite() {
        return Double.isFinite(x) && Double.isFinite(y);
    }

    /**
     * 由极角与半径构造向量（不校验有限性或半径正负）。
     *
     * @param radians 极角（弧度），从 X 轴正方向逆时针量取
     * @param radius  半径（长度单位由调用方约定，履带几何为米）
     * @return {@code (cos(radians) * radius, sin(radians) * radius)}
     */
    public static Vec2 fromAngle(double radians, double radius) {
        return new Vec2(Math.cos(radians) * radius, Math.sin(radians) * radius);
    }
}
