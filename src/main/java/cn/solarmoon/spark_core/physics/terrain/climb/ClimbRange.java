/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.common.mech.part.ClimbRange，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原类的 Java 17/1.20.1 适配副本；修改前必须与 Machine-Max 原副本同步核对，不得静默改变算法、字段顺序、数值常量或边界语义。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import net.minecraft.core.BlockPos;

import java.util.Set;
import java.util.function.ToDoubleFunction;

/**
 * 表示一个物理步内的可爬高度范围，并提供按方块列收集可爬方块坐标的工具。
 *
 * <p><b>职责边界。</b>本类只根据调用方提供的列顶高函数计算「哪些方块位于可攀爬的连续地表列内」，
 * 不读取世界、不修改 Bullet 碰撞/接触、也不直接驱动零件；把收集到的坐标用于虚拟立面或抬升，
 * 由消费方（适配层/接触处理）自行完成。</p>
 *
 * <p><b>坐标与单位。</b>方块列用世界方块坐标 {@code (x, z)} 的整数列定位；方块 Y 为整数方块坐标；
 * {@code bottomY}、{@code stepHeight} 与列顶高均为世界 Y，单位为米（1 方块 = 1 米）。
 * 向下搜索支撑面的留量为 {@link #SEARCH_BELOW} 米，只影响从哪个方块开始检查，
 * 不改变允许攀爬的高度上限。</p>
 *
 * <p><b>算法现状（照搬 Machine-Max）。</b></p>
 * <ul>
 *   <li>从 {@code firstBlockY(bottomY) = floor(bottomY - 0.1f)} 的方块开始，沿同一列向上逐格调用
 *       {@code topAt}。</li>
 *   <li>列顶高必须有限且严格高于 {@code bottomY - 0.1f}；一旦遇到非有限顶高（空格/非地表）立即结束扫描，
 *       不把该位置及其上方视为地表。</li>
 *   <li>任一格的顶高满足 {@code top - bottomY > stepHeight}，或落到 {@code bottomY - 0.1f} 或以下时，
 *       整列都不可爬并直接返回（包括此前已检查通过的低格）；恰好等于 {@code stepHeight}、
 *       或严格高于 {@code bottomY - 0.1f} 的独立低格仍然允许。</li>
 *   <li>只有整列都通过检查后，才把从起始格到结束格之前的连续 {@link BlockPos} 写入结果集合；
 *       因此超高墙的下半部分不会单独触发抬升。</li>
 * </ul>
 *
 * <p><b>边界与异常现状。</b>本类不校验参数是否为有限值：</p>
 * <ul>
 *   <li>{@code stepHeight < 0f} 表示禁用，直接不收集任何方块；{@code -0.0f} 不小于 0，不视为禁用。</li>
 *   <li>{@code stepHeight} 为 {@link Float#NaN} 时，禁用检查与「超出步高」比较都为 {@code false}，
 *       实际效果是除支撑面下界外不再限制上升高度；列仍会在第一个非有限顶高处结束。</li>
 *   <li>{@code bottomY} 为 {@link Float#NaN} 时，{@code firstBlockY} 返回 0，支撑面下界比较
 *       （{@code top <= NaN}）与高度差比较（{@code NaN > stepHeight}）均为 {@code false}，
 *       从 Y=0 开始直到第一个非有限顶高之前的有限列都会被收集。</li>
 *   <li>{@code topAt} 或 {@code result} 为 {@code null} 时不做前置校验，在首次解引用时抛出
 *       {@link NullPointerException}；{@code topAt} 抛出的异常会原样传播。</li>
 *   <li>扫描过程中 {@code topAt} 抛出异常时，当前列不会写入结果；之前已经完整通过的列保留在结果集合中。</li>
 * </ul>
 *
 * <p><b>线程与一致性。</b>本 record 字段不可变、无内部可变状态；线程安全性完全取决于调用方传入的
 * {@code topAt} 与 {@code result}。{@code topAt} 通常读取物理线程的地形快照，因此实际调用应在物理线程进行；
 * 跨多次调用它并不构成事务快照，列扫描期间世界/快照可能变化。{@code topAt} 每次回调收到的是独立分配的不可变
 * {@link BlockPos}，回调可以安全保存；回调必须同步返回，不得为 {@code null} 结果之外的任何副作用依赖本类。</p>
 *
 * @param bottomY    零件当前最低点的世界 Y 高度，单位为米
 * @param stepHeight 允许攀爬的最大高度，单位为米；负值表示禁用攀爬，NaN 不限制高度（见类说明）
 */
public record ClimbRange(float bottomY, float stepHeight) {
    /** 向下搜索留量：支撑面搜索从 {@code bottomY} 下方该距离所在的方块开始，单位为米。 */
    private static final float SEARCH_BELOW = 0.1f;

    /**
     * 计算脚下支撑面搜索所从属的首个方块 Y 坐标。
     *
     * <p>实现为 {@code (int) Math.floor(bottomY - SEARCH_BELOW)}：先按 float 减去 {@link #SEARCH_BELOW}，
     * 再向负无穷取整。负的世界高度因此落在正确的方块格内（例如 {@code -0.00004f} 得到 {@code -1}）。</p>
     *
     * <p>非有限输入沿用 Java 浮点转 int 的饱和规则：{@code NaN} 返回 {@code 0}，
     * 正无穷返回 {@link Integer#MAX_VALUE}，负无穷返回 {@link Integer#MIN_VALUE}；
     * 本方法不做额外校验。</p>
     *
     * @param bottomY 零件当前最低点的世界 Y 高度，单位为米
     * @return 向下保留 {@link #SEARCH_BELOW} 米搜索距离后所在方块的整数 Y 坐标
     */
    public static int firstBlockY(float bottomY) {
        return (int) Math.floor(bottomY - SEARCH_BELOW);
    }

    /**
     * 从支撑面开始检查连续方块列，并在整列均可攀爬时写入结果集合。
     *
     * <p>{@code topAt} 返回方块顶面的世界高度（单位为米）；遇到空格或非地表方块时应返回非有限数
     * （通常为 {@link Double#NaN}）。扫描不比较相邻格的顶高大小、也不要求顶高随 Y 严格递增或单调：
     * 每一格独立满足「顶高有限、严格高于 {@code bottomY - 0.1f}、且 {@code top - bottomY <= stepHeight}」
     * 才继续向上检查下一格。遇到非有限顶高时结束向上扫描，并保留此前已通过检查的低格作为候选结果。</p>
     *
     * <p><b>整列全有或全无。</b>从起始格到首个非有限顶高之前的任意一格，只要满足
     * {@code top <= bottomY - 0.1f}（支撑面下界不成立）或 {@code top - bottomY > stepHeight}（超出步高），
     * 整列立即放弃并直接返回：包括此前已经检查通过的低格在内，都不会加入结果。只有从起始格到首个非有限顶高
     * 之前的全部格都满足上述条件时，这些连续方块位置才一次性写入结果集合。</p>
     *
     * <p>扫描从 {@code new BlockPos(x, firstBlockY(bottomY), z)} 开始，逐格 {@link BlockPos#above()}。
     * 结束条件是首次遇到非有限顶高（正常结束），或某格顶高 {@code > bottomY + stepHeight}（整列放弃并返回）。
     * 正常结束后，结果集合会收到 {@code [firstY, lastFiniteY]} 区间内的全部连续方块位置。
     * 添加操作只在整列通过检查后发生。</p>
     *
     * <p><b>调用约束与异常。</b>调用方应提供非空的 {@code topAt} 与 {@code result}；本方法不做前置校验：
     * {@code topAt} 为 {@code null} 时首次调用即抛出 {@link NullPointerException}；{@code result} 为 {@code null} 时
     * 只有整列通过、实际执行 {@code add} 才会抛出 {@link NullPointerException}（列被放弃或首格即非有限时不抛出）。
     * {@code topAt} 抛出的运行时异常原样传播，当前列尚未写入结果。{@code result} 可以是任意可变集合，
     * 本方法只调用 {@code add}，重复元素按集合自身语义处理。参数为 NaN 或 {@code stepHeight} 为负时的实际行为见类说明；
     * 本方法不会为异常输入抛出校验异常。</p>
     *
     * <p><b>线程与快照。</b>本方法不持有锁、不创建快照；{@code topAt} 与 {@code result} 由调用方独占或自行同步。
     * 若 {@code topAt} 读取物理地形，应在物理线程调用，并注意列内各次回调之间不保证看到同一份世界版本。
     * 本方法只产出候选方块坐标，不自动应用攀爬/抬升。</p>
     *
     * @param x       方块列的世界 X 坐标（方块格整数坐标）
     * @param z       方块列的世界 Z 坐标（方块格整数坐标）
     * @param topAt   查询方块列中每个方块顶高的函数，返回世界 Y（米）；无有效地表时返回非有限数
     * @param result  接收符合高度范围的连续方块位置的可变集合，不能为 {@code null}
     * @throws NullPointerException 当 {@code topAt} 或 {@code result} 为 {@code null} 时
     */
    /**
     * 从支撑面开始检查单列连续方块，返回可攀爬区间的开区间上界 Y。
     *
     * <p>返回值与 {@link #firstBlockY(float) firstBlockY(bottomY)} 共同构成连续可爬方块区间
     * {@code [firstY, endY)}。当 {@code stepHeight < 0}、{@code bottomY} 非有限、首格即无有效地表，
     * 或列中任一格违反支撑下界／步高上限时，返回 {@code firstY}（空区间）。</p>
     *
     * @param x     方块列的世界 X 坐标（方块格整数坐标）
     * @param z     方块列的世界 Z 坐标（方块格整数坐标）
     * @param topAt 查询方块列中每个方块顶高的函数，返回世界 Y（米）；无有效地表时返回非有限数
     * @return 连续可爬方块的开区间上界 Y
     */
    public int climbableEndY(int x, int z, ToDoubleFunction<BlockPos> topAt) {
        int firstY = firstBlockY(bottomY);
        if (stepHeight < 0f || !Float.isFinite(bottomY)) return firstY;
        float searchY = bottomY - SEARCH_BELOW;
        BlockPos pos = new BlockPos(x, firstY, z);
        while (true) {
            double top = topAt.applyAsDouble(pos);
            if (!Double.isFinite(top)) return pos.getY();
            if (top <= searchY || top - bottomY > stepHeight) return firstY;
            pos = pos.above();
        }
    }

    public void collect(int x, int z, ToDoubleFunction<BlockPos> topAt, Set<BlockPos> result) {
        int firstY = firstBlockY(bottomY);
        int endY = climbableEndY(x, z, topAt);
        // 整列通过后再加入，避免超高墙的下半部分单独触发抬升。
        for (int y = firstY; y < endY; y++) {
            result.add(new BlockPos(x, y, z));
        }
    }
}
