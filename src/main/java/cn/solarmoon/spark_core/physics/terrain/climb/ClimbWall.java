/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.common.mech.part.ClimbWall，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原类的 Java 17/1.20.1 适配副本；修改前必须与 Machine-Max 原副本同步核对，不得静默改变算法、字段顺序、数值常量或边界语义。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.Set;
import java.util.function.ToDoubleFunction;

/**
 * 描述可爬方块列与超出可爬高度的相邻方块列之间生成的临时虚拟轮面接触。
 *
 * <p><b>职责边界。</b>本 record 只描述「一个虚拟水平立面」的几何：障碍方块、水平法线、当前侵入深度、
 * 障碍顶面相对零件底部的高度，以及是否只是本步预测接触。它不修改 Bullet 的接触流、摩擦或刚体速度；
 * 消费方（接触处理器/适配层）需要自行把 {@link #penetration()}、{@link #normal()} 等应用到实际接触或驱动。</p>
 *
 * <p><b>坐标与单位。</b>世界坐标采用 Minecraft 方块坐标；X、Z 每格 1 米，Y 向上为正，单位为米。
 * {@code obstacle} 是不可变的 {@link BlockPos}；{@code normal} 是从障碍指向轮面的水平单位轴向量，
 * 只可能为 {@code (±1, 0, 0)} 或 {@code (0, 0, ±1)}；{@code penetration} 与 {@code rise} 的单位均为米。</p>
 *
 * <p><b>可变性提醒。</b>{@code normal} 是 JME 的可变 {@link Vector3f}，record 的访问器直接返回该引用而不做防御性拷贝。
 * 本类自身不会修改它，调用方应把它当作只读值使用；需要长期保存时应自行复制。</p>
 *
 * @param obstacle    虚拟立面对应的障碍方块位置（世界方块坐标；由 {@code find} 新分配的不可变实例）
 * @param normal      从障碍指向轮面的水平单位法线，分量取自 {@code {+1, 0, -1}} 的轴向单位向量；访问器返回可变对象，应只读
 * @param penetration 当前几何侵入深度，单位为米；预测接触（{@link #speculative()} 为 {@code true}）时恒为 {@code 0}
 * @param rise        障碍列连续地表顶面高出零件当前底部 {@code bottomY} 的高度，单位为米
 * @param speculative 当前尚未侵入（当前侵入量 {@code <= 0}）、但本步预测将接触时为 {@code true}；
 *                    当前仍有正侵入量时为 {@code false}，即使预测下一步已分离
 */
public record ClimbWall(BlockPos obstacle, Vector3f normal, float penetration, float rise, boolean speculative) {
    /**
     * 判断指定方块侧面是否与轮面球心的投影范围相交的回调。
     *
     * <p>由 {@link ClimbWall#find} 在调用线程同步调用；实现方通常检查方块碰撞形状在水平面上是否覆盖轮心投影，
     * 以及该侧面是否位于预测球心高度范围内。回调只应用于本次查询，不要保存传入的临时坐标或向量。</p>
     */
    @FunctionalInterface
    public interface SideFace {
        /**
         * 判断指定方块侧面是否与轮面球心的投影范围相交。
         *
         * @param block  待检查方块的世界位置（候选障碍列上的某格，独立分配的不可变坐标）
         * @param face   待检查的方块侧面朝向：X 轴搜索时为 {@link Direction#EAST} 或 {@link Direction#WEST}，
         *               Z 轴搜索时为 {@link Direction#SOUTH} 或 {@link Direction#NORTH}
         * @param center 待检查的轮面球心世界坐标，单位为米；可能是当前球心，也可能是本步预测球心
         * @return 方块碰撞形状覆盖轮心投影时返回 {@code true}
         */
        boolean intersectsWheel(BlockPos block, Direction face, Vector3f center);
    }

    /**
     * 在当前接触附近搜索最可能阻挡轮面前进的临时虚拟立面。
     *
     * <p><b>只产出几何数据。</b>返回值不会修改任何 Bullet 接触、摩擦、速度或零件状态；调用方需自行把结果写回接触流。</p>
     *
     * <p><b>算法（照搬 Machine-Max，数值与遍历顺序保持原样）。</b></p>
     * <ol>
     *   <li>若 {@code radius <= 0f}、{@code stepHeight < 0f}、{@code stepSeconds <= 0f} 或
     *       {@code climbableBlocks.isEmpty()}，立即返回 {@code null}。</li>
     *   <li>将轮心按本步速度外推：{@code nextCenter = center + velocity * stepSeconds}（不修改传入的
     *       {@code center}/{@code velocity}）。</li>
     *   <li>先沿世界 X 轴（{@code axis = 0}）再沿世界 Z 轴（{@code axis = 1}）枚举；每个轴先处理
     *       「法线朝向负方向一侧」的方向（法线分量 {@code +1}，X 轴面为 {@link Direction#EAST}，
     *       Z 轴面为 {@link Direction#SOUTH}），再处理法线分量 {@code -1} 的一侧（{@link Direction#WEST} /
     *       {@link Direction#NORTH}）。</li>
     *   <li>边界从 {@code min(floor(center), contactCell) - 1} 升序枚举到 {@code max(...) + 2}；
     *       其中 {@code sourceAxis} 是靠近轮心的可爬列，{@code obstacleAxis} 是相邻障碍列。横向坐标从
     *       {@code min(floor(centerLateral), contactLateral) - 1} 升序枚举到 {@code max(...) + 1}。</li>
     *   <li>只有当 {@code climbableBlocks} 含有支撑搜索起点
     *       {@code (sourceX, ClimbRange.firstBlockY(bottomY), sourceZ)} 时才继续；集合中不需要包含整列。</li>
     *   <li>用 {@code topAt} 从该起点向上求障碍列的连续地表顶高；遇到非有限顶高或顶高
     *       {@code <= bottomY - 0.1f} 即停止。要求顶高有限且 {@code rise = top - bottomY > stepHeight}
     *       （恰好等于步高的障碍列被忽略；{@code stepHeight} 为 NaN 时该比较恒为 {@code false}）。</li>
     *   <li>在 Y 从 {@code floor(min(center.y, nextCenter.y)) - 1} 到
     *       {@code floor(max(center.y, nextCenter.y)) + 1} 升序的候选方块中，寻找第一个满足
     *       {@code sideFace.intersectsWheel(candidate, face, center)} 或
     *       {@code sideFace.intersectsWheel(candidate, face, nextCenter)} 的方块作为 {@code obstacle}。</li>
     *   <li>当前侵入量 {@code currentPenetration = radius - signedDistance}，预测侵入量
     *       {@code predictedPenetration = radius - predictedDistance}，其中距离是轮心沿法线方向到边界平面的有符号距离。
     *       当前未侵入且（正在远离或预测也不侵入）的边界被跳过；否则：
     *       {@code speculative = currentPenetration <= 0f}；
     *       {@code penetration = speculative ? 0f : min(currentPenetration, maxPenetration)}。</li>
     * </ol>
     *
     * <p><b>候选排序（当前行为）。</b>返回值是所有合格候选中 {@code predictedPenetration} 最大者；
     * 若预测侵入量相等，取 {@code approachSpeed = -axisVelocity * normalAxis} 更大者；
     * 若两者都相等（包括相等比较恰好成立的情况），保留先遍历到的候选。因此完全平局时的优先顺序为：
     * X 轴先于 Z 轴，法线 {@code +1} 一侧（EAST/SOUTH）先于 {@code -1} 一侧（WEST/NORTH），
     * 边界升序、横向升序、面内 Y 升序。</p>
     *
     * <p><b>已知边界现状（不在迁移时修改）：</b></p>
     * <ul>
     *   <li>「预测分离仍保留」：若当前仍有正侵入量（{@code currentPenetration > 0}），即使本步预测已分离
     *       （{@code predictedPenetration < 0}），该候选仍会通过跳过检查；当它是首个合格候选时会因
     *       {@code best == null} 被选中，返回 {@code speculative = false}、{@code penetration} 为当前侵入量
     *       与 {@code maxPenetration} 的较小值。之后若有预测侵入量更大的候选才会替换它。</li>
     *   <li>只校验 {@code radius <= 0f}、{@code stepHeight < 0f}、{@code stepSeconds <= 0f} 与集合是否为空；
     *       对 {@code NaN} 不做守卫。{@code radius} 为 NaN 时比较全部为 {@code false}，合格候选仍会返回，
     *       但 {@code speculative} 为 {@code false}、{@code penetration} 为 NaN；{@code stepHeight} 为 NaN
     *       时不限制障碍高度；{@code stepSeconds} 为 NaN 时预测球心变为 NaN，面高搜索范围
     *       {@code floor(NaN) -> 0}，实际只检查 {@code y in [-1, 1]} 的预测球心。</li>
     *   <li>{@code maxPenetration} 只作为非预测侵入量的上界（{@code Math.min}），不限制下界也不做非负校验：
     *       负数会得到负的 {@code penetration}，NaN 会得到 NaN。{@code speculative} 分支恒为 {@code 0f}。</li>
     *   <li>参数 {@code null} 不做前置校验：在早退条件之后解引用时抛出 {@link NullPointerException}；
     *       例如 {@code radius <= 0f} 时即使其余参数为 {@code null} 也直接返回 {@code null}。</li>
     *   <li>回调异常原样传播；{@code topAt} 与 {@code sideFace} 在调用线程同步执行，且同一次搜索会以
     *       {@code center} 与内部临时 {@code nextCenter} 分别调用 {@code sideFace}，实现方不得保存这两个向量引用。</li>
     * </ul>
     *
     * <p><b>线程与快照。</b>本方法是静态纯计算入口，自身无共享可变状态；线程安全性取决于调用方传入的回调与集合。
     * 它不创建事务快照：{@code climbableBlocks}、{@code topAt} 与 {@code sideFace} 应在同一次物理步、同一物理线程内
     * 基于一致的快照数据同步使用；不得在其它线程并发修改 {@code climbableBlocks}。推荐仅在物理线程调用。</p>
     *
     * @param contactBlock    当前 Bullet 接触对应的方块位置（只读取其 X/Z 用于确定横向/纵向搜索中心）
     * @param center          当前轮面球心的世界坐标，单位为米；不会被本方法修改
     * @param velocity        轮心的世界速度，单位为米每秒；不会被本方法修改
     * @param radius          轮面球半径，单位为米；必须为正的有限值才能得到有意义的侵入深度（NaN 见上）
     * @param bottomY         零件当前最低点的世界 Y 高度，单位为米
     * @param stepHeight      允许攀爬的最大高度，单位为米；负值禁用，NaN 不限制
     * @param stepSeconds     一个物理步的时长，单位为秒；必须为正的有限值（NaN 见上）
     * @param maxPenetration  写入实际接触的最大侵入深度，单位为米；只对非预测分支取 {@code Math.min}，不校验正负/有限
     * @param climbableBlocks 当前物理步判定为可爬的方块集合；按 {@code (sourceX, firstY, sourceZ)} 查询，不能为 {@code null}
     * @param topAt           同步查询方块顶面世界高度（米）的函数，不得持有传入的临时坐标；没有有效地表时返回非有限数
     * @param sideFace        检查方块碰撞形状是否覆盖候选侧面的函数
     * @return 排序规则下最优的合格立面；没有合格候选或命中早退条件时返回 {@code null}
     * @throws NullPointerException 当未被早退条件挡住的 {@code contactBlock}/{@code center}/{@code velocity}/
     *                              {@code climbableBlocks}/{@code topAt}/{@code sideFace} 为 {@code null} 时
     */
    public static ClimbWall find(BlockPos contactBlock, Vector3f center, Vector3f velocity,
                                 float radius, float bottomY, float stepHeight, float stepSeconds,
                                 float maxPenetration, Set<BlockPos> climbableBlocks,
                                 ToDoubleFunction<BlockPos> topAt, SideFace sideFace) {
        if (radius <= 0f || stepHeight < 0f || stepSeconds <= 0f || climbableBlocks.isEmpty()) return null;

        int firstY = ClimbRange.firstBlockY(bottomY);
        Vector3f nextCenter = new Vector3f(velocity).multLocal(stepSeconds).addLocal(center);
        // 仅供本次查表使用。返回的障碍坐标仍然是独立的不可变 BlockPos。
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        ClimbWall best = null;
        float bestPredictedPenetration = 0f;
        float bestApproachSpeed = 0f;

        for (int axis = 0; axis < 2; axis++) {
            boolean xAxis = axis == 0;
            float axisVelocity = xAxis ? velocity.x : velocity.z;

            int centerCell = floor(xAxis ? center.x : center.z);
            int contactCell = xAxis ? contactBlock.getX() : contactBlock.getZ();
            int minBoundary = Math.min(centerCell, contactCell) - 1;
            int maxBoundary = Math.max(centerCell, contactCell) + 2;
            float currentAxis = xAxis ? center.x : center.z;
            float nextAxis = xAxis ? nextCenter.x : nextCenter.z;
            for (int direction = 0; direction < 2; direction++) {
                boolean towardNegative = direction == 0;
                float normalAxis = towardNegative ? 1f : -1f;
                float approachSpeed = -axisVelocity * normalAxis;
                Direction face = xAxis
                        ? towardNegative ? Direction.EAST : Direction.WEST
                        : towardNegative ? Direction.SOUTH : Direction.NORTH;

                for (int boundary = minBoundary; boundary <= maxBoundary; boundary++) {
                    int sourceAxis = towardNegative ? boundary : boundary - 1;
                    int obstacleAxis = towardNegative ? boundary - 1 : boundary;
                    float signedDistance = (currentAxis - boundary) * normalAxis;
                    float predictedDistance = (nextAxis - boundary) * normalAxis;
                    float currentPenetration = radius - signedDistance;
                    float predictedPenetration = radius - predictedDistance;
                    if (currentPenetration <= 0f
                            && (approachSpeed <= 0f || predictedPenetration <= 0f)) continue;

                    int centerLateral = floor(xAxis ? center.z : center.x);
                    int contactLateral = xAxis ? contactBlock.getZ() : contactBlock.getX();
                    int lateralMin = Math.min(centerLateral, contactLateral) - 1;
                    int lateralMax = Math.max(centerLateral, contactLateral) + 1;
                    for (int lateral = lateralMin; lateral <= lateralMax; lateral++) {
                        int sourceX = xAxis ? sourceAxis : lateral;
                        int sourceZ = xAxis ? lateral : sourceAxis;
                        if (!climbableBlocks.contains(cursor.set(sourceX, firstY, sourceZ))) continue;

                        int obstacleX = xAxis ? obstacleAxis : lateral;
                        int obstacleZ = xAxis ? lateral : obstacleAxis;
                        double top = contiguousColumnTop(obstacleX, obstacleZ, firstY, bottomY, stepHeight, topAt, cursor);
                        float rise = (float) (top - bottomY);
                        if (!Double.isFinite(top) || rise <= stepHeight) continue;

                        int minFaceY = floor(Math.min(center.y, nextCenter.y)) - 1;
                        int maxFaceY = floor(Math.max(center.y, nextCenter.y)) + 1;
                        BlockPos faceBlock = null;
                        for (int y = minFaceY; y <= maxFaceY; y++) {
                            BlockPos candidate = new BlockPos(obstacleX, y, obstacleZ);
                            if (sideFace.intersectsWheel(candidate, face, center)
                                    || sideFace.intersectsWheel(candidate, face, nextCenter)) {
                                faceBlock = candidate;
                                break;
                            }
                        }
                        if (faceBlock == null) continue;

                        boolean speculative = currentPenetration <= 0f;
                        float penetration = speculative ? 0f
                                : Math.min(currentPenetration, maxPenetration);
                        if (best == null || predictedPenetration > bestPredictedPenetration
                                || (predictedPenetration == bestPredictedPenetration
                                && approachSpeed > bestApproachSpeed)) {
                            Vector3f normal = xAxis
                                    ? new Vector3f(normalAxis, 0f, 0f)
                                    : new Vector3f(0f, 0f, normalAxis);
                            best = new ClimbWall(faceBlock, normal, penetration, rise, speculative);
                            bestPredictedPenetration = predictedPenetration;
                            bestApproachSpeed = approachSpeed;
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * 查询从首个支撑方块向上的连续地表列顶高。
     *
     * <p>遇到空格或非地表方块（{@code topAt} 返回非有限数）或顶高不高于 {@code bottomY - 0.1f} 时结束搜索；
     * 若整列均未发现有效地表，返回 {@link Double#NaN}。一旦最新顶高满足 {@code top - bottomY > stepHeight}，
     * 立即返回该顶高，使调用方把整列视为超出可爬高度。</p>
     *
     * <p>该方法使用调用方提供的临时游标 {@code cursor}，只在查询期间有效；不保留坐标引用，也不修改 {@code topAt}。</p>
     *
     * @param x          障碍列的世界方块 X 坐标
     * @param z          障碍列的世界方块 Z 坐标
     * @param firstY     支撑面搜索的首个方块 Y 坐标
     * @param bottomY    零件当前最低点的世界高度，单位为米
     * @param stepHeight 允许攀爬的最大高度，单位为米；NaN 时不触发超限返回
     * @param topAt      查询方块顶面世界高度的函数
     * @param cursor     本次查表使用的临时坐标，只在查询期间有效
     * @return 连续地表列的顶面世界高度（米）；未找到有效列时返回 {@link Double#NaN}
     */
    private static double contiguousColumnTop(int x, int z, int firstY, float bottomY, float stepHeight,
                                              ToDoubleFunction<BlockPos> topAt, BlockPos.MutableBlockPos cursor) {
        float searchY = bottomY - 0.1f;
        double top = Double.NaN;
        for (int y = firstY; ; y++) {
            double nextTop = topAt.applyAsDouble(cursor.set(x, y, z));
            if (!Double.isFinite(nextTop) || nextTop <= searchY) return top;
            top = nextTop;
            if (top - bottomY > stepHeight) return top;
        }
    }

    /**
     * 对方块坐标使用向负无穷取整，保证负坐标落在正确的方块格内。
     *
     * <p>与 {@code (int) Math.floor(value)} 相同：NaN 返回 0，超出 int 范围时饱和。</p>
     *
     * @param value 世界坐标值
     * @return 不大于输入值的最大整数（按 int 饱和）
     */
    private static int floor(float value) {
        return (int) Math.floor(value);
    }
}
