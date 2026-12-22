package cn.solarmoon.spark_core.physics.belt;

/**
 * 履带链节序号的输送相位：按客户端 tick 的实际主动轮位姿累计输送角，并把实测的轮角 / 接触入口角
 * 展开到连续分支，最终给出可直接作为 {@link BeltLinkLayout} 的 {@code entryLabel} 使用的标签（单位：节）。
 *
 * <p><b>单位与约定。</b>所有角度参数与内部角度状态均为弧度，{@code rawWheel} 是主动轮相对安装座的实际自转角
 * （通常由 {@code atan2} 得到，折回在 {@code (-π, π]}），{@code rawEntry} 是同一时刻实测的接触入口角
 * （在来源实现中为 {@code contact.startAngle() + rawWheel} 或凸包回退时对应的入口角），
 * {@code predictedDelta} 是按角速度与更新间隔预测的本 tick 轮角增量（弧度），只用于给实测轮角选择展开分支；
 * {@code partialTick} 是前后两个 tick 之间的插值比例（通常为 {@code [0, 1]}，本类不截断），
 * {@code radiusOverPitch} 是接触轮半径（米）/ 名义节距（米/节），{@code sign} 是接触扫角方向
 * （通常为 {@code Math.signum(contact.sweep())}：逆时针 {@code +1}、顺时针 {@code -1}）。
 * {@link #label} 的返回值单位是“节”（链节索引坐标），可为任意实数，不归一化到 {@code [0, count)}。</p>
 *
 * <p><b>角度展开。</b>实测角度会被 {@code atan2} 等折回到一圈之内，直接相减会在 {@code ±π} 处跳变。
 * 本类用 {@link #near(double, double)} 把每个新角度平移到与参考角（上一 tick 已展开的轮角 / 入口角）
 * 相差不超过 π 的同余分支，因此可跨多圈连续累加，也能正确处理反向旋转与快速转动。</p>
 *
 * <p><b>输送与断带冻结。</b>首个 {@link #advanceWheel} 只把轮角与输送角初始化为 {@code rawWheel}，
 * 不累加位移。此后每个正常 tick（上一 tick 与当前 tick 都未断带）按实际轮角差
 * {@code wheel - previousWheel} 累加输送角；{@code predictedDelta} 只参与展开分支的选择，
 * 不直接计入输送量。若当前 tick 或上一 tick 被标记为断带（{@code broken == true}），该 tick 不累加输送角，
 * 但轮角仍继续跟随实际位姿、入口角仍继续展开。因此断带开始的那一 tick 和恢复（{@code broken == false}）
 * 后的那一 tick 都不计入输送位移，之后从恢复 tick 的轮角位置继续累计——即“断带期间冻结输送角，
 * 修复后从冻结值继续”。</p>
 *
 * <p><b>首次接触锚定。</b>离屏或尚无有效接触时可以只调用 {@link #advanceWheel} 持续跟踪轮角与冻结状态，
 * 此时 {@link #hasEntry()} 为 {@code false}，尚无节序零点。首次拿到有效接触时，{@link #advance} 会自动
 * （或在已经单独推进过轮角的场景下由调用方显式调用 {@link #anchorEntry}）用该次接触的实际时刻建立零点：
 * 记录 {@code initialRelative = rawEntry - transportAt(rawWheel, partialTick)}，使该时刻的 {@link #label}
 * 为零，同时保留调用前已经累计的输送角。锚定之后 {@link #hasEntry()} 保持为 {@code true}。</p>
 *
 * <p><b>插值姿态。</b>{@link #label} 先在前 / 后 tick 的存储值之间按 {@code partialTick} 线性插值，
 * 再用传入的实际 {@code rawWheel} / {@code rawEntry} 修正到当前渲染姿态：入口角取与插值参考最近的展开分支，
 * 未断带时把插值输送角校正到“实际轮角相对预测轮角的偏差”。因此中间帧跟随实际位姿，
 * 而不是简单线性外推的预测角；当前 tick 断带时不做实际轮角修正。</p>
 *
 * <p><b>状态与线程。</b>实例持有可变相位状态，<b>非线程安全</b>：{@link #advance}、{@link #advanceWheel}、
 * {@link #anchorEntry} 会写入状态，必须在同一线程调用或由调用方外部同步；{@link #label}、{@link #hasEntry}
 * 只读，但同样不得与写调用并发。没有重置 API：需要重新建立相位（如换链、重载）时请创建新实例。
 * 本类零外部依赖，不持有路径、包络、渲染对象或时钟。</p>
 *
 * <p><b>来源与兼容性。</b>来自 Machine-Max {@code TrackBeltPhase}（提交 {@code e2efdfbd}），
 * 仅公开化、补充 Javadoc 并适配 Java 17；状态字段、运算顺序与全部行为保持原样。</p>
 */
public final class BeltLinkPhase {
    /** 上一/当前 tick 的实测主动轮自转角（弧度，已展开）。 */
    private double wheel;
    /** 再上一 tick 的展开轮角（弧度）。用于 partialTick 插值。 */
    private double previousWheel;
    /** 累计输送角（弧度）：仅在相邻两 tick 都未断带时按实际轮角差累加。 */
    private double transport;
    /** 上一 tick 的累计输送角（弧度）。 */
    private double previousTransport;
    /** 当前 tick 的接触入口角（弧度，已展开）。 */
    private double entry;
    /** 上一 tick 的接触入口角（弧度，已展开）。 */
    private double previousEntry;
    /** 锚定时记录的入口角相对输送角的偏移（弧度），使锚定时刻的标签为零。 */
    private double initialRelative;
    /** 是否已经用 {@link #advanceWheel} 初始化过轮角与输送角。 */
    private boolean wheelInitialized;
    /** 是否已经建立接触入口锚定（节序零点）。 */
    private boolean entryInitialized;
    /** 最近一次 {@link #advanceWheel} 收到的断带标志。 */
    private boolean broken;

    /**
     * 创建一个未初始化的相位状态。
     *
     * <p>构造后 {@link #hasEntry()} 为 {@code false}，轮角 / 输送角尚未建立；必须先调用
     * {@link #advanceWheel} 或 {@link #advance}，之后 {@link #label} 才有意义。</p>
     */
    public BeltLinkPhase() {
    }

    /**
     * 推进一个客户端 tick 并更新接触入口角（可见履带或本 tick 有有效接触时使用）。
     *
     * <p>先执行 {@link #advanceWheel(double, double, boolean)} 更新轮角、输送角与断带标志，然后：</p>
     * <ul>
     *   <li>若入口已经锚定：把新的 {@code rawEntry} 用 {@link #near(double, double)} 展开到与上一 tick
     *       存储的 {@code entry} 最近的 2π 同余分支，作为当前 tick 的入口角；</li>
     *   <li>若尚未锚定：等价于调用 {@code anchorEntry(rawWheel, rawEntry, 1f)}，即把本 tick 当作首次有效接触，
     *       以 {@code partialTick = 1}（tick 末的实际时刻）建立节序零点。</li>
     * </ul>
     *
     * <p>因此新实例的首次调用后，以相同参数调用 {@link #label} 且 {@code partialTick = 1} 会得到 0；
     * 若此前已通过 {@link #advanceWheel} 累计了一段离屏输送角，首次 {@code advance} 只锚定入口，
     * 不覆盖已累计的输送角。</p>
     *
     * @param rawWheel 当前 tick 实测的主动轮自转角（弧度，可折回一圈内）
     * @param rawEntry 当前 tick 实测的接触入口角（弧度，可折回一圈内）
     * @param predictedDelta 预测的本 tick 主动轮角增量（弧度），只用于展开分支选择；首次调用时被忽略
     * @param broken 当前 tick 是否处于断带 / 冻结（{@code true} 时不累加输送角）
     */
    public void advance(double rawWheel, double rawEntry, double predictedDelta, boolean broken) {
        advanceWheel(rawWheel, predictedDelta, broken);
        if (entryInitialized) {
            entry = near(rawEntry, entry);
        } else {
            anchorEntry(rawWheel, rawEntry, 1f);
        }
    }

    /**
     * 只推进轮角与输送状态，不需要包络或接触入口（离屏、尚无有效接触时逐 tick 调用）。
     *
     * <p>首次调用（新建实例后）把当前与上一 tick 的轮角、输送角全部初始化为 {@code rawWheel}，
     * 不读取 {@code predictedDelta}、不累加任何输送量，并记录 {@code broken}；{@link #hasEntry()} 不变。
     * 此后每次调用：</p>
     * <ol>
     *   <li>保存上一 tick 的轮角与输送角，并把 {@code previousEntry} 设为当前 {@code entry}；</li>
     *   <li>以预测增量给出展开参考：{@code wheel = near(rawWheel, wheel + predictedDelta)}，
     *       即把实测轮角平移到最接近“上一展开轮角 + 预测增量”的 2π 分支；</li>
     *   <li>仅当上一 tick 与当前 tick 都不是断带时，{@code transport += wheel - previousWheel}
     *       （实际展开轮角之差，弧度）；否则输送角保持原值。</li>
     * </ol>
     *
     * <p>无论是否断带，轮角都持续跟随实测值；从断带恢复为 {@code false} 的第一个 tick 因上一 tick
     * 仍为断带而不累加，下一 tick 才从恢复 tick 的轮角位置继续累加。本方法不修改入口角本身，
     * 只把 {@code previousEntry} 同步为当前 {@code entry}，供 {@link #label} 插值使用。</p>
     *
     * @param rawWheel 当前 tick 实测的主动轮自转角（弧度，可折回一圈内）
     * @param predictedDelta 预测的本 tick 主动轮角增量（弧度），只用于选择 2π 展开分支；首次调用时被忽略
     * @param broken 当前 tick 是否处于断带 / 冻结
     */
    public void advanceWheel(double rawWheel, double predictedDelta, boolean broken) {
        previousEntry = entry;
        if (!wheelInitialized) {
            wheel = previousWheel = transport = previousTransport = rawWheel;
            wheelInitialized = true;
        } else {
            previousWheel = wheel;
            previousTransport = transport;
            wheel = near(rawWheel, wheel + predictedDelta);
            if (!broken && !this.broken) {
                transport += wheel - previousWheel;
            }
        }
        this.broken = broken;
    }

    /**
     * 是否已经建立接触入口锚定（节序零点）。
     *
     * <p>新建实例为 {@code false}；首次调用 {@link #advance}（此前未锚定时）或调用
     * {@link #anchorEntry} 后变为 {@code true}，此后不会自动变回 {@code false}。
     * 该标志只表示零点是否建立，不表示当前包络或接触是否仍然有效。</p>
     *
     * @return 已锚定入口时为 {@code true}，否则为 {@code false}
     */
    public boolean hasEntry() {
        return entryInitialized;
    }

    /**
     * 用首次有效接触的实际时刻建立节序零点；不改写已累计的输送角。
     *
     * <p>把当前与上一 tick 的入口角都设为 {@code rawEntry}，并记录
     * {@code initialRelative = rawEntry - transportAt(rawWheel, partialTick)}，使锚定时刻
     * （以相同 {@code rawWheel}、{@code rawEntry}、{@code partialTick} 调用 {@link #label}）的返回值为 0。
     * 该偏移只取决于入口角与锚定时刻的输送角，不会重置或覆盖 {@code transport}。</p>
     *
     * <p>调用顺序通常为：本 tick 已调用 {@link #advanceWheel}（离屏跟踪期间也是如此），随后在首次拿到有效接触时
     * 调用本方法，{@code partialTick} 为该接触时刻在上一 tick 与本 tick 之间的比例，与之后渲染帧使用的
     * {@code partialTick} 同一口径。{@link #advance} 会在尚未锚定时自动以 {@code partialTick = 1} 调用本方法。
     * 设计用途是每个实例只在首次有效接触时调用一次；重复调用会以新的入口角 / 时刻重新定义零点
     * （不改已累计的输送角，也不把 {@link #hasEntry()} 改回 {@code false}）。</p>
     *
     * @param rawWheel 当前 tick 实测的主动轮自转角（弧度）；仅用于计算锚定时刻的输送角
     * @param rawEntry 首次有效接触的实测入口角（弧度，可折回一圈内）；直接作为当前与上一 tick 的入口角
     * @param partialTick 锚定时刻在上一 tick 与当前 tick 之间的插值比例（通常 {@code [0, 1]}，本类不截断）
     */
    public void anchorEntry(double rawWheel, double rawEntry, float partialTick) {
        entry = previousEntry = rawEntry;
        initialRelative = rawEntry - transportAt(rawWheel, partialTick);
        entryInitialized = true;
    }

    /**
     * 估计某一渲染时刻的实际输送角（弧度）：在前后 tick 的输送角之间按 {@code partialTick} 线性插值，
     * 若当前 tick 未断带，再补上实际轮角相对预测 / 插值轮角的偏差。
     *
     * <p>{@code expectedWheel = previousWheel + (wheel - previousWheel) * partialTick}；
     * {@code actualTransport = previousTransport + (transport - previousTransport) * partialTick}；
     * 仅当 {@code !broken} 时 {@code actualTransport += near(rawWheel, expectedWheel) - expectedWheel}。
     * 断带时输送角冻结，不补实际轮角修正。供 {@link #anchorEntry} 与 {@link #label} 共用。</p>
     */
    private double transportAt(double rawWheel, float partialTick) {
        double expectedWheel = previousWheel + (wheel - previousWheel) * partialTick;
        double actualTransport = previousTransport + (transport - previousTransport) * partialTick;
        if (!broken) {
            actualTransport += near(rawWheel, expectedWheel) - expectedWheel;
        }
        return actualTransport;
    }

    /**
     * 计算某渲染时刻相对节序零点的链节标签（单位：节），可直接作为 {@link BeltLinkLayout} 的
     * {@code entryLabel} 构造参数。
     *
     * <p>返回公式为
     * {@code sign * radiusOverPitch * (actualEntry - transportAt(rawWheel, partialTick) - initialRelative)}，
     * 其中：</p>
     * <ul>
     *   <li>{@code actualEntry = near(rawEntry, previousEntry + (entry - previousEntry) * partialTick)}：
     *       先在前 / 后 tick 存储的两个已展开入口角之间按 {@code partialTick} 线性插值，再把本帧实测的
     *       {@code rawEntry} 展开到与该插值参考最近的 2π 分支——因此跟随实际位姿，而非线性预测的入口角；</li>
     *   <li>{@code transportAt(rawWheel, partialTick)}：见其说明；未断带时用 {@code rawWheel} 修正轮角偏差，
     *       断带时输送角保持冻结值；</li>
     *   <li>{@code initialRelative}：首次锚定时记录的入口角相对输送角的偏移（弧度），使锚定时刻的标签为零。</li>
     * </ul>
     *
     * <p>相邻正常 tick 间实际轮角前进 {@code Δ} 弧度（且入口角不变，故输送角增加 {@code Δ}）时，
     * 标签变化 {@code -sign * radiusOverPitch * Δ} 节：{@code sign = +1}（逆时针）时随轮角前进而减小，
     * {@code sign = -1}（顺时针）时随轮角前进而增大。返回值是未归一化的实数，可随行驶不断增大或减小
     * （可为负），由 {@link BeltLinkLayout} 再按链节数取正模。首次 {@link #advance}（或等价锚定）
     * 使其为零的时刻，以相同参数、{@code partialTick = 1} 调用本方法返回 0。</p>
     *
     * <p><b>前提：</b>必须先建立入口锚定（{@link #hasEntry()} 为 {@code true}）。锚定前
     * {@code entry}/{@code previousEntry}/{@code initialRelative} 尚未建立，返回值没有物理意义。
     * 本方法只读内部状态，不推进 tick，但同样不得与其他写方法并发调用。</p>
     *
     * @param rawWheel 渲染时刻实测的主动轮自转角（弧度，可折回一圈内）
     * @param rawEntry 渲染时刻实测的接触入口角（弧度，可折回一圈内）
     * @param partialTick 相邻 tick 间的插值比例，通常 {@code [0, 1]}；本类不截断，超出时按同一线性公式外推
     * @param radiusOverPitch 接触轮半径（米）/ 名义节距（米/节），即每弧度对应的节数；物理上应为正，
     *                        本方法不做校验
     * @param sign 铺设 / 计数方向符号，通常为 {@code Math.signum(contact.sweep())}（逆时针 {@code +1}、
     *             顺时针 {@code -1}）；本方法不做校验
     * @return 链节标签 / 输送相位（单位：节）；未归一化，任意实数
     */
    public double label(double rawWheel, double rawEntry, float partialTick, double radiusOverPitch, double sign) {
        double actualEntry = near(rawEntry, previousEntry + (entry - previousEntry) * partialTick);
        return sign * radiusOverPitch * (actualEntry - transportAt(rawWheel, partialTick) - initialRelative);
    }

    /**
     * 把角度展开到与参考角最近的 2π 同余分支（角度去卷绕 / unwrap）。
     *
     * <p>返回 {@code angle + rint((reference - angle) / (2π)) * 2π}，即与 {@code angle} 相差 2π 的整数倍、
     * 且与 {@code reference} 的差落在约 {@code [-π, π]} 内的那个角；恰在 π 边界时 {@link Math#rint}
     * 按“四舍六入五成双”取偶整数倍。{@code reference} 不需要事先折回：结果分支跟随 {@code reference} 所在圈数，
     * 因此连续调用可跨任意多圈。纯函数，不读写任何实例状态。</p>
     *
     * @param angle 待展开的角度（弧度），通常为 {@code atan2} 的折回实测值
     * @param reference 参考角度（弧度），通常为上一 tick 已展开的状态值
     * @return 与 {@code angle} 同余、最接近 {@code reference} 的角度（弧度）；
     *         任一输入为 {@code NaN} 时返回 {@code NaN}，其它非有限输入按 IEEE 754 传播
     *         （例如 {@code angle} 为无穷大、{@code reference} 有限时得到 {@code NaN}），调用方应传有限角度
     */
    public static double near(double angle, double reference) {
        return angle + Math.rint((reference - angle) / (2 * Math.PI)) * (2 * Math.PI);
    }
}
