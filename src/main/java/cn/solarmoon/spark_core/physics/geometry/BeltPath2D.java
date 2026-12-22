package cn.solarmoon.spark_core.physics.geometry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 有序轮组的履带接触路径：轮组外轮廓上的一条闭合带路（纯几何、双精度）。
 *
 * <p>铺设顺序是“主动轮 → 全部负重轮 → 顶轮 → 主动轮”，弧长零点取主动轮的首个接触处，
 * {@link #sampleAt(double)} 在 {@code 0} 处落在主动轮包裹段的起点（两轮布局与凸包回退取折线
 * 自身的首点）。{@link #build(List, double, boolean)} 接收连接拓扑的固定绕向，各跨段由
 * {@link OrderedBeltSolver} 在全轮组公切线图中求解。</p>
 *
 * <p>每个铺设轮的外侧轮缘点是必经约束；实际进出线决定该处是点接触还是圆弧。
 * 任意跨段都能增加支撑轮，同一物理轮可以在负重轮链点接触、在另一跨段圆弧接触。
 * {@link #vertices()} 和 {@link #orderedCircles()} 表达动态接触序列，
 * {@link #inputCircles()} 保留原成员表。全共线轮组可直接构建；3 轮及以上要求圆盘不重叠。
 * 2 轮允许重叠或包含，路径取两圆外轮廓。</p>
 *
 * <p><b>来源与维护约定：</b>复制自 Machine-Max {@code util/geometry} 包（基线提交
 * {@code e2efdfbd}）。本副本只做 Java 17 机械替换：序列集合的 {@code getFirst()/getLast()}
 * 改为 {@code get(0)/get(size() - 1)}，{@code Math.clamp(value, min, max)} 改为
 * {@code Math.min(max, Math.max(value, min))}；算法、容差、异常语义与公开 API 均与来源一致，
 * {@link OrderedBeltSolver} 仍为包私有。Machine-Max 与 Spark-Core 共享 34 个原用例的
 * {@code BeltPath2DTest} 作为行为契约，修改算法或容差时请同步核对 MM 原副本、避免漂移；
 * Spark-Core 新增的契约/随机/Java17 补充测试仅存在于 Spark-Core，不随迁到 MM。待两边都消费
 * 公共层后再删除 MM 副本。不要把本类拆写或迁入依赖 Minecraft/JME/JOML 的包。</p>
 *
 * <p><b>单位与几何约定：</b>长度、半径、弧长、垂度用米，角度、转角、扫角用弧度，面积用平方米。
 * 坐标按数学惯例 Y 轴向上；{@link #signedArea()} / {@link ArcContact#sweep()} 的正值表示逆时针，
 * 负值表示顺时针。{@link #outwardNormal(Vec2)} 与 {@link Sample#normal()} 依据本路径的闭环有向
 * 面积给出单位外法线。</p>
 *
 * <p><b>绕向：</b>运行时入口 {@link #build(List, double, boolean)} 显式接收 {@code clockwise}，
 * 并随接触拓扑保存；两轮布局在该入口下保持输入第 0 轮为起点。便利入口 {@link #build(List)} /
 * {@link #build(List, double)} 对两轮规范化为逆时针（{@link #reversedFromInput()} 可能为
 * {@code true}），对 3 轮及以上按“下行程优先”的 Y 向上启发式推断方向，只适合作者侧与常规布局。
 * SBW 持久化/运行时绕向必须使用显式入口。</p>
 *
 * <p><b>异常与回退契约：</b>输入校验对空表/少于 2 轮、{@code turnEpsilon <= 0}（含 NaN）、
 * 半径 {@code <= 1e-9} 以及 3 轮以上的圆盘重叠抛普通 {@link IllegalArgumentException}；
 * 通过输入校验后若相邻轮心重合，拓扑构建阶段抛 {@link DegenerateLayoutException}；求解器的其它
 * 几何失败（无可见跨段、某轮无法被包住、接触环自交或包围迭代不收敛）抛普通
 * {@link IllegalArgumentException}。本类<b>绝不自动回退凸包</b>：适配层只在
 * {@link DegenerateLayoutException} 或 {@link #hasOverlappingWheels(List)} 为真时显式调用
 * {@link #convexFallback(List, boolean)}；其它失败应报告，吞掉所有 IAE 会抹掉抬轮凹口。</p>
 *
 * <p><b>不可变性与状态所有权：</b>基础路径（未经 {@link #withSag} 形变）构造后不可变，公开
 * 集合均为不可变快照，可跨线程只读共享。{@link SagBuffer} 与 {@code heights[]} 由调用方独占、
 * 非线程安全；{@link #withSag} 返回的形变路径引用该缓冲，缓冲下次被复用后旧形变路径的采样与
 * 查询会变化，详见 {@link #withSag}</p>
 *
 * <p><b>算法与性能：</b>3 轮及以上由 {@link OrderedBeltSolver} 在每个跨段的公切线可见图上求最短路；
 * 每跨段可见性约 {@code O(n³)}，整轮总最坏约 {@code O(n⁴)}，另有 {@code O(m²)} 折线自交检查
 * （{@code m} 含约 1° 弧采样，整圈约 360+ 点）。现有固定种子随机测试已覆盖 12–32 轮，但不构成
 * 逐帧性能基准；32 轮以上或逐帧调用的耗时仍应在目标环境实测。凸包回退每圆固定采样 128 段；
 * 本类与 {@link ConvexHull2D} 使用绝对容差，
 * 对极小半径和近整数节数边界敏感，{@code MIN_RADIUS} 与告警策略应留在适配层。
 * {@link #withSag} 使用四次曲线（{@code 16u²(1-u)²}、32 步、轮盘余隙 0.0005 m、二分容差
 * 0.0002 m）；{@link #MAX_SAG_HEIGHT}=0.12 m 仅由 {@link #freeSagHeight} 用作饱和上限，
 * {@code withSag}/{@code limitSag} 不会自动把候选垂度截断到该值。上述模型与 SBW 旧
 * {@code TrackedBeltPath} 的半径、节数规则及 {@code BeltSag} 的抛物线垂度不同，接入时必须显式
 * 选择并标定。</p>
 */
public final class BeltPath2D {
    private static final double EPS = 1e-9;
    private static final double ARC_STEP = Math.PI / 180.0;
    /**
     * 自由直线跨段长度项（{@code 0.02 × L²}）的饱和上限（米，0.12）。
     *
     * <p><b>仅由 {@link #freeSagHeight} 用作饱和上限，不是 {@link #limitSag} 或 {@link #withSag}
     * 的硬上限。</b>{@code freeSagHeight} 还会乘以非负重力投影 {@code |downAcrossSpan|}，投影大于 1
     * 时其结果可超过本值；{@code limitSag}/{@code withSag} 对无轮盘遮挡的大候选垂度则原样保留。
     * 调用方需自行限幅，或使用 {@code freeSagHeight} 生成候选垂度；本常量不能直接当作形变路径的
     * 包围盒/形变上界。</p>
     */
    public static final double MAX_SAG_HEIGHT = 0.12;
    private static final double SAG_COEFFICIENT = 0.02;
    private static final double MAX_SAG_PROFILE_SLOPE = 16 / (3 * Math.sqrt(3));
    private static final double MIN_SAG_PROJECTION = 1e-6;
    private static final int SAG_STEPS = 32;
    private static final double WHEEL_CLEARANCE = 0.0005;
    private static final double SAG_TOLERANCE = 0.0002;

    /** 动态接触节点的几何分类。 */
    public enum VertexType {
        /** 凸角：路径在此沿轮缘走圆弧，对应 {@link ArcContact}。 */
        CONVEX,
        /** 凹角：路径在此以折线内凹点接触轮缘，对应 {@link PointContact}。 */
        CONCAVE,
        /** 共线或近似共线（转角绝对值不超过 {@code turnEpsilon}）的直通点接触。 */
        STRAIGHT
    }

    /**
     * 相邻轮心重合等无法建立必经接触方向的布局。
     *
     * <p>与其它非法输入区分开，调用方只有对这种异常才应该回退到
     * {@link #convexFallback(List)}；支撑点落进邻轮等几何失败不应被静默抹平。</p>
     */
    public static final class DegenerateLayoutException extends IllegalArgumentException {
        /**
         * @param message 说明哪一处相邻轮心无法建立必经接触方向的诊断消息
         */
        public DegenerateLayoutException(String message) {
            super(message);
        }
    }

    /**
     * 动态接触节点。support 是点接触位置或圆弧中点，turn 是路径转角或圆弧扫角（弧度）。
     * wheelIndex 对应原成员表，同一成员可以在接触序列中多次出现。
     *
     * @param wheelIndex 接触轮在 {@link #inputCircles()} 中的下标；凸包回退顶点为 {@code -1}
     * @param type       接触类型：凸角圆弧、凹角点或共线直通
     * @param turn       转角或圆弧扫角（弧度）：圆弧取有符号 {@code sweep}，点接触取前后跨段方向
     *                   的带符号转角；凸包回退为 {@code 0}
     * @param support    支撑位置（米）：点接触位置或圆弧中点；凸包回退为对应折线顶点
     */
    public record Vertex(int wheelIndex, VertexType type, double turn, Vec2 support) {
    }

    /**
     * 凸角上的圆弧接触。{@code sweep} 有符号：逆时针为正，顺时针为负。
     *
     * @param wheelIndex    被包裹轮在 {@link #inputCircles()} 中的下标
     * @param startAngle    圆弧起点相对轮心的极角（弧度）
     * @param sweep         有符号扫角（弧度）：逆时针为正，顺时针为负
     * @param contactLength 圆弧接触长度（米），等于 {@code |sweep| × radius}
     * @param contactPoints 圆弧采样点（米），按行进方向从起点到终点排列、约每 1° 一点，
     *                      包含首尾端点；构造时复制为不可变列表，调用方修改原列表不会影响本记录
     */
    public record ArcContact(
            int wheelIndex,
            double startAngle,
            double sweep,
            double contactLength,
            List<Vec2> contactPoints
    ) {
        /**
         * 复制采样点列表，保证记录对外只暴露不可变视图。
         *
         * @param wheelIndex    被包裹轮在 {@link BeltPath2D#inputCircles()} 中的下标
         * @param startAngle    圆弧起点相对轮心的极角（弧度）
         * @param sweep         有符号扫角（弧度）：逆时针为正，顺时针为负
         * @param contactLength 圆弧接触长度（米）
         * @param contactPoints 圆弧采样点（米）；为 {@code null} 或含 {@code null} 元素时抛出异常
         * @throws NullPointerException 当 {@code contactPoints} 为 {@code null} 或含 {@code null} 元素时抛出
         */
        public ArcContact {
            contactPoints = List.copyOf(contactPoints);
        }
    }

    /**
     * 凹角或共线轮上的单点接触。
     *
     * @param wheelIndex 接触轮在 {@link #inputCircles()} 中的下标
     * @param point      接触点位置（米），位于该轮轮缘上
     */
    public record PointContact(int wheelIndex, Vec2 point) {
    }

    /**
     * 包络折线的一段（按闭环行进方向的有向线段）。
     *
     * @param start         起点（米）
     * @param end           终点（米）
     * @param direction     单位方向向量，由 {@code start} 指向 {@code end}
     * @param length        段长（米）
     * @param startDistance 起点在所属路径中的累计弧长（米）
     */
    public record Edge(Vec2 start, Vec2 end, Vec2 direction, double length, double startDistance) {
        /**
         * 按段内参数线性取点，不做端点夹取。
         *
         * @param t 段内参数，{@code 0} 对应 {@code start}、{@code 1} 对应 {@code end}；
         *          取值超出 {@code [0, 1]} 时结果沿直线外推
         * @return 插值点（米）
         */
        public Vec2 pointAt(double t) {
            return start.add(direction.mul(length * t));
        }
    }

    /**
     * 按弧长采样的结果。
     *
     * <p><b>{@code arcLength} 的取值范围取决于样本来源：</b>{@link BeltPath2D#sampleAt(double)} 返回的
     * 样本已按闭环回绕归一化到 {@code [0, length())}；但本记录也是通用采样载体，后续
     * {@code BeltLinkLayout} 等外部布局器构造的啮合样本并不满足该范围——啮合段不是基础折线边，
     * {@code edgeIndex = -1}，其 {@code arcLength = start + u * pitch} 是沿闭环前进的累计弧长，
     * 可能 {@code >= path.length()}（跨过弧长零点），本记录不会对其取模或归一化。消费者若要把
     * {@code Sample.arcLength} 与 {@code sampleAt}/{@code distanceAt} 的路径内弧长比较，应先按
     * {@code path.length()} 回绕，不能假设所有样本都在 {@code [0, length)} 内。</p>
     *
     * @param point     边界上的点（米）
     * @param tangent   沿行进方向的单位切向
     * @param normal    单位外法线；逆时针闭环为切向顺时针旋转 90°，顺时针闭环相反
     * @param edgeIndex 基础路径中所在折线边的下标；形变路径为采样弦表中的弦下标；
     *                  非基础边样本（如 {@code BeltLinkLayout} 啮合段）为 {@code -1}
     * @param arcLength 累计弧长（米）：{@code BeltPath2D.sampleAt} 返回 {@code [0, length)} 内的回绕值；
     *                  外部布局器样本可以是 {@code >= path.length()} 的未归一化前进弧长（跨零点）
     */
    public record Sample(Vec2 point, Vec2 tangent, Vec2 normal, int edgeIndex, double arcLength) {
    }

    /**
     * 基础闭环的语义段，区分轮间直线跨段与同一轮上的整段圆弧。
     *
     * @param start 起点
     * @param end 终点
     * @param direction 第一条基础折线边的单位方向
     * @param startDistance 起点在基础路径中的累计距离（米）
     * @param baseLength 基础路径按折线计的段长（米）
     * @param fromWheel 起点接触轮在输入成员表中的索引
     * @param toWheel 终点接触轮在输入成员表中的索引
     * @param arc 圆弧接触信息，直线跨段为 {@code null}
     * @param firstEdge 此段第一条基础折线边的索引
     * @param endEdge 此段最后一条基础折线边的索引加一
     */
    public record Segment(Vec2 start, Vec2 end, Vec2 direction, double startDistance, double baseLength,
                          int fromWheel, int toWheel, ArcContact arc, int firstEdge, int endEdge) {
        /**
         * @return 直线跨段（{@code arc == null}）时为 {@code true}，圆弧段为 {@code false}
         */
        public boolean isStraight() {
            return arc == null;
        }
    }

    /**
     * 求解器记录的段首折线顶点及轮索引，由 {@link #fromData} 换算成语义段（包级私有）。
     *
     * @param pointIndex 段首顶点在基础折线中的下标
     * @param fromWheel  段起点接触轮在输入成员表中的下标
     * @param toWheel    段终点接触轮在输入成员表中的下标
     * @param arc        圆弧接触信息，直线跨段为 {@code null}
     */
    record SegmentStart(int pointIndex, int fromWheel, int toWheel, ArcContact arc) {
    }

    private record Tangent(Vec2 tA, Vec2 tB) {
    }

    private final List<Circle2D> inputCircles;
    private final List<Circle2D> orderedCircles;
    private final List<Vertex> vertices;
    private final List<Vec2> points;
    private final List<Edge> edges;
    private final List<ArcContact> arcs;
    private final List<PointContact> pointContacts;
    private final double length;
    private final double signedArea;
    private final boolean convex;
    private final boolean reversedFromInput;
    private final List<Segment> segments;
    private final SagBuffer sag;

    private BeltPath2D(
            List<Circle2D> inputCircles,
            List<Circle2D> orderedCircles,
            List<Vertex> vertices,
            List<Vec2> points,
            List<Edge> edges,
            List<ArcContact> arcs,
            List<PointContact> pointContacts,
            double length,
            double signedArea,
            boolean convex,
            boolean reversedFromInput,
            List<Segment> segments,
            SagBuffer sag
    ) {
        this.inputCircles = inputCircles;
        this.orderedCircles = orderedCircles;
        this.vertices = vertices;
        this.points = points;
        this.edges = edges;
        this.arcs = arcs;
        this.pointContacts = pointContacts;
        this.length = length;
        this.signedArea = signedArea;
        this.convex = convex;
        this.reversedFromInput = reversedFromInput;
        this.segments = segments;
        this.sag = sag;
    }

    /**
     * 按默认转角阈值 {@code 1e-9} 弧度构建履带路径（便利入口）。
     *
     * <p>两轮布局规范化为逆时针、从较左（X 较小；X 相同则 Y 较小）的轮开始，必要时
     * {@link #reversedFromInput()} 为 {@code true}；3 轮及以上按“下行程优先”的 Y 轴向上启发式
     * 判断顺时针/逆时针。该启发式只适用于作者侧与常规 Y-up 布局；运行时或持久化拓扑请使用
     * {@link #build(List, double, boolean)} 显式传入绕向。本方法不自动回退凸包，异常分类见类文档。</p>
     *
     * @param circles 锚定轮组：首个为主动轮，顺序为“主动轮 → 下行程 → 上行程”；
     *                2 个轮子走凸包/stadium，3 个及以上按轮序走非凸带路
     * @return 构建好的基础路径（不可变，可只读共享）
     * @throws IllegalArgumentException 当轮组为 {@code null}/少于 2 个、含 {@code null} 元素、
     *                                  任一轮半径 {@code <= 1e-9}，或 3 轮以上存在重叠轮盘时抛出
     * @throws DegenerateLayoutException 当输入通过上述校验，但拓扑构建时发现相邻轮心重合时抛出
     */
    public static BeltPath2D build(List<Circle2D> circles) {
        return build(circles, EPS);
    }

    /**
     * 按自定义转角阈值构建履带路径（便利入口，绕向规则同 {@link #build(List)}）。
     *
     * @param circles 锚定轮组：至少 2 个、半径 > 0；3 个及以上时圆盘不重叠
     * @param turnEpsilon 凸/凹/共线判定阈值（弧度），必须有限且 {@code > 0}
     * @return 构建好的基础路径（不可变，可只读共享）
     * @throws IllegalArgumentException 当轮组或 {@code turnEpsilon} 非法（含三轮及以上圆盘重叠），
     *                                  或求解时遇到无可见跨段、无法包围、接触环自交/不收敛等几何失败时抛出
     * @throws DegenerateLayoutException 当输入通过校验但相邻轮心重合时抛出
     */
    public static BeltPath2D build(List<Circle2D> circles, double turnEpsilon) {
        validateInput(circles, turnEpsilon);
        if (circles.size() == 2) return buildTwo(circles, 1, true);
        return OrderedBeltSolver.solve(circles, turnEpsilon, determineClockwise(circles) ? -1 : 1);
    }

    /**
     * 运行时入口：按显式绕向构建履带路径。
     *
     * <p>两轮布局保持输入第 0 轮为铺设起点（{@link #reversedFromInput()} 恒为 {@code false}）；
     * 3 轮及以上把同一绕向传给 {@link OrderedBeltSolver}。绕向随接触拓扑保存，决定
     * {@link #signedArea()}、{@link ArcContact#sweep()} 的符号与 {@link #sampleAt(double)} 的前进
     * 方向。本方法不自动回退凸包。</p>
     *
     * @param circles   锚定轮组：至少 2 个、半径 {@code > 1e-9}；3 个及以上时圆盘不得重叠
     * @param turnEpsilon 凸/凹/共线判定阈值（弧度），必须有限且 {@code > 0}
     * @param clockwise 创建时确定的顺时针铺设绕向，随接触拓扑保存
     * @return 构建好的基础路径（不可变，可只读共享）
     * @throws IllegalArgumentException 当输入非法或求解时遇到几何失败（无可见跨段、无法包围、
     *                                  接触环自交、包围迭代不收敛）时抛出
     * @throws DegenerateLayoutException 当输入通过校验但相邻轮心重合时抛出
     */
    public static BeltPath2D build(List<Circle2D> circles, double turnEpsilon, boolean clockwise) {
        validateInput(circles, turnEpsilon);
        int sign = clockwise ? -1 : 1;
        if (circles.size() == 2) return buildTwo(circles, sign, false);
        return OrderedBeltSolver.solve(circles, turnEpsilon, sign);
    }

    private static void validateInput(List<Circle2D> circles, double turnEpsilon) {
        if (circles == null || circles.size() < 2) {
            throw new IllegalArgumentException("at least 2 circles are required");
        }
        if (!(turnEpsilon > 0)) {
            throw new IllegalArgumentException("turnEpsilon must be > 0");
        }
        for (int i = 0; i < circles.size(); i++) {
            Circle2D circle = circles.get(i);
            if (circle == null || circle.radius() <= EPS) {
                throw new IllegalArgumentException("circle " + i + " radius must be > 0");
            }
        }
        if (circles.size() > 2 && hasOverlappingWheels(circles)) {
            throw new IllegalArgumentException("ordered wheel disks overlap");
        }
    }

    /**
     * 是否存在相互重叠（圆心距 &lt; 半径和）的轮对。悬挂压缩时轮子可以重叠；
     * 这种布局的有序点接触模型可能无解，调用方可以据此决定是否回退凸包。
     *
     * <p>判定带 {@code 1e-6} 米的宽容差：仅当圆心距严格小于
     * {@code a.radius() + b.radius() - 1e-6} 时算重叠，恰好外切或误差在容差内的贴靠不算。
     * 本方法只读、不修改列表；不校验 {@code null} 列表或元素（会抛
     * {@link NullPointerException}）。返回 {@code true} 只是显式回退凸包的候选条件之一，
     * {@link #build} 不会自行调用本方法后回退。</p>
     *
     * @param circles 待检查的轮组，不能为 {@code null}，元素不能为 {@code null}
     * @return 存在至少一对重叠轮时返回 {@code true}；0 或 1 个轮时返回 {@code false}
     */
    public static boolean hasOverlappingWheels(List<Circle2D> circles) {
        for (int i = 0; i < circles.size(); i++) {
            for (int j = i + 1; j < circles.size(); j++) {
                Circle2D a = circles.get(i);
                Circle2D b = circles.get(j);
                if (a.center().distance(b.center()) < a.radius() + b.radius() - 1e-6) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 由“下行程优先”的锚定顺序确定整条带路的绕行方向。
     *
     * <p>闭合边（最后一个成员 → 主动轮）属于上行程，不参与判断；在其余边里取中点
     * 最低的一条作为下行程代表，要求它的外法线朝下（主动轮局部 -Y）。这样得到的
     * 符号是便利入口的二维 Y 向上约定。轮心多边形的绕向不作为判据：
     * 在“共线三轮回中间抬起”的布局里，它与带路绕向恰好相反。</p>
     *
     * @return 是否顺时针绕行
     */
    private static boolean determineClockwise(List<Circle2D> circles) {
        int n = circles.size();
        int bestEdge = -1;
        double bestMidY = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n - 1; i++) {
            Vec2 a = circles.get(i).center();
            Vec2 b = circles.get(i + 1).center();
            Vec2 direction = b.sub(a);
            if (direction.lengthSquared() <= EPS * EPS) {
                throw new DegenerateLayoutException("adjacent circle centers must not coincide");
            }
            Vec2 right = direction.rightNormal();
            if (Math.abs(right.y()) <= 1e-6) {
                // 竖直边没有“上/下外法线”可言，换下一条候选边。
                continue;
            }
            double midY = (a.y() + b.y()) * 0.5;
            if (midY < bestMidY - 1e-9) {
                bestMidY = midY;
                bestEdge = i;
            }
        }
        if (bestEdge >= 0) {
            Vec2 direction = circles.get(bestEdge + 1).center()
                    .sub(circles.get(bestEdge).center());
            return direction.rightNormal().y() >= 0;
        }

        return false;
    }

    /**
     * 重叠圆盘等无法建立有序接触路径时的凸包回退。
     *
     * <p>返回的是圆盘集合的凸包折线——没有圆弧、没有凹口，只保证
     * {@link #length()} / {@link #linkCount(double)} / {@link #sampleAt(double)}
     * 可用。调用方应记录告警，并在轮位姿恢复后重新尝试 {@link #build}。</p>
     *
     * <p>调用条件为 {@link #hasOverlappingWheels(List)}，或
     * {@link DegenerateLayoutException}。非重叠轮组的几何失败应交给调用方报告，
     * 凸包不能保留负重轮链的凹口。</p>
     *
     * <p>至少需要 2 个半径大于 0 的圆。</p>
     *
     * <p>实现约定：每个圆按 128 段逆时针采样后取凸包，结果顶点均为
     * {@link VertexType#STRAIGHT}、{@code wheelIndex = -1}，没有圆弧与点接触，
     * {@link #segments()} 为空；{@link #orderedCircles()} 与 {@link #inputCircles()} 相同。
     * 默认按逆时针输出（{@link #signedArea()} 为正）；传入 {@code clockwise = true} 时反转顶点
     * 顺序使带路为顺时针。折线长度按采样内接凸包计算，会略短于真实圆组凸包。该路径不可变，
     * 不引用任何外部缓冲，可只读共享。</p>
     *
     * @param circles 圆组，至少 2 个、元素非空且半径 {@code > 1e-9}
     * @return 新的凸包回退路径（不缓存、不与输入共享可变状态）
     * @throws IllegalArgumentException 当 {@code circles} 为 {@code null}/少于 2 个、含 {@code null}
     *                                  元素或半径 {@code <= 1e-9}，或采样凸包退化到不足 3 个顶点时抛出
     */
    public static BeltPath2D convexFallback(List<Circle2D> circles) {
        return convexFallback(circles, false);
    }

    /**
     * 指定绕向的凸包回退，供运行时保持节序方向。
     *
     * <p>其余行为与 {@link #convexFallback(List)} 相同；只影响输出顶点/边的行进方向与
     * {@link #signedArea()} 的符号，不改变凸包形状与长度。</p>
     *
     * @param circles   圆组，至少 2 个、元素非空且半径 {@code > 1e-9}
     * @param clockwise {@code true} 输出顺时针凸包折线，{@code false} 输出逆时针凸包折线
     * @return 新的凸包回退路径，{@link #segments()} 为空
     * @throws IllegalArgumentException 当圆组非法或采样凸包不足 3 个顶点时抛出
     */
    public static BeltPath2D convexFallback(List<Circle2D> circles, boolean clockwise) {
        if (circles == null || circles.size() < 2) {
            throw new IllegalArgumentException("at least 2 circles are required");
        }
        for (int i = 0; i < circles.size(); i++) {
            Circle2D circle = circles.get(i);
            if (circle == null || circle.radius() <= EPS) {
                throw new IllegalArgumentException("circle " + i + " radius must be > 0");
            }
        }
        List<Vec2> hull = new ArrayList<>(ConvexHull2D.hullOfCircles(circles, 128));
        if (clockwise) java.util.Collections.reverse(hull);
        if (hull.size() < 3) {
            throw new IllegalArgumentException("degenerate circle hull");
        }
        List<Vertex> vertices = new ArrayList<>(hull.size());
        for (Vec2 point : hull) {
            vertices.add(new Vertex(-1, VertexType.STRAIGHT, 0, point));
        }
        return fromData(circles, circles, vertices, hull, List.of(), List.of(), false, List.of());
    }

    /**
     * 2 轮布局：两个外离/重叠圆盘的外部凸包 = 两条外公切线 + 两段圆弧。
     * 两圆互相包含时退化为外圆整圆。
     */
    private static BeltPath2D buildTwo(List<Circle2D> input, int sign, boolean normalizeInput) {
        Circle2D a = input.get(0);
        Circle2D b = input.get(1);
        double distance = a.center().distance(b.center());
        if (distance <= Math.abs(a.radius() - b.radius()) + EPS) {
            return buildContainedTwo(input, sign);
        }

        // 显式铺设拓扑保持主动轮首位；便利入口规范化成左圆起点、逆时针。
        int firstIndex = !normalizeInput || a.x() < b.x() || (a.x() == b.x() && a.y() < b.y()) ? 0 : 1;
        Circle2D left = input.get(firstIndex);
        Circle2D right = input.get(1 - firstIndex);

        Tangent lower = externalTangent(left, right, sign);
        Tangent upper = externalTangent(left, right, -sign);
        if (lower == null || upper == null) {
            return buildContainedTwo(input, sign);
        }

        double leftStart = angleOf(upper.tA(), left);
        double leftEnd = angleOf(lower.tA(), left);
        double leftSweep = sign * positiveSweep(sign * leftStart, sign * leftEnd);
        double rightStart = angleOf(lower.tB(), right);
        double rightEnd = angleOf(upper.tB(), right);
        double rightSweep = sign * positiveSweep(sign * rightStart, sign * rightEnd);

        List<Vec2> leftArc = sampleArc(left, leftStart, leftSweep, lower.tA());
        List<Vec2> rightArc = sampleArc(right, rightStart, rightSweep, upper.tB());

        List<Vec2> points = new ArrayList<>();
        for (Vec2 point : leftArc) {
            addPoint(points, point);
        }
        addPoint(points, rightArc.get(0));
        for (Vec2 point : rightArc) {
            addPoint(points, point);
        }
        addPoint(points, leftArc.get(0));

        List<ArcContact> arcs = List.of(
                new ArcContact(
                        firstIndex,
                        leftStart,
                        leftSweep,
                        Math.abs(leftSweep) * left.radius(),
                        leftArc
                ),
                new ArcContact(
                        1 - firstIndex,
                        rightStart,
                        rightSweep,
                        Math.abs(rightSweep) * right.radius(),
                        rightArc
                )
        );
        List<Vertex> vertices = List.of(
                new Vertex(firstIndex, VertexType.CONVEX, leftSweep, leftArc.get(0)),
                new Vertex(1 - firstIndex, VertexType.CONVEX, rightSweep, rightArc.get(0))
        );

        return fromData(
                input,
                List.of(left, right),
                vertices,
                points,
                arcs,
                List.of(),
                firstIndex != 0,
                List.of(
                        new SegmentStart(0, firstIndex, firstIndex, arcs.get(0)),
                        new SegmentStart(leftArc.size() - 1, firstIndex, 1 - firstIndex, null),
                        new SegmentStart(leftArc.size(), 1 - firstIndex, 1 - firstIndex, arcs.get(1)),
                        new SegmentStart(leftArc.size() + rightArc.size() - 1, 1 - firstIndex, firstIndex, null))
        );
    }

    private static BeltPath2D buildContainedTwo(List<Circle2D> input, int sign) {
        Circle2D a = input.get(0);
        Circle2D b = input.get(1);
        int outerIndex = a.radius() >= b.radius() ? 0 : 1;
        int innerIndex = 1 - outerIndex;
        Circle2D outer = input.get(outerIndex);
        Circle2D inner = input.get(innerIndex);

        List<Vec2> fullArc = sampleArc(outer, 0, sign * Math.PI * 2, outer.pointAt(0));
        List<Vec2> points = new ArrayList<>(fullArc.subList(0, fullArc.size() - 1));
        List<ArcContact> arcs = List.of(new ArcContact(
                outerIndex,
                0,
                sign * Math.PI * 2,
                Math.PI * 2 * outer.radius(),
                fullArc
        ));
        List<Vertex> vertices = List.of(
                new Vertex(outerIndex, VertexType.CONVEX, sign * Math.PI * 2, outer.pointAt(0)),
                new Vertex(innerIndex, VertexType.STRAIGHT, 0, inner.center())
        );

        return fromData(
                input,
                List.of(outer, inner),
                vertices,
                points,
                arcs,
                List.of(),
                false,
                List.of(new SegmentStart(0, outerIndex, outerIndex, arcs.get(0)))
        );
    }

    private static List<Vec2> sampleArc(Circle2D circle, double start, double sweep, Vec2 endPoint) {
        int samples = Math.abs(sweep) <= EPS
                ? 1
                : Math.max(2, (int) Math.ceil(Math.abs(sweep) / ARC_STEP));
        List<Vec2> points = new ArrayList<>(samples + 1);
        for (int i = 0; i <= samples; i++) {
            double angle = start + sweep * ((double) i / samples);
            points.add(circle.pointAt(angle));
        }
        points.set(points.size() - 1, endPoint);
        return points;
    }

    private static double angleOf(Vec2 point, Circle2D circle) {
        return Math.atan2(point.y() - circle.y(), point.x() - circle.x());
    }

    private static double positiveSweep(double start, double end) {
        double sweep = (end - start) % (Math.PI * 2);
        if (sweep < 0) {
            sweep += Math.PI * 2;
        }
        return sweep;
    }

    /**
     * 以同一基础折线建立累计弧长索引与语义段表（包级入口，供两轮布局与 {@link OrderedBeltSolver} 共用）。
     *
     * <p>所有入参都会被复制为不可变快照，调用方之后修改原列表不影响返回路径。基础长度等于折线各边
     * 长度之和，有向面积与凸性均按该折线计算，新路径的形变缓冲为 {@code null}。{@code starts}
     * 为空或段首索引与折线不自洽时 {@link #segments()} 为空列表（不会抛异常），其余字段仍照常建立。</p>
     *
     * @param inputCircles   原始输入成员表，按调用方顺序保存
     * @param orderedCircles 动态接触轮序列
     * @param vertices       顶点/接触序列
     * @param points         基础折线顶点（米），闭环不重复首点（允许末点与首点在容差内重合，会被跳过成边）
     * @param arcs           圆弧接触列表
     * @param pointContacts  点接触列表
     * @param reversed       是否相对输入轮序规范化了方向（仅两轮便利入口可能为 {@code true}）
     * @param starts         段首定义；为空表示凸包回退等无独立语义段的折线
     * @return 新的不可变基础路径
     */
    static BeltPath2D fromData(
            List<Circle2D> inputCircles,
            List<Circle2D> orderedCircles,
            List<Vertex> vertices,
            List<Vec2> points,
            List<ArcContact> arcs,
            List<PointContact> pointContacts,
            boolean reversed,
            List<SegmentStart> starts
    ) {
        List<Edge> edges = buildEdges(points);
        double length = edges.isEmpty() ? 0 : edges.get(edges.size() - 1).startDistance()
                + edges.get(edges.size() - 1).length();
        double area = signedArea(points);
        boolean isConvex = isConvex(points);

        return new BeltPath2D(
                List.copyOf(inputCircles),
                List.copyOf(orderedCircles),
                List.copyOf(vertices),
                List.copyOf(points),
                List.copyOf(edges),
                List.copyOf(arcs),
                List.copyOf(pointContacts),
                length,
                area,
                isConvex,
                reversed,
                buildSegments(points, edges, starts, length),
                null
        );
    }

    private static List<Segment> buildSegments(List<Vec2> points, List<Edge> edges,
                                               List<SegmentStart> starts, double length) {
        // 段首以顶点索引表达。只允许末点与闭环首点重合，避免退化边让索引错位。
        if (starts.isEmpty() || starts.get(0).pointIndex() != 0
                || (edges.size() != points.size()
                && !(edges.size() == points.size() - 1
                && points.get(0).distance(points.get(points.size() - 1)) <= EPS))) {
            return List.of();
        }
        List<Segment> result = new ArrayList<>(starts.size());
        for (int i = 0; i < starts.size(); i++) {
            SegmentStart source = starts.get(i);
            int first = source.pointIndex();
            int end = i + 1 == starts.size() ? edges.size() : starts.get(i + 1).pointIndex();
            if (first < 0 || end <= first || end > edges.size()) return List.of();
            Edge firstEdge = edges.get(first);
            double endDistance = end == edges.size() ? length : edges.get(end).startDistance();
            result.add(new Segment(firstEdge.start(), edges.get(end - 1).end(), firstEdge.direction(),
                    firstEdge.startDistance(), endDistance - firstEdge.startDistance(),
                    source.fromWheel(), source.toWheel(), source.arc(), first, end));
        }
        return List.copyOf(result);
    }

    /**
     * 返回按基础闭环绕向排列的语义段（不可变列表）。
     *
     * <p>凸包回退时为空；形变路径沿用同一组基础语义段，垂度不改变段表，{@link #withSag} 的
     * {@code heights} 数组按本列表顺序逐段对应。</p>
     *
     * @return 不可变语义段列表
     */
    public List<Segment> segments() {
        return segments;
    }

    /**
     * 构造时输入的原始成员表（不可变副本，保留调用方顺序）。
     *
     * <p>与 {@link #orderedCircles()} 不同，这里不按接触顺序重排、也不会重复同一物理轮；
     * 各公开索引（{@link ArcContact#wheelIndex()}、{@link Vertex#wheelIndex()}、
     * {@link PointContact#wheelIndex()}、{@link Segment#fromWheel()} 等）都指向本列表。</p>
     *
     * @return 不可变输入轮组
     */
    public List<Circle2D> inputCircles() {
        return inputCircles;
    }

    /**
     * 动态接触轮序列（不可变副本），从主动轮的首个接触处开始。
     *
     * <p>同一物理轮可以因点接触与圆弧接触在序列中出现多次；凸包回退时与输入成员表相同。
     * 本列表不替代 {@link #inputCircles()} 的索引语义。</p>
     *
     * @return 不可变接触轮序列
     */
    public List<Circle2D> orderedCircles() {
        return orderedCircles;
    }

    /**
     * 动态接触节点序列（不可变列表），顺序与带路一致，从主动轮的首个接触处开始。
     *
     * <p>凸角/凹角/共线点接触分别记录为 {@link VertexType#CONVEX}、{@link VertexType#CONCAVE}、
     * {@link VertexType#STRAIGHT}；凸包回退时每个凸包顶点都是一个 {@code wheelIndex = -1} 的
     * {@code STRAIGHT} 节点。同一物理轮可以在序列中出现多次。</p>
     *
     * @return 不可变接触节点列表
     */
    public List<Vertex> vertices() {
        return vertices;
    }

    /**
     * 当前路径的闭环折线顶点（米，不可变列表，不包含与首点重复的末点）。
     *
     * <p>基础路径返回构造时固定的快照。形变路径返回从 {@link SagBuffer} <b>当前</b>内容拷贝的新
     * 列表：同一缓冲下次被 {@link #withSag} 复用后，旧形变路径的 {@code points()} 会变成新内容，
     * 因此旧形变路径不能再使用。</p>
     *
     * @return 不可变折线顶点列表；形变路径包含四叉垂度采样点与轮弧/直线采样点
     */
    public List<Vec2> points() {
        if (sag != null) {
            List<Vec2> result = new ArrayList<>(sag.count);
            for (int i = 0; i < sag.count; i++) result.add(new Vec2(sag.x[i], sag.y[i]));
            return List.copyOf(result);
        }
        return points;
    }

    /**
     * 当前路径的闭环有向边（不可变列表）。
     *
     * <p>基础路径返回构造时的折线边快照（长度不超过 {@code 1e-9} 的退化边被跳过）。形变路径不是
     * 简单重排基础边，而是按 {@link #points()} 的当前弦重新生成；因此其 {@code direction} 是弦方向、
     * {@code length} 是弦长、{@code startDistance} 是弦长累计距离。缓冲复用后旧形变路径的边也会变化。</p>
     *
     * @return 不可变有向边列表
     */
    public List<Edge> edges() {
        return sag == null ? edges : List.copyOf(buildEdges(points()));
    }

    /**
     * 凸角圆弧接触列表（不可变），按带路顺序排列；同一轮可出现多次。
     *
     * <p>直线跨段与凹角/共线点接触不在本列表内；凸包回退没有圆弧，返回空列表。</p>
     *
     * @return 不可变圆弧接触列表
     */
    public List<ArcContact> arcs() {
        return arcs;
    }

    /**
     * 指定轮的包裹段；凸包折线按轮缘点恢复接触来源，轮被包络遮住时返回 {@code null}。
     *
     * <p>先在 {@link #arcs()} 中返回首个 {@code wheelIndex} 匹配项。若没有显式圆弧（典型为凸包
     * 回退路径），则在<b>基础</b>折线 {@code points} 上查找连续落在该轮轮缘（半径误差
     * {@code <= 1e-7} 米）的最长顶点串，按原折线顺序累加相邻向量的带符号夹角并构造
     * {@link ArcContact}；凸包弦是近似圆弧，恢复结果也只是近似，且形变路径仍基于基础折线恢复。
     * 找不到连续轮缘顶点（轮被包络遮住）时返回 {@code null}。</p>
     *
     * @param wheelIndex 轮在 {@link #inputCircles()} 中的下标，必须非负
     * @return 新的 {@link ArcContact}；该轮没有可见包裹段时返回 {@code null}
     * @throws IndexOutOfBoundsException 当 {@code arcs()} 中没有该轮且 {@code wheelIndex} 超出
     *                                   {@link #inputCircles()} 下标范围时抛出
     */
    public ArcContact wheelContact(int wheelIndex) {
        for (ArcContact arc : arcs) if (arc.wheelIndex() == wheelIndex) return arc;
        Circle2D wheel = inputCircles.get(wheelIndex);
        int bestStart = -1, bestCount = 0;
        for (int i = 0; i < points.size(); i++) {
            int count = 0;
            while (count < points.size()) {
                Vec2 a = points.get((i + count) % points.size());
                Vec2 b = points.get((i + count + 1) % points.size());
                if (Math.abs(a.distance(wheel.center()) - wheel.radius()) > 1e-7
                        || Math.abs(b.distance(wheel.center()) - wheel.radius()) > 1e-7) break;
                count++;
            }
            if (count > bestCount) { bestStart = i; bestCount = count; }
        }
        if (bestCount == 0) return null;
        List<Vec2> samples = new ArrayList<>();
        double sweep = 0;
        for (int i = 0; i <= bestCount; i++) {
            Vec2 point = points.get((bestStart + i) % points.size());
            if (!samples.isEmpty()) {
                Vec2 prev = samples.get(samples.size() - 1).sub(wheel.center()), next = point.sub(wheel.center());
                sweep += Math.atan2(prev.cross(next), prev.dot(next));
            }
            samples.add(point);
        }
        return new ArcContact(wheelIndex, samples.get(0).sub(wheel.center()).angle(),
                sweep, Math.abs(sweep) * wheel.radius(), samples);
    }

    /**
     * 凹角或共线轮上的单点接触列表（不可变），按接触顺序排列；圆弧包角不在此列表内。
     *
     * <p>凸包回退没有点接触，返回空列表。</p>
     *
     * @return 不可变点接触列表
     */
    public List<PointContact> pointContacts() {
        return pointContacts;
    }

    /**
     * 闭环路径长度（米）。
     *
     * <p>基础路径为折线各边长度之和（圆弧按约 1° 弦长累计，略短于解析弧长）；形变路径为创建时由
     * {@link SagBuffer} 弦长表得到的周长快照。旧形变路径在缓冲被复用后 {@code length()} 不会随之
     * 更新，是失效路径，不应再与采样结果混用。</p>
     *
     * @return 非负闭环长度（米）
     */
    public double length() {
        return length;
    }

    /**
     * 闭环有向面积（平方米）。
     *
     * <p>对折线顶点（形变路径为当前弦采样点）用鞋带公式计算：正值表示逆时针，负值表示顺时针。
     * 基础路径为构造时快照；形变路径为创建时快照（旧形变路径缓冲复用后不再自洽）。</p>
     *
     * @return 带符号面积（平方米）
     */
    public double signedArea() {
        return signedArea;
    }

    /**
     * 当前闭环折线是否凸。
     *
     * <p>基础路径忽略转角绝对值不超过 {@code 1e-9} 的共线点后，要求至少 3 个点且所有非零转角同号
     * （全共线时没有非零转角，也返回 {@code true}）。形变路径为创建时从 {@link SagBuffer} 复制的
     * 凸性标志快照（缓冲复用后该返回值不再更新）。</p>
     *
     * @return 折线凸时为 {@code true}
     */
    public boolean isConvex() {
        return convex;
    }

    /**
     * 路径方向是否由两轮便利入口相对输入轮序规范化而来。
     *
     * <p>仅两轮布局走 {@link #build(List)} / {@link #build(List, double)} 且输入第 0 轮不是规范起点
     * （X 较小者，X 相同时 Y 较小者）时为 {@code true}；三参显式入口、3 轮及以上求解以及凸包回退
     * 始终为 {@code false}。</p>
     *
     * @return 构造时是否重排了两轮输入
     */
    public boolean reversedFromInput() {
        return reversedFromInput;
    }

    /**
     * 与 TrackAttr 的节数公式一致：{@code N = max(1, round(L / linkLength))}。
     *
     * <p>{@code L} 取 {@link #length()}（形变路径为创建时的形变周长快照），{@code round} 为
     * {@link Math#round(double)}（正数四舍五入）。</p>
     *
     * @param linkLength 标称节长（米），必须 {@code > 0} 且非 NaN（0、负数与 NaN 被拒绝）
     * @return 至少为 1 的节数
     * @throws IllegalArgumentException 当 {@code !(linkLength > 0)}（含 0、负数与 NaN）时抛出
     */
    public int linkCount(double linkLength) {
        return linkCount(linkLength, 1);
    }

    /**
     * 按最小重复单元的节数取整：N = max(K, round(L / (linkLength × K)) × K)。
     *
     * <p>闭环要求节数是 K 的整数倍，否则第 N − 1 节与第 0 节落在同一个槽位、两个不同铸件
     * 在同一处相撞。先按单元长度求单元数再乘回 K，比先求节数再向上取整更接近标称节距。</p>
     *
     * @param linkLength 标称节长（米）
     * @param period     最小重复单元的节数 K；{@code <= 1} 时与 {@link #linkCount(double)} 一致
     * @return 节数 {@code N}：{@code K} 的正整数倍且不小于 {@code K}；结果超过
     *         {@link Integer#MAX_VALUE} 时截断为该值（极大节数导致的 long 溢出不在保证范围内）
     * @throws IllegalArgumentException 当 {@code !(linkLength > 0)}（含 0、负数与 NaN）时抛出
     */
    public int linkCount(double linkLength, int period) {
        if (!(linkLength > 0)) {
            throw new IllegalArgumentException("linkLength must be > 0");
        }
        long k = Math.max(1, period);
        long units = Math.max(1L, Math.round(length / (linkLength * k)));
        long count = Math.max(k, units * k);
        return (int) Math.min(Integer.MAX_VALUE, count);
    }

    /**
     * 自由直线跨段的目标中点垂度。跨段越长越松，达到上限后只随重力投影变化。
     *
     * <p>实现为 {@code |downAcrossSpan| > 1e-6 ? min(MAX_SAG_HEIGHT, 0.02 × spanLength²) ×
     * |downAcrossSpan| : 0}，即短跨段按跨长平方增长、长跨段饱和到 {@link #MAX_SAG_HEIGHT}
     * （米）。不校验参数（不抛异常）；{@code downAcrossSpan} 为 NaN 时返回 0。</p>
     *
     * @param spanLength 基础跨段长度（米）
     * @param downAcrossSpan 世界单位下方向在跨段法线上的有符号投影
     * @return 非负中点垂度（米），与重力平行的跨段取零
     */
    public static double freeSagHeight(double spanLength, double downAcrossSpan) {
        double projection = Math.abs(downAcrossSpan);
        return projection > MIN_SAG_PROJECTION
                ? Math.min(MAX_SAG_HEIGHT, SAG_COEFFICIENT * spanLength * spanLength) * projection : 0;
    }

    /**
     * 四次下垂曲线相对基础直线的最大斜率，用于界定外表面随切线转动的位移。
     *
     * <p>形变曲线为 {@code f(u) = 16u²(1-u)²}，其最大斜率系数为
     * {@code 16/(3√3)}，因此结果是 {@code 16/(3√3) × height / spanLength}（量纲为 1 的斜率）。
     * 不校验参数；{@code spanLength == 0} 时按 IEEE 754 得到无穷大或 NaN。</p>
     *
     * @param spanLength 非退化基础跨段长度（米）
     * @param height 实际中点垂度（米）
     * @return 形变曲线相对基础直线的最大斜率上界（无量纲）
     */
    public static double sagSlopeBound(double spanLength, double height) {
        // f(u) = 16u²(1−u)²，最大 |f'(u)| 为 16/(3√3)。
        return MAX_SAG_PROFILE_SLOPE * height / spanLength;
    }

    /**
     * 按本路径闭环绕向把单位切向旋转为单位外法线。
     *
     * <p>{@link #signedArea()} 不小于 0（逆时针）时返回 {@code tangent.rightNormal()}（顺时针转 90°），
     * 否则返回 {@code tangent.leftNormal()}（逆时针转 90°）；零面积按逆时针处理。调用方应传入单位
     * 切向才能得到单位法线。基础路径使用构造时的面积符号，形变路径使用创建时的面积快照。</p>
     *
     * @param tangent 沿行进方向的切向（通常为单位向量），不能为 {@code null}
     * @return 指向闭环外侧的单位法线
     */
    public Vec2 outwardNormal(Vec2 tangent) {
        return signedArea >= 0 ? tangent.rightNormal() : tangent.leftNormal();
    }

    /** 取平面重力在跨段法线方向上的分量，保留投影后的幅度。 */
    private static Vec2 sagDirection(Segment segment, Vec2 down) {
        Vec2 normal = segment.direction().rightNormal();
        return normal.mul(normal.dot(down));
    }

    /**
     * 以输入轮盘限制单段中点垂度。基础跨段与轮盘相切时允许保持相切。
     *
     * <p>仅对直线跨段计算，不修改路径、跨段或任何入参。{@code height} 非正、NaN/无穷大，
     * 跨段为圆弧，{@code direction} 长度不超过 {@code 1e-6} 米或非有限时直接返回 0。
     * 对每个输入圆盘，在“跨段为 X 轴、形变方向为 Y 轴”的局部坐标中要求四次形变曲线不侵入
     * 轮盘：轮盘有效半径取 {@code max(radius, min(radius + 0.0005 m, |wheel - nearestPoint|))}，
     * 即基础跨段已切入轮盘的部分不额外收紧，但最多保留 0.0005 m 扫掠余隙；切点附近使用解析
     * 系数上界，其余情况用二分把垂度收敛到 0.0002 m 容差以内。</p>
     *
     * @param segment 基础路径的直线跨段，不能为 {@code null}
     * @param direction 跨段法线方向上的重力投影，可非单位；零向量/NaN 视为无垂度
     * @param height 候选中点垂度（米）
     * @return 满足轮盘余隙的垂度（米），范围 {@code [0, height]}；没有任何轮盘构成限制时原样返回
     *         {@code height}，不会按 {@link #MAX_SAG_HEIGHT} 截断
     */
    public double limitSag(Segment segment, Vec2 direction, double height) {
        if (!(height > 0) || !Double.isFinite(height) || !segment.isStraight()) return 0;
        double magnitude = direction.length();
        if (!(magnitude > MIN_SAG_PROJECTION) || !Double.isFinite(magnitude)) return 0;
        double dx = direction.x() / magnitude;
        double dy = direction.y() / magnitude;
        double length = segment.baseLength();
        // 换到以跨段为 X 轴、形变方向为 Y 轴的坐标系，位于背侧的轮盘只会离曲线更远。
        for (Circle2D wheel : inputCircles) {
            double x = wheel.x() - segment.start().x();
            double y = wheel.y() - segment.start().y();
            double across = x * dx + y * dy;
            if (across <= 0) continue;
            double along = x * segment.direction().x() + y * segment.direction().y();
            double nearest = along - Math.min(length, Math.max(along, 0));
            double radius = Math.max(wheel.radius(),
                    Math.min(wheel.radius() + WHEEL_CLEARANCE, Math.hypot(nearest, across)));
            if (across >= radius + height || along + radius < 0 || along - radius > length) continue;
            if ((along <= EPS || along >= length - EPS) && across >= radius - EPS) {
                // 切点附近，轮盘边界和四次形变都按离端点距离的平方变化，可直接比较系数。
                height = Math.min(height, length * length / (32 * across));
            } else if (!clearsDisk(length, height, along, across, radius * radius, 0, 1, 0)) {
                // 候选垂度越大，扫过区域越大。二分保留满足余隙的一侧。
                double low = 0, high = height;
                while (high - low > SAG_TOLERANCE) {
                    double mid = (low + high) * 0.5;
                    if (clearsDisk(length, mid, along, across, radius * radius, 0, 1, 0)) low = mid;
                    else high = mid;
                }
                height = low;
            }
            if (height == 0) break;
        }
        return height;
    }

    /** 细分跨段参数区间，用扫过区域的外接矩形保守排除轮盘相交。 */
    private static boolean clearsDisk(double length, double height, double along, double across,
                                      double radiusSquared, double from, double to, int depth) {
        // 曲线只沿 Y 变形，区间内的最大高度出现在全跨段中点，或区间中离该中点最近的一端。
        double x = along - Math.min(length * to, Math.max(along, length * from));
        double y = Math.max(0, across - height * sagProfile(Math.min(to, Math.max(0.5, from))));
        if (x * x + y * y >= radiusSquared - 1e-12) return true;
        if (depth == 12) return false;
        double mid = (from + to) * 0.5;
        return clearsDisk(length, height, along, across, radiusSquared, from, mid, depth + 1)
                && clearsDisk(length, height, along, across, radiusSquared, mid, to, depth + 1);
    }

    /** 单位中点垂度的四次曲线，两个端点的位置与导数均为零。 */
    private static double sagProfile(double u) {
        double shape = 4 * u * (1 - u);
        return shape * shape;
    }

    /**
     * 由基础包络构建下垂路径，保持闭环零点、绕向与轮缘切点；整圈校验失败时返回基础包络。
     *
     * <p><b>垂度模型：</b>仅对基础直线跨段生效，圆弧段不产生垂度。每个直线段 {@code i} 按
     * {@code heights[i]} 取候选中点垂度，先经 {@link #limitSag} 受输入轮盘余隙限制，再写回
     * {@code heights[i]}。<b>注意 {@link #MAX_SAG_HEIGHT}（0.12 m）只是 {@link #freeSagHeight} 的
     * 饱和上限，本方法与 {@link #limitSag} 都不会把候选值截断到该值</b>：没有轮盘阻挡时大的候选垂度
     * （例如 0.5 m）会原样保留并参与采样，调用方需要自行用 {@code freeSagHeight} 或策略层限幅。
     * 变形方向为 {@code normal × (normal · down)} 的平面投影，其中
     * {@code normal} 是该跨段方向顺时针旋转 90°。跨段在局部参数 {@code u ∈ [0, 1]} 上使用四次曲线
     * {@code 16u²(1-u)²}，每段固定 32 步采样；端点位置与导数不变，因此轮缘切点与闭环零点保持连续。
     * 整圈再校验：形变后周长与有向面积必须有限、面积符号必须与基础路径一致、弦之间不得产生
     * {@link SagBuffer} 语义下的自交（见下）、且每个输入轮心都必须位于形变闭环内部；任一条件失败
     * 都会把 {@code heights} 整个数组清零并返回 {@code this}。</p>
     *
     * <p><b>{@code heights} 所有权与写入规则：</b>数组由调用方持有并独占，非线程安全；每次调用都应
     * 重新填充所需值，因为结果会被原地改写。仅前 {@code segments().size()} 项参与限幅并写回：
     * 非直线段、非正数、NaN 或无穷大候选值写回 0；数组长度不足时抛出
     * {@link ArrayIndexOutOfBoundsException}；数组更长时尾部在成功或提前返回的情况下保持不变，
     * 而整圈校验失败执行 {@code Arrays.fill} 时整个数组（含尾部）都被清零。</p>
     *
     * <p><b>提前返回（不触碰 {@code buffer}、不新建对象）：</b>凸包回退等 {@code segments()} 为空的
     * 路径立即返回 {@code this}，<b>不读取也不清零 {@code heights}</b>（长度检查也跳过）；所有段都
     * 未得到正垂度（例如 {@code down} 为零/NaN/与所有直线跨段平行，或候选垂度全被轮盘压成 0）时
     * 返回 {@code this}，此时各基础段对应的 {@code heights} 已被写成 0，但不访问 {@code buffer}。</p>
     *
     * <p><b>{@code buffer} 所有权与生命周期：</b>{@link SagBuffer} 由调用方独占、非线程安全，可跨帧
     * 复用以免重复分配；进入实际采样阶段后本方法会重置并覆写它。返回的形变路径直接引用该缓冲：
     * 只要缓冲没有被下一次进入采样阶段的 {@code withSag} 调用覆写，路径就有效；一旦被覆写（即使
     * 那次调用最终校验失败并返回了基础路径），旧形变路径的 {@link #points()}、{@link #edges()}、
     * {@link #sampleAt(double)}、{@link #distanceAt(Vec2)}、{@link #containsPoint(Vec2)}、
     * {@link #distanceToBoundary(Vec2)} 都会反映新缓冲内容，而 {@link #length()}、
     * {@link #signedArea()}、{@link #isConvex()} 仍是旧快照，旧路径因此失效，不得继续使用或缓存。
     * 基础路径 {@code this} 本身不可变且不受缓冲影响。</p>
     *
     * <p><b>自交判定：</b>整圈校验只检查“至少一段发生形变”的语义段对（先用段包围盒排除），并对
     * 弦下标差 {@code > 1} 且 {@code < count - 1} 的非相邻弦做闭线段相交测试——端点接触或共线
     * 重叠（叉积乘积 {@code <= 0}）都算相交；这与 {@link OrderedBeltSolver} 只把严格内部交叉视为
     * 相交不同。</p>
     *
     * <p>成功后返回的新路径复用基础路径的 {@code inputCircles/orderedCircles/vertices/arcs/
     * pointContacts/segments} 不可变快照，长度、面积与凸性取本次形变结果，弧长与采样改为按缓冲
     * 弦表/解析曲线计算；{@link #reversedFromInput()} 与零点保持不变。</p>
     *
     * @param down    世界单位下方向在履带平面内的投影（非零、非 NaN 才会产生垂度），不能为 {@code null}
     * @param heights 按 {@link #segments()} 顺序给出的中点垂度（米），结果原地写回；不能为 {@code null}
     * @param buffer  调用方独占的采样缓冲；返回的形变路径引用它，有效至该缓冲下次被复用
     * @return 形变后的新路径；无有效形变段或整圈校验失败时返回 {@code this}
     * @throws ArrayIndexOutOfBoundsException 当 {@code heights.length < segments().size()} 且需要逐段
     *                                         检查时抛出
     * @throws NullPointerException           当真正需要读取 {@code down}/{@code heights}/{@code buffer}
     *                                         而相应参数为 {@code null} 时抛出
     */
    public BeltPath2D withSag(Vec2 down, double[] heights, SagBuffer buffer) {
        if (segments.isEmpty()) return this;
        boolean changed = false;
        for (int i = 0; i < segments.size(); i++) {
            Segment span = segments.get(i);
            if (!(heights[i] > 0) || !span.isStraight()) {
                heights[i] = 0;
                continue;
            }
            heights[i] = limitSag(span, sagDirection(span, down), heights[i]);
            changed |= heights[i] > 0;
        }
        if (!changed) return this;

        buffer.begin(segments.size(), edges.size() + segments.size() * SAG_STEPS + 1);
        for (int i = 0; i < segments.size(); i++) {
            Segment span = segments.get(i);
            buffer.segmentEdge[i] = buffer.count;
            double height = heights[i];
            if (height > 0) {
                Vec2 direction = sagDirection(span, down);
                double scale = height / direction.length();
                buffer.offsetX[i] = direction.x() * scale;
                buffer.offsetY[i] = direction.y() * scale;
                // 每段不重复写终点，下一段的首点或闭环补点承担终点索引。
                for (int j = 0; j < SAG_STEPS; j++) {
                    double u = (double) j / SAG_STEPS;
                    double sag = sagProfile(u);
                    buffer.add(Math.fma(span.end().x() - span.start().x(), u, span.start().x()) + sag * buffer.offsetX[i],
                            Math.fma(span.end().y() - span.start().y(), u, span.start().y()) + sag * buffer.offsetY[i]);
                }
            } else {
                buffer.offsetX[i] = 0;
                buffer.offsetY[i] = 0;
                for (int j = span.firstEdge(); j < span.endEdge(); j++) {
                    Vec2 point = edges.get(j).start();
                    buffer.add(point.x(), point.y());
                }
            }
            buffer.bounds(i, span.end());
        }
        // 轮盘余隙逐段限制，整圈再检查绕向、自交与轮心包围。
        buffer.segmentEdge[segments.size()] = buffer.count;
        double renderLength = buffer.finish();
        double area = buffer.area;
        if (!Double.isFinite(renderLength) || !Double.isFinite(area) || Math.signum(area) != Math.signum(signedArea)
                || buffer.selfIntersects(heights, segments.size())) {
            Arrays.fill(heights, 0);
            return this;
        }
        for (Circle2D wheel : inputCircles) {
            if (!buffer.contains(wheel.x(), wheel.y())) {
                Arrays.fill(heights, 0);
                return this;
            }
        }
        return new BeltPath2D(inputCircles, orderedCircles, vertices, points, edges, arcs,
                pointContacts, renderLength, area, buffer.convex, reversedFromInput, segments, buffer);
    }

    /** 用采样弦长反解段内参数，点位和切向使用对应的解析直线、四次曲线或圆弧。 */
    private Sample sampleSag(double distance) {
        // 先定位弦，再找所属语义段，弦内距离线性反解为段内参数。
        int index = Arrays.binarySearch(sag.distance, 0, sag.count, distance);
        if (index < 0) index = -index - 2;
        int segmentIndex = Arrays.binarySearch(sag.segmentEdge, 0, segments.size(), index);
        if (segmentIndex < 0) segmentIndex = -segmentIndex - 2;
        Segment segment = segments.get(segmentIndex);
        int first = sag.segmentEdge[segmentIndex];
        int end = sag.segmentEdge[segmentIndex + 1];
        double fraction = (distance - sag.distance[index]) / (sag.distance[index + 1] - sag.distance[index]);
        double u = (index - first + fraction) / (end - first);
        Vec2 point, tangent;
        if (segment.arc() != null) {
            ArcContact arc = segment.arc();
            double angle = arc.startAngle() + arc.sweep() * u;
            point = u == 0 ? segment.start() : inputCircles.get(arc.wheelIndex()).pointAt(angle);
            tangent = Vec2.fromAngle(angle, 1).leftNormal().mul(Math.signum(arc.sweep()));
        } else if (sag.offsetX[segmentIndex] != 0 || sag.offsetY[segmentIndex] != 0) {
            double profile = sagProfile(u);
            double derivative = 32 * u * (1 - u) * (1 - 2 * u);
            double dx = segment.end().x() - segment.start().x();
            double dy = segment.end().y() - segment.start().y();
            point = new Vec2(segment.start().x() + u * dx + profile * sag.offsetX[segmentIndex],
                    segment.start().y() + u * dy + profile * sag.offsetY[segmentIndex]);
            tangent = new Vec2(dx + derivative * sag.offsetX[segmentIndex],
                    dy + derivative * sag.offsetY[segmentIndex]).normalized();
        } else {
            point = new Vec2(Math.fma(sag.x[index + 1] - sag.x[index], fraction, sag.x[index]),
                    Math.fma(sag.y[index + 1] - sag.y[index], fraction, sag.y[index]));
            tangent = segment.direction();
        }
        return new Sample(point, tangent, outwardNormal(tangent), index, distance);
    }

    /** 将形变路径上的点还原到段内参数，再通过同一张采样弦长表取累计距离。 */
    private double sagDistanceAt(Vec2 point) {
        double best = Double.POSITIVE_INFINITY, result = 0;
        for (int i = 0; i < segments.size(); i++) {
            Segment segment = segments.get(i);
            double u, x, y;
            ArcContact arc = segment.arc();
            if (arc == null) {
                // 形变与基础切向垂直，沿基础直线投影即可还原曲线参数。
                u = Math.min(1, Math.max(point.sub(segment.start()).dot(segment.direction()) / segment.baseLength(), 0));
                double profile = sagProfile(u);
                x = Math.fma(segment.end().x() - segment.start().x(), u, segment.start().x()) + profile * sag.offsetX[i];
                y = Math.fma(segment.end().y() - segment.start().y(), u, segment.start().y()) + profile * sag.offsetY[i];
            } else {
                Circle2D wheel = inputCircles.get(arc.wheelIndex());
                double angle = Math.atan2(point.y() - wheel.y(), point.x() - wheel.x());
                double swept = Math.signum(arc.sweep()) * (angle - arc.startAngle()) % (2 * Math.PI);
                if (swept < 0) swept += 2 * Math.PI;
                u = swept <= Math.abs(arc.sweep()) ? swept / Math.abs(arc.sweep())
                        : point.distance(segment.start()) <= point.distance(segment.end()) ? 0 : 1;
                double onArc = arc.startAngle() + u * arc.sweep();
                x = wheel.x() + wheel.radius() * Math.cos(onArc);
                y = wheel.y() + wheel.radius() * Math.sin(onArc);
            }
            if (u == 0 || u == 1) {
                Vec2 endPoint = u == 0 ? segment.start() : segment.end();
                x = endPoint.x();
                y = endPoint.y();
            }
            double dx = point.x() - x, dy = point.y() - y;
            double error = dx * dx + dy * dy;
            if (error < best) {
                best = error;
                int first = sag.segmentEdge[i], end = sag.segmentEdge[i + 1];
                double sample = first + u * (end - first);
                int chord = Math.min((int) sample, end - 1);
                result = Math.fma(sample - chord, sag.distance[chord + 1] - sag.distance[chord], sag.distance[chord]);
            }
        }
        return result;
    }

    /**
     * 形变路径的工作缓冲：采样坐标、弦长累计距离、段界、每段垂度偏移、段包围盒及闭环统计。
     *
     * <p>采样坐标、段界与累计距离使用基本类型数组，由 {@link #withSag} 内部按需扩容并覆写；
     * {@code new SagBuffer()} 只创建空壳，不预分配大数组。它供同一调用方逐帧复用，以减少
     * 分配与 GC；<b>调用方独占、非线程安全</b>，不要跨线程共享同一个缓冲。</p>
     *
     * <p><b>关键所有权约定：</b>{@link #withSag} 返回的形变路径直接引用本缓冲中的数组。
     * 本缓冲只要再次参与一次实际采样（即 {@code withSag} 进入缓冲写入阶段），旧形变路径的
     * 采样与查询就会静默改变而失效，详见 {@link #withSag} 的生命周期说明。因此“复用缓冲省分配”
     * 与“同时保留多个形变路径”不可兼得：若需同时持有旧形变路径，应为它保留独立的
     * {@code SagBuffer}，或先读取并保存所需的坐标/长度/采样结果。</p>
     */
    public static final class SagBuffer {
        private double[] x = {}, y = {}, distance = {};
        private double[] offsetX = {}, offsetY = {}, minX = {}, minY = {}, maxX = {}, maxY = {};
        private int[] segmentEdge = {};
        private int count;
        private double area;
        private boolean convex;

        private void begin(int segments, int capacity) {
            if (x.length < capacity) {
                x = new double[capacity];
                y = new double[capacity];
                distance = new double[capacity];
            }
            if (offsetX.length < segments) {
                offsetX = new double[segments];
                offsetY = new double[segments];
                minX = new double[segments];
                minY = new double[segments];
                maxX = new double[segments];
                maxY = new double[segments];
                segmentEdge = new int[segments + 1];
            }
            count = 0;
        }

        private void add(double px, double py) {
            x[count] = px;
            y[count] = py;
            distance[count] = count == 0 ? 0
                    : distance[count - 1] + Math.hypot(px - x[count - 1], py - y[count - 1]);
            count++;
        }

        private void bounds(int segment, Vec2 end) {
            minX[segment] = maxX[segment] = end.x();
            minY[segment] = maxY[segment] = end.y();
            for (int i = segmentEdge[segment]; i < count; i++) {
                minX[segment] = Math.min(minX[segment], x[i]);
                maxX[segment] = Math.max(maxX[segment], x[i]);
                minY[segment] = Math.min(minY[segment], y[i]);
                maxY[segment] = Math.max(maxY[segment], y[i]);
            }
        }

        /** 补齐闭环最后一条弦，求周长、绕向与凸性。 */
        private double finish() {
            add(x[0], y[0]);
            count--;
            area = 0;
            int sign = 0;
            convex = true;
            for (int i = 0; i < count; i++) {
                area += x[i] * y[i + 1] - x[i + 1] * y[i];
                int previous = i == 0 ? count - 1 : i - 1;
                double turn = cross(x[i] - x[previous], y[i] - y[previous],
                        x[i + 1] - x[i], y[i + 1] - y[i]);
                if (Math.abs(turn) > EPS) {
                    int next = turn > 0 ? 1 : -1;
                    convex &= sign == 0 || sign == next;
                    sign = next;
                }
            }
            area *= 0.5;
            return distance[count];
        }

        /** 检查涉及形变段的相交，先按段包围盒剔除，再检查非相邻弦。 */
        private boolean selfIntersects(double[] heights, int segments) {
            for (int a = 0; a < segments; a++) {
                if (heights[a] <= 0) continue;
                for (int b = 0; b < segments; b++) {
                    if (a == b || (b < a && heights[b] > 0)
                            || maxX[a] < minX[b] || maxX[b] < minX[a]
                            || maxY[a] < minY[b] || maxY[b] < minY[a]) continue;
                    for (int i = segmentEdge[a]; i < segmentEdge[a + 1]; i++) {
                        for (int j = segmentEdge[b]; j < segmentEdge[b + 1]; j++) {
                            int gap = Math.abs(i - j);
                            if (gap > 1 && gap < count - 1 && intersects(i, j)) return true;
                        }
                    }
                }
            }
            return false;
        }

        private boolean intersects(int i, int j) {
            if (Math.max(x[i], x[i + 1]) < Math.min(x[j], x[j + 1])
                    || Math.max(x[j], x[j + 1]) < Math.min(x[i], x[i + 1])
                    || Math.max(y[i], y[i + 1]) < Math.min(y[j], y[j + 1])
                    || Math.max(y[j], y[j + 1]) < Math.min(y[i], y[i + 1])) return false;
            double ax = x[i + 1] - x[i], ay = y[i + 1] - y[i];
            double bx = x[j + 1] - x[j], by = y[j + 1] - y[j];
            double dx = x[j] - x[i], dy = y[j] - y[i];
            return cross(ax, ay, dx, dy) * cross(ax, ay, dx + bx, dy + by) <= 0
                    && cross(bx, by, -dx, -dy) * cross(bx, by, ax - dx, ay - dy) <= 0;
        }

        private boolean contains(double px, double py) {
            boolean inside = false;
            for (int i = 0; i < count; i++) {
                if ((y[i] > py) != (y[i + 1] > py)
                        && px < x[i] + (x[i + 1] - x[i]) * (py - y[i]) / (y[i + 1] - y[i])) {
                    inside = !inside;
                }
            }
            return inside;
        }

        private static double cross(double ax, double ay, double bx, double by) {
            return ax * by - ay * bx;
        }
    }

    /**
     * 按累计弧长采样，超出周长的距离沿闭环回绕。
     *
     * <p>{@code arcLength} 必须有限，否则抛 {@link IllegalArgumentException}；负数与不小于周长的
     * 值按 {@code length()} 取模回绕到 {@code [0, length)}（形变路径按创建时的形变周长快照回绕）。
     * 基础路径在折线边上线性插值，切向取该边方向；形变路径先按采样弦表定位，再用对应的解析
     * 直线/四次曲线/圆弧计算点位与切向（因此形变路径的点位与切向比弦插值更精确，而 {@code arcLength}
     * 与 {@code edgeIndex} 对应弦表）。法线由 {@link #outwardNormal(Vec2)} 按闭环绕向给出。</p>
     *
     * <p>退化路径（没有可用边或长度不超过 {@code 1e-9}）返回固定样本：点位取基础折线首点
     * （无点时为 {@link Vec2#ZERO}），切向 {@link Vec2#UNIT_X}，法线 {@code (0, -1)}，索引 0，
     * 弧长 0。</p>
     *
     * <p>本方法返回的 {@code Sample.arcLength} 总是回绕后的路径内值 {@code [0, length())}；但
     * {@link Sample} 记录本身也可承载外部布局器（如 {@code BeltLinkLayout} 啮合段）的
     * {@code edgeIndex = -1}、未归一化弧长样本，详见 {@link Sample}。</p>
     *
     * @param arcLength 沿带路方向的累计弧长（米），必须有限；任意实数都会回绕
     * @return 采样结果不可变记录；基础路径的 {@code edgeIndex} 是基础边下标，形变路径的是弦下标
     * @throws IllegalArgumentException 当 {@code arcLength} 为 NaN 或无穷大时抛出
     */
    public Sample sampleAt(double arcLength) {
        if (!Double.isFinite(arcLength)) {
            throw new IllegalArgumentException("arcLength must be finite");
        }
        if (edges.isEmpty() || length <= EPS) {
            Vec2 point = points.isEmpty() ? Vec2.ZERO : points.get(0);
            return new Sample(point, Vec2.UNIT_X, new Vec2(0, -1), 0, 0);
        }
        double u = arcLength % length;
        if (u < 0) {
            u += length;
        }

        if (sag != null) return sampleSag(u);

        int lo = 0;
        int hi = edges.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (edges.get(mid).startDistance() <= u) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        Edge edge = edges.get(lo);
        double t = Math.min(1, Math.max(0, (u - edge.startDistance()) / edge.length()));
        Vec2 tangent = edge.direction();
        return new Sample(edge.pointAt(t), tangent, outwardNormal(tangent), lo, u);
    }

    /**
     * 估算给定点对应的累计弧长。
     *
     * <p>基础路径：把点分别投影到每条折线边并夹取到线段范围内，取欧氏误差最小的边，返回其
     * 累计距离 {@code startDistance + along}。形变路径：不是全局最近点投影，而是遍历各语义段，
     * 先按基础方向投影（直线段）或轮心极角（圆弧段）还原段内参数 {@code u}，求解析形变点到
     * {@code point} 的平方误差并选最小者，再以 {@code u} 在 32 步弦长表的距离列上线性插值；
     * 结果是近似值，适合 {@link #sampleAt(double)} 的往返换算，不应作为精确的最近点距离。</p>
     *
     * @param point 查询点（米），不能为 {@code null}；不校验有限性，含 NaN 的点不会胜过任何候选边，
     *              因此返回初始值 0
     * @return 估计的累计弧长（米）；基础路径无可用边时为构造时的初始值 0
     */
    public double distanceAt(Vec2 point) {
        if (sag != null) return sagDistanceAt(point);
        double best = Double.POSITIVE_INFINITY, distance = 0;
        for (Edge edge : edges) {
            double along = Math.max(0, Math.min(edge.length(), point.sub(edge.start()).dot(edge.direction())));
            double error = point.distance(edge.start().add(edge.direction().mul(along)));
            if (error < best) {
                best = error;
                distance = edge.startDistance() + along;
            }
        }
        return distance;
    }

    /**
     * 判断点是否严格位于闭环内部（射线法）。
     *
     * <p>基础路径对折线 {@code points} 做射线穿越计数；形变路径对 {@link SagBuffer} 当前的形变弦
     * 做同样判定，所以旧形变路径的返回值会随缓冲复用而改变。边界上的点可能返回 {@code false}，
     * 需要边界判定时请结合 {@link #distanceToBoundary(Vec2)}。不校验有限性，{@code null} 点抛
     * {@link NullPointerException}，含 NaN 的点返回 {@code false}。</p>
     *
     * @param point 查询点（米），不能为 {@code null}
     * @return 点位于闭环内部时返回 {@code true}；边界上或外部返回 {@code false}
     */
    public boolean containsPoint(Vec2 point) {
        if (sag != null) return sag.contains(point.x(), point.y());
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

    /**
     * 计算点到闭环边界的欧氏距离（米）。
     *
     * <p>对 {@link #edges()} 的每条边求点到线段的最近距离并取最小值：基础路径为折线与约 1° 弧弦的
     * 边界距离；形变路径按当前缓冲的形变弦计算（弦近似），因此不能反映弦间解析四次曲线的精确
     * 距离。边界上的点距离为 0（数值误差内）；退化到没有任何可用边时返回
     * {@link Double#POSITIVE_INFINITY}。不校验有限性。</p>
     *
     * @param point 查询点（米），不能为 {@code null}
     * @return 到当前闭环折线边界的最近距离（米）
     */
    public double distanceToBoundary(Vec2 point) {
        double best = Double.POSITIVE_INFINITY;
        for (Edge edge : edges()) {
            best = Math.min(best, distancePointSegment(point, edge.start(), edge.end()));
        }
        return best;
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

    private static List<Edge> buildEdges(List<Vec2> points) {
        List<Edge> result = new ArrayList<>(points.size());
        if (points.size() < 2) {
            return result;
        }
        double start = 0;
        for (int i = 0; i < points.size(); i++) {
            Vec2 a = points.get(i);
            Vec2 b = points.get((i + 1) % points.size());
            Vec2 direction = b.sub(a).normalized();
            double length = a.distance(b);
            if (length <= EPS) {
                continue;
            }
            result.add(new Edge(a, b, direction, length, start));
            start += length;
        }
        return result;
    }

    private static void addPoint(List<Vec2> points, Vec2 point) {
        if (points.isEmpty() || points.get(points.size() - 1).distance(point) > 1e-10) {
            points.add(point);
        }
    }

    private static double signedArea(List<Vec2> points) {
        double sum = 0;
        for (int i = 0; i < points.size(); i++) {
            Vec2 a = points.get(i);
            Vec2 b = points.get((i + 1) % points.size());
            sum += a.x() * b.y() - b.x() * a.y();
        }
        return sum / 2.0;
    }

    private static boolean isConvex(List<Vec2> points) {
        if (points.size() < 3) {
            return false;
        }
        int sign = 0;
        for (int i = 0; i < points.size(); i++) {
            Vec2 a = points.get(i);
            Vec2 b = points.get((i + 1) % points.size());
            Vec2 c = points.get((i + 2) % points.size());
            double cross = b.sub(a).cross(c.sub(b));
            if (Math.abs(cross) <= EPS) {
                continue;
            }
            int current = cross > 0 ? 1 : -1;
            if (sign == 0) {
                sign = current;
            } else if (sign != current) {
                return false;
            }
        }
        return true;
    }

    private static Tangent externalTangent(Circle2D a, Circle2D b, int side) {
        Vec2 delta = b.center().sub(a.center());
        double distance = delta.length();
        if (distance <= EPS) {
            return null;
        }
        Vec2 u = delta.div(distance);
        Vec2 right = u.rightNormal();
        double alpha = (a.radius() - b.radius()) / distance;
        if (Math.abs(alpha) >= 1 - 1e-12) {
            return null;
        }
        double beta = Math.sqrt(Math.max(0, 1 - alpha * alpha));
        Vec2 normal = u.mul(alpha).add(right.mul(side * beta));
        Vec2 tA = a.center().add(normal.mul(a.radius()));
        Vec2 tB = b.center().add(normal.mul(b.radius()));
        return new Tangent(tA, tB);
    }

}
