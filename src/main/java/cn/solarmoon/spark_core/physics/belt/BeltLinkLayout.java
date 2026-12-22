package cn.solarmoon.spark_core.physics.belt;

import cn.solarmoon.spark_core.physics.geometry.BeltPath2D;
import cn.solarmoon.spark_core.physics.geometry.Circle2D;
import cn.solarmoon.spark_core.physics.geometry.Vec2;

import java.util.List;
import java.util.Objects;

/**
 * 履带闭环的链节采样布局：把一条 {@link BeltPath2D} 包络和一个轮缘圆弧接触
 * 映射为 {@code count} 个链节样本。
 *
 * <p><b>模型。</b>{@code count} 是履带的持久化节数，{@code pitch} 是型号声明的每节长度（米）；
 * 两者都来自型号 / 存档数据，不随某一帧的包络快照变化，本类也不会按路径周长重新取整或改写它们。
 * 包络周长变化只体现在啮合段之外的节间距上：
 * <ul>
 *   <li><b>啮合段</b>：接触弧上链节保持固定角节距 {@code pitch / r}（弧度），
 *       {@code r} 为 {@code path.inputCircles().get(contact.wheelIndex()).radius()}（米）；</li>
 *   <li><b>剩余路径</b>：除啮合段外的自由路径弧长记为 {@code rest}（米），
 *       均分给 {@code count - engaged} 个非啮合节位，其中
 *       {@code engaged = contact.contactLength() / pitch}（单位：节，可为非整数）。</li>
 * </ul>
 * 啮合样本由本类直接解析轮缘得到，剩余路径样本委托 {@link BeltPath2D#sampleAt(double)}。
 * 两类样本的 {@link BeltPath2D.Sample#arcLength()} 口径不同：啮合样本的弧长是从接触弧起点量起的解析值
 * {@code start + u * pitch}，不按路径周长归一化（跨过路径弧长零点时可 {@code >= path.length()}）；
 * 只有委托 {@code sampleAt} 得到的非啮合样本，其 {@code arcLength} 才由路径归一化到
 * {@code [0, path.length())}。
 *
 * <p><b>坐标与单位。</b>长度单位为米，角度单位为弧度，与 {@link BeltPath2D} 一致。
 * 返回的采样点、切线与法线都在包络所在的二维平面内；本类不做三维映射、轮轴自转、帧间插值、
 * 渲染缩放或垂度计算，也不持有任何 Minecraft / 渲染类型。</p>
 *
 * <p><b>节距与 entryLabel。</b>{@code entryLabel} 是节序零点的标签，单位是“节”（链节索引坐标，
 * 可为任意有限实数，不要求是整数或已归一化）。{@link #sample(int)} 对 {@code index - entryLabel}
 * 关于 {@code count} 取正模，因此标签增加 1 等价于沿带路前进一节；典型值是
 * {@link BeltLinkPhase#label(double, double, float, double, double)} 的输出。</p>
 *
 * <p><b>构造校验与有效性。</b>构造函数只拒绝缺失或不在定义域内的参数
 * （见 {@link #BeltLinkLayout(BeltPath2D, BeltPath2D.ArcContact, int, double, double)}），
 * 不会因为包络“排不下”而抛异常：例如全圆接触（{@code rest = 0}）、零长退化接触
 * （{@code engaged = 0}）或包络过短 / 节数过多（{@code engaged >= count}）都会成功构造，
 * 但 {@link #isValid()} 返回 {@code false}。调用方必须先检查 {@code isValid()}，
 * 再使用 {@link #spacing()}、{@link #spacing(BeltPath2D.Sample)} 或 {@link #sample(int)}。</p>
 *
 * <p><b>不可变性与线程。</b>实例构造后自身没有可变字段，也不修改传入的路径或接触对象，
 * 供多个线程同时只读访问是安全的。但本类不复制底层 {@code path}：若传入的是
 * {@link BeltPath2D#withSag(Vec2, double[], BeltPath2D.SagBuffer)}
 * 返回的形变路径，该路径引用调用方独占且非线程安全的 {@code SagBuffer}，缓冲被复用后旧路径的几何会变化，
 * 而本类缓存的 {@code start/end/rest/engaged} 仍是构造时的值，二者将不再一致。
 * 调用方必须保证布局使用期间底层路径不再变化，并且不要把带可变缓冲的形变路径交给多个线程
 * （或后续修改缓冲）同时使用。</p>
 *
 * <p><b>来源与兼容性。</b>外层算法来自 Machine-Max {@code TrackBeltLayout}（提交 {@code e2efdfbd}），
 * 保留了有效输入下的全部数值语义；差异仅为公开化、补充参数校验与 Javadoc、适配 Java 17。
 * 嵌套的渲染帧插值器与渲染常量不在公共层。</p>
 */
public final class BeltLinkLayout {
    /** 接触弧长（米）与 |sweep| × 半径 允许的一致性容差（相对值）。 */
    private static final double CONTACT_LENGTH_RELATIVE_TOLERANCE = 1e-9;
    /** 全长有效性判定中剩余自由路径的严格下限（米），与来源实现一致。 */
    private static final double MIN_FREE_PATH = 1e-8;

    private final BeltPath2D path;
    private final BeltPath2D.ArcContact contact;
    private final int count;
    private final double pitch;
    private final double entryLabel;
    /** 啮合节数 {@code contactLength / pitch}（单位：节，可为非整数）。 */
    private final double engaged;
    /** 接触弧首点在路径上的累计弧长（米）。 */
    private final double start;
    /** 接触弧末点在路径上的累计弧长（米）。 */
    private final double end;
    /** 未被接触弧覆盖、供其余链节均分的自由路径长度（米）。 */
    private final double rest;

    /**
     * 以给定包络、接触弧、节数、节距与节序零点构造布局，并缓存由路径算出的啮合 / 自由段长度。
     *
     * <p>构造只做结构校验，不判断布局在几何上是否可行；后者由 {@link #isValid()} 报告。
     * 合法的几何接触可直接取 {@link BeltPath2D#wheelContact(int)} 或 {@link BeltPath2D#arcs()} 的元素；
     * 也允许把基础路径得到的接触与 {@code 同一轮组的} {@link BeltPath2D#withSag} 形变路径搭配
     * （形变路径保留相同的输入圆），这正是调用方先按形变路径求接触弧长再判断有效性的用法。</p>
     *
     * @param path 闭合履带包络路径，必须非空且具有有限、为正的 {@link BeltPath2D#length()}；
     *             通常为 {@code BeltPath2D.build}/{@code convexFallback} 的结果，或调用方独占缓冲的形变路径
     * @param contact 某一轮的圆弧接触，必须非空并满足以下结构契约（违反时抛出 {@link IllegalArgumentException}，
     *                消息以 {@code contact.} 开头指出具体字段）：
     *                <ul>
     *                  <li>{@code wheelIndex} 在 {@code [0, path.inputCircles().size())} 内；</li>
     *                  <li>{@code contactPoints} 非空且每个点坐标有限；非退化接触（{@code sweep != 0}）
     *                      至少要有两个点；</li>
     *                  <li>{@code startAngle}、{@code sweep} 有限，{@code contactLength} 有限且 {@code >= 0}；</li>
     *                  <li>退化点接触必须同时满足 {@code sweep == 0} 与 {@code contactLength == 0}；
     *                      非退化接触必须满足 {@code sweep != 0} 且 {@code contactLength > 0}
     *                      （{@code sweep} 可为负，表示顺时针接触弧，负扫角同样合法），且
     *                      {@code contactLength} 与
     *                      {@code |sweep| × path.inputCircles().get(wheelIndex).radius()} 的差不超过
     *                      {@code 1e-9 × max(1, contactLength)} 米。</li>
     *                </ul>
     *                构造函数不检查 {@code contactPoints} 是否确实落在该圆 / 该路径上，也不要求
     *                {@code contact} 是 {@code path.arcs()} 的同一个对象；调用方应传入真实接触
     *                （{@code wheelContact} / {@code arcs()} 的产物，或与其对应的形变路径搭配）。
     * @param count 闭环持久化链节数，必须 {@code >= 1}；不会按路径长度重新取整。允许 1，但真实履带通常远大于 1
     * @param pitch 型号声明的名义节长（米），必须有限且 {@code > 0}；不要求等于 {@code path.length() / count}
     * @param entryLabel 节序零点标签（单位：节），必须有限；可为任意实数、负数或超出 {@code count}，
     *                   采样时按 {@code count} 正模回绕
     * @throws NullPointerException {@code path} 或 {@code contact} 为 {@code null}
     * @throws IllegalArgumentException {@code count < 1}；{@code pitch} 非有限或 {@code <= 0}；
     *                                  {@code entryLabel} 非有限；{@code path.length()} 非有限或 {@code <= 0}；
     *                                  或 {@code contact} 不满足上述结构契约
     */
    public BeltLinkLayout(BeltPath2D path, BeltPath2D.ArcContact contact, int count,
                          double pitch, double entryLabel) {
        this.path = Objects.requireNonNull(path, "path must not be null");
        this.contact = Objects.requireNonNull(contact, "contact must not be null");
        if (count < 1) {
            throw new IllegalArgumentException("count must be >= 1: " + count);
        }
        if (!Double.isFinite(pitch) || !(pitch > 0)) {
            throw new IllegalArgumentException("pitch must be finite and > 0: " + pitch);
        }
        if (!Double.isFinite(entryLabel)) {
            throw new IllegalArgumentException("entryLabel must be finite: " + entryLabel);
        }
        double pathLength = path.length();
        if (!Double.isFinite(pathLength) || !(pathLength > 0)) {
            throw new IllegalArgumentException("path must have a finite positive length: " + pathLength);
        }
        validateContact(contact);

        this.count = count;
        this.pitch = pitch;
        this.entryLabel = entryLabel;
        List<Vec2> points = contact.contactPoints();
        start = path.distanceAt(points.get(0));
        end = path.distanceAt(points.get(points.size() - 1));
        double covered = positive(end - start, pathLength);
        if (Math.abs(contact.sweep()) > Math.PI * 2 - 1e-8) {
            // 全圆接触（含近似全圆）：整条路径都属于啮合段，自由路径按 0 计。
            covered = pathLength;
        }
        rest = pathLength - covered;
        engaged = contact.contactLength() / pitch;
    }

    /**
     * 校验接触弧的结构定义域；只检查自洽性，不检查它与路径的几何归属。
     */
    private void validateContact(BeltPath2D.ArcContact contact) {
        List<Vec2> points = contact.contactPoints();
        if (points.isEmpty()) {
            throw new IllegalArgumentException("contact.contactPoints must not be empty");
        }
        for (int i = 0; i < points.size(); i++) {
            Vec2 point = points.get(i);
            if (point == null || !point.isFinite()) {
                throw new IllegalArgumentException("contact.contactPoints[" + i + "] must be finite");
            }
        }
        List<Circle2D> circles = path.inputCircles();
        if (contact.wheelIndex() < 0 || contact.wheelIndex() >= circles.size()) {
            throw new IllegalArgumentException("contact.wheelIndex out of range [0, " + circles.size()
                    + "): " + contact.wheelIndex());
        }
        if (!Double.isFinite(contact.startAngle())) {
            throw new IllegalArgumentException("contact.startAngle must be finite: " + contact.startAngle());
        }
        if (!Double.isFinite(contact.sweep())) {
            throw new IllegalArgumentException("contact.sweep must be finite: " + contact.sweep());
        }
        double length = contact.contactLength();
        if (!Double.isFinite(length) || length < 0) {
            throw new IllegalArgumentException("contact.contactLength must be finite and >= 0: " + length);
        }
        boolean zeroSweep = contact.sweep() == 0;
        if (zeroSweep || length == 0) {
            if (!(zeroSweep && length == 0)) {
                throw new IllegalArgumentException("contact.sweep and contact.contactLength must both be zero "
                        + "for a degenerate point contact; a non-degenerate arc requires sweep != 0 and "
                        + "contactLength > 0 (sweep may be negative): sweep=" + contact.sweep()
                        + ", contactLength=" + length);
            }
            return;
        }
        if (points.size() < 2) {
            throw new IllegalArgumentException("contact.contactPoints must contain at least 2 points "
                    + "for a non-degenerate arc: " + points.size());
        }
        double radius = circles.get(contact.wheelIndex()).radius();
        double expected = Math.abs(contact.sweep()) * radius;
        double tolerance = CONTACT_LENGTH_RELATIVE_TOLERANCE * Math.max(1.0, length);
        if (Math.abs(length - expected) > tolerance) {
            throw new IllegalArgumentException("contact.contactLength is inconsistent with |sweep| * radius: "
                    + "contactLength=" + length + ", |sweep| * radius=" + expected);
        }
    }

    /**
     * 返回构造时声明的闭环链节数（持久化节数）。
     *
     * <p>该值只取自构造参数，不由路径周长推导，也不会因布局是否有效而改变。
     * 按材料节号遍历时应使用 {@code 0 <= index < count()}；{@link #sample(int)} 对范围外的索引按
     * {@code count} 周期回绕，二者在标签对齐后等价。</p>
     *
     * @return 链节数，始终 {@code >= 1}
     */
    public int count() {
        return count;
    }

    /**
     * 判断当前路径与接触弧能否排出一条闭合履带。
     *
     * <p>以下三个条件同时成立才返回 {@code true}（与来源实现逐项一致）：
     * <ul>
     *   <li>剩余自由路径 {@code rest > 1e-8} 米；</li>
     *   <li>啮合节数 {@code engaged > 0}，即接触长度为正；</li>
     *   <li>{@code engaged < count}，即自由路径至少分到一个链节位（{@code count - engaged > 0}）。</li>
     * </ul>
     *
     * <p>因此全圆接触（{@code |sweep|} 超过 {@code 2π - 1e-8}，剩余路径按 0 计）恒为 {@code false}；
     * 退化零长点接触（{@code sweep = contactLength = 0}，故 {@code engaged = 0}）为 {@code false}；
     * 包络过短或节距过小导致 {@code engaged >= count} 时为 {@code false}；
     * 剩余路径只有不超过 {@code 1e-8} 米的数值残量时也为 {@code false}。
     * 这些都只是本方法的判定结果，构造时不会抛出异常。</p>
     *
     * <p>当返回 {@code false} 时，{@link #spacing()}、{@link #spacing(BeltPath2D.Sample)} 与
     * {@link #sample(int)} 的结果没有几何契约保证（可能出现 NaN、无下限的间距或底层路径异常）；
     * 调用方应先检查本方法再采样，或在调用方自己的回退路径（如撤销垂度）后重新构造布局并再次检查。</p>
     *
     * @return 当前布局可用于采样时为 {@code true}；否则为 {@code false}
     */
    public boolean isValid() {
        return rest > MIN_FREE_PATH && engaged < count && engaged > 0;
    }

    /**
     * 返回面向非啮合段的统一节间距（米）：{@code max(pitch, rest / (count - engaged))}。
     *
     * <p>当自由路径足够长时，它等于非啮合段实际均分的弧长节距；当包络偏短
     * （{@code rest / (count - engaged) < pitch}）时被名义 {@code pitch} 托底，
     * 因此可能大于自由路径实际能提供的均分间距。本方法不接收样本，对啮合段和非啮合段返回同一个值。</p>
     *
     * <p>注意与 {@link #spacing(BeltPath2D.Sample)} 的差别（来源实现即如此）：后者对啮合样本返回
     * {@code pitch}，对非啮合样本直接返回 {@code rest / (count - engaged)}，没有 {@code pitch} 下限。
     * 因此包络偏短时，{@code spacing()} 可能大于非啮合样本的 {@code spacing(sample)}；
     * 调用方若需要逐节长度，应使用带样本的重载。</p>
     *
     * <p>仅在 {@link #isValid()} 为 {@code true} 时有定义；此时结果 {@code >= pitch}。
     * 正常参数下为有限值；若 {@code count - engaged} 极小到使 {@code rest / (count - engaged)}
     * 上溢，则按 IEEE 754 得到 {@code +Infinity}，本类不做额外的溢出保护。</p>
     *
     * @return 节间距（米），有效布局下不小于 {@code pitch}（极端上溢时为 {@code +Infinity}）
     */
    public double spacing() {
        return Math.max(pitch, rest / (count - engaged));
    }

    /**
     * 按样本来源返回节间距（米）。
     *
     * <p>啮合段样本（{@code sample.edgeIndex() == -1}，由 {@link #sample(int)} 解析轮缘得到）
     * 返回名义节长 {@code pitch}；其余样本返回自由路径的均分弧长
     * {@code rest / (count - engaged)}（米/节）。与无参 {@link #spacing()} 不同，本方法对非啮合样本
     * 不设 {@code pitch} 下限：包络偏短时其返回值可小于 {@code pitch}，这正是“周长变化只改变
     * 啮合段之外的节间距”的体现。判定只看 {@code edgeIndex == -1}，不检查样本是否真的来自本布局。</p>
     *
     * <p>仅在 {@link #isValid()} 为 {@code true} 时有定义；此时啮合样本恰为 {@code pitch}（米），
     * 非啮合样本为正数（极端参数下 {@code rest / (count - engaged)} 可能上溢为 {@code +Infinity}）。
     * 无效布局下可能得到负数、{@code NaN} 或无穷，调用方不应依赖。</p>
     *
     * @param sample 本布局 {@link #sample(int)} 返回的样本（非 {@code null}）
     * @return 该样本所在段的节间距（米）
     * @throws NullPointerException {@code sample} 为 {@code null}
     */
    public double spacing(BeltPath2D.Sample sample) {
        Objects.requireNonNull(sample, "sample must not be null");
        return sample.edgeIndex() == -1 ? pitch : rest / (count - engaged);
    }

    /**
     * 采样标签序号 {@code index} 对应的链节样本。
     *
     * <p>令 {@code u = positive(index - entryLabel, count)}，即把 {@code index - entryLabel} 对
     * {@code count} 取正模到 {@code [0, count)}；{@code u} 是从节序零点沿铺设方向量到该节的节位坐标：</p>
     * <ul>
     *   <li><b>啮合段（{@code u < engaged}）</b>：链节位于接触轮缘上，角度为
     *       {@code angle = contact.startAngle() + signum(contact.sweep()) * u * pitch / r}（弧度），
     *       其中 {@code r} 为 {@code contact.wheelIndex()} 对应输入圆的半径（米）。
     *       返回的 {@code point} 是该轮缘点；{@code normal} 为从轮心指向该点的单位径向（轮外侧）；
     *       {@code tangent = normal.leftNormal().mul(signum(sweep))}，即沿铺设方向的单位切线
     *       （逆时针接触为 +1，顺时针为 -1）；{@code edgeIndex} 固定为哨兵值 {@code -1}；
     *       {@code arcLength = start + u * pitch}（米），其中 {@code start} 是接触弧首点在路径上的距离。
     *       这是从接触弧起点沿啮合弧解析累加的“接触段弧长”，<b>不保证归一化到
     *       {@code [0, path.length())}</b>：当接触弧跨过路径弧长零点（{@code start} 靠近路径末端、
     *       {@code end} 回绕到前端）时，该值可以大于等于 {@code path.length()}；本类对啮合样本返回该解析值，
     *       不做取模。只有非啮合样本经 {@link BeltPath2D#sampleAt(double)} 返回的 {@code arcLength}
     *       才按路径周长归一化到 {@code [0, path.length())}。
     *       相邻啮合链节的圆心角步距恒为 {@code pitch / r} 弧度，与包络周长无关。</li>
     *   <li><b>非啮合段（{@code u >= engaged}）</b>：链节沿自由路径按弧长均匀分布，位置为
     *       {@code end + rest * (u - engaged) / (count - engaged)}（米），直接返回
     *       {@code path.sampleAt(该位置)}：{@code edgeIndex} 为基础折线边的非负下标，
     *       {@code arcLength} 为路径累计弧长（米），已由路径按周长归一化到 {@code [0, path.length())}，
     *       切线 / 法线由路径给出。</li>
     * </ul>
     *
     * <p><b>周期性与标签。</b>结果只取决于 {@code index - entryLabel} 对 {@code count} 的正模，
     * 因此 {@code index} 可为负数或超过 {@code count}；标签每隔 {@code count} 个序号回到同一材料节
     * （浮点足够精确时逐位一致；索引或 {@code entryLabel} 极大使差值超出 double 精确整数范围时会有舍入误差，
     * 相差整整 {@code count} 的标签也可能因此不逐位相同）。把 {@code entryLabel} 增加 {@code count}
     * 等价于整圈换一个遍历起点，不改变零点的物理位置。</p>
     *
     * <p><b>前提与异常。</b>正常情况下应仅在 {@link #isValid()} 为 {@code true} 时调用；无效布局
     * （例如全圆接触或 {@code engaged >= count}）可能返回重复 / 退化样本，或在个别组合中把非有限弧长
     * 传给 {@link BeltPath2D#sampleAt(double)} 而抛出 {@link IllegalArgumentException}。
     * 正常参数的有效布局下，本方法对任意 {@code int} 索引都返回一个样本；极端参数若使内部弧长计算
     * 溢出为非有限值，底层路径仍可能抛出 {@link IllegalArgumentException}，本类不做额外保护。
     * 本方法不修改布局。</p>
     *
     * @param index 链节标签序号（单位：节）；任意 {@code int}，按 {@code count} 周期回绕。常规遍历取
     *              {@code 0..count()-1}；是否对齐材料节号由调用方通过 {@code entryLabel} 决定
     * @return 新建的不可变 {@link BeltPath2D.Sample}，永不返回 {@code null}（在 {@code isValid()} 前提下）；
     *         啮合样本的 {@code arcLength} 为未归一化的接触段解析弧长，非啮合样本的为路径归一化弧长
     * @throws IllegalArgumentException 计算出的采样弧长非有限时（无效布局或极端溢出），
     *                                  由底层 {@link BeltPath2D#sampleAt(double)} 抛出
     */
    public BeltPath2D.Sample sample(int index) {
        double u = positive(index - entryLabel, count);
        if (u < engaged) {
            Circle2D circle = path.inputCircles().get(contact.wheelIndex());
            double sign = Math.signum(contact.sweep());
            double angle = contact.startAngle() + sign * u * pitch / circle.radius();
            Vec2 normal = Vec2.fromAngle(angle, 1);
            return new BeltPath2D.Sample(circle.pointAt(angle), normal.leftNormal().mul(sign),
                    normal, -1, start + u * pitch);
        }
        return path.sampleAt(end + rest * (u - engaged) / (count - engaged));
    }

    /**
     * 对任意实数取正模：返回 {@code value % period}，为负时加一个 {@code period}。
     *
     * <p>与来源实现的私有辅助函数一致；{@code period} 在这里恒为 {@code count > 0}。
     * 仅用于节位 / 弧长回绕，不对外公开。</p>
     */
    private static double positive(double value, double period) {
        double result = value % period;
        return result < 0 ? result + period : result;
    }
}
