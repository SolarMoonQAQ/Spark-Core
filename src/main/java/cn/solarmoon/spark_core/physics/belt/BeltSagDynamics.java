package cn.solarmoon.spark_core.physics.belt;

/**
 * 履带垂度跟随的一阶低通混合系数（纯函数工具）。
 *
 * <p>本类只提供 {@link #blendFactor(double)} 与两个时间常量；它不保存垂度高度、段历史或包络，
 * 也不读取游戏时钟，不依赖 Minecraft / 渲染类型。调用方（客户端渲染或适配层）自行持有垂度缓冲，
 * 按如下方式逐次把当前高度向目标垂度推进：</p>
 * <pre>{@code
 * height += BeltSagDynamics.blendFactor(elapsedSeconds) * (targetHeight - height);
 * }</pre>
 *
 * <p><b>本类不是完整的垂度模拟器</b>：目标高度、限幅、支撑判定、历史段匹配与写回缓冲都由调用方负责。</p>
 *
 * <p><b>来源与兼容性。</b>由 Machine-Max {@code TrackBeltState.sagBlendFactor}（提交 {@code e2efdfbd}）
 * 单独抽出；常量 {@code TICK_SECONDS = 1.0 / 20.0} 与 {@code SAG_SECONDS = 0.15} 保持原值，
 * 并把 Java 21 的 {@code Math.clamp} 机械替换为等价的 Java 17 写法。State 的其余领域状态不在此类。</p>
 */
public final class BeltSagDynamics {
    /**
     * 名义客户端 tick 时长（秒），等于 {@code 1.0 / 20.0}（20 TPS）。
     *
     * <p>它同时是 {@link #blendFactor(double)} 对 {@code elapsedSeconds} 的钳制上限：
     * 无论两次更新之间实际隔了多久，单次混合量都不超过一个名义 tick 的系数，避免卡顿帧造成垂度一步跳变。</p>
     */
    public static final double TICK_SECONDS = 1.0 / 20.0;

    /**
     * 垂度跟随支撑变化的一阶低通时间常数（秒），等于 {@code 0.15}。
     *
     * <p>越大越慢、越平滑；一个名义 tick（{@link #TICK_SECONDS}）的混合比例约为 28.35%。</p>
     */
    public static final double SAG_SECONDS = 0.15;

    private BeltSagDynamics() {
    }

    /**
     * 计算一次垂度更新的低通混合系数（无量纲）：把经过时间钳制到 {@code [0, TICK_SECONDS]}
     * 后按一阶低通时间常数 {@link #SAG_SECONDS} 求“本步应走完的比例”。
     *
     * <p>公式：{@code -expm1(-clamp(seconds, 0, TICK_SECONDS) / SAG_SECONDS)}，
     * 等价于 {@code 1 - exp(-clamped / 0.15)}；使用 {@link Math#expm1} 以避免小参数下的精度损失。
     * 它不修改任何外部状态，只返回系数；典型用法见类说明。</p>
     *
     * <p>边界语义（与来源实现的 {@code Math.clamp(seconds, 0, 0.05)} 数值等价）：</p>
     * <ul>
     *   <li>{@code seconds <= 0}（包括 {@code -0.0}、负无穷）钳制为 {@code +0.0}，返回 {@code +0.0}；</li>
     *   <li>{@code seconds >= TICK_SECONDS}（包括 {@code +∞}）钳制为 {@code TICK_SECONDS}，
     *       返回最大值 {@code 1 - exp(-1/3) ≈ 0.28346868942621073}；</li>
     *   <li>在 {@code (0, TICK_SECONDS)} 内随 {@code seconds} 增大而增大（正常量级下严格递增），
     *       返回 {@code [0, 1 - exp(-1/3)]} 内的有限值；</li>
     *   <li>{@code seconds} 为 {@code NaN} 时返回 {@code NaN}（NaN 继续传播，不会当成 0 或上限）。</li>
     * </ul>
     *
     * @param seconds 距上一次垂度更新的经过时间（秒），例如帧间隔 {@code 1.0 / fps} 或一个名义 tick；
     *                通常非负，超出上限的部分被钳制
     * @return 本步混合比例（无量纲）：有限输入时在 {@code [0, 1 - exp(-1/3)]} 内，
     *         其中 {@code 0} 表示不移动、上限表示当前最多走完约 28.35% 的差值；{@code NaN} 输入返回 {@code NaN}
     */
    public static double blendFactor(double seconds) {
        // Java 17 等价于 Math.clamp(seconds, 0, TICK_SECONDS)：NaN 继续传播，-0.0 被 Math.max 归一为 +0.0。
        double clamped = Math.min(TICK_SECONDS, Math.max(0.0, seconds));
        return -Math.expm1(-clamped / SAG_SECONDS);
    }
}
