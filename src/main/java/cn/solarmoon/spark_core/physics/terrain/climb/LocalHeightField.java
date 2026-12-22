/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.util.terrain.LocalHeightField，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原类的 Java 17/1.20.1 适配副本；修改前必须与 Machine-Max 原副本同步核对，不得静默改变算法、字段顺序、数值常量或边界语义。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import com.jme3.math.Vector3f;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 局部高度场：以零件底部附近为中心采样一个 {@code (2R+1) × (2R+1)} 的方块列网格，
 * 分别维护硬质/软质地表的原始高度与三轮平滑高度，并提供双线性高度查询、中心差分法线和轮球接触求解。
 *
 * <p><b>职责边界（重要）。</b>本类只产出高度、法线与侵入量数据；它<b>不会</b>自动改写 Bullet 对方块的碰撞或接触，
 * 也不是可渲染/可碰撞的地形网格，更不会自动驱动轮子。Machine-Max 通过自己的 {@code CollisionHandler}/{@code SubPart}
 * 消费这些数据；迁移到 Spark-Core 后，消费方（如 SBW 的轮/履带适配层）必须显式用平滑高度场计算接地/悬挂/驱动，
 * 或把 {@link #solveContact} 的结果应用到接触流，平滑才会实际生效。仅创建/重建本类不会改变任何物理行为。</p>
 *
 * <p><b>坐标与单位。</b></p>
 * <ul>
 *   <li>高度与坐标沿用 Minecraft 世界坐标：X/Z 为水平轴，Y 向上；1 方块 = 1 米。
 *       网格列 {@code (gx, gz)} 对应世界方块列 {@code (originX + gx, originZ + gz)}，
 *       其采样点在方块中心 {@code (originX + gx + 0.5, originZ + gz + 0.5)}。</li>
 *   <li>{@link #rebuild} 将原点设为 {@code originX = centerX - radius}、{@code originZ = centerZ - radius}，
 *       即半径 {@code R} 覆盖以 {@code (centerX, centerZ)} 为中心的 {@code (2R+1)²} 列。生产路径使用半径 3（7×7=49 列）；
 *       半径 5 时为 11×11。构造完成后、首次 {@code rebuild} 之前 {@code originX = originZ = 0}。</li>
 *   <li>高度值为地表的<b>世界 Y</b>（米）：方块 Y 加该方块碰撞形状在方块局部坐标中的顶高。
 *       完整硬/软方块顶高为 {@code 1.0}；非完整形状由 {@link TerrainSamples} 取碰撞形状的局部最大 Y
 *       （例如石台阶为 {@code 0.5}，4 层雪的碰撞顶高为 {@code 0.375}、8 层为 {@code 0.875}）。</li>
 * </ul>
 *
 * <p><b>表面分类规则（{@link #surfaceOf} / {@link #isHeightFieldSurface}）。</b></p>
 * <ul>
 *   <li>{@link SurfaceType#HARD}：方块状态属于 {@link BlockTags#MINEABLE_WITH_PICKAXE}（镐）、
 *       {@link BlockTags#MINEABLE_WITH_AXE}（斧），或方块是 {@link Blocks#BEDROCK}（基岩）。</li>
 *   <li>{@link SurfaceType#SOFT}：不是硬质，且属于 {@link BlockTags#MINEABLE_WITH_SHOVEL}（锹）。</li>
 *   <li>其余方块（空气、树叶、羊毛、干草捆等仅锄可采或其它工具的方块）不属于高度场地表。掘镐/斧判定先于锹；
 *       只按上述标签/方块判断，<b>不检查碰撞形状是否存在</b>（是否成为实际地表样本还取决于 {@link TerrainSamples}
 *       的碰撞形状与快照通道）。</li>
 *   <li><b>1.20.1 标签现状：</b>矮草（{@code minecraft:grass}）位于 {@code mineable/axe} 标签，因此
 *       {@link #isHeightFieldSurface} 对它返回 {@code true}（分类为 HARD）；但它没有碰撞形状，不会进入物理碰撞快照，
 *       {@link TerrainSamples} 对其仍返回空样本/NaN。“被分类为高度场地表类型”不等于“实际存在碰撞地表样本”。
 *       这与 Machine-Max 所在 1.21.1 的标签差异属版本行为，迁移时未改分类规则。</li>
 * </ul>
 *
 * <p><b>采样（{@link #rebuild}）。</b>对每一列，以 {@code by = floor(baseY)} 为基准，从世界 Y
 * {@code by + 4} 向下扫描到 {@code by - 2}（共 7 层）；遇到首个 {@link TerrainSamples} 判定为 HARD/SOFT 的方块即取
 * {@code 方块Y + 局部顶高} 并停止，因此不会被更深处的地下洞穴顶面干扰。7 层内没有任何有效地表时该列为 NONE，
 * 高度为负无穷。每次 {@code rebuild} 都先对所有列调用 {@code setColumn} 重置原始与平滑两张场，再执行平滑，
 * 所以生产路径中上一次重建的残留不会带入下一次（与单独重复调用 {@code smooth()} 不同，见下）。</p>
 *
 * <p><b>平滑现状（硬/软各 3 轮 3×3，照搬 Machine-Max，不在迁移时修改）。</b></p>
 * <ul>
 *   <li>硬质与软质分别在各自的高度场上平滑，另一类表面在对方场中为 {@code -Infinity}，因此两者完全隔离、互不拉低或抬高。</li>
 *   <li>每轮对每个非空气格，检查 3×3 邻域（不含自身）；邻域索引被钳制在 {@code [0, size-1]} 内，因此边界格的越界邻居会重复取边界列。
 *       轴向邻居（dx==0 或 dz==0）权重 {@code 1f}，对角邻居权重 {@code 0.5f}。</li>
 *   <li>只有高度不为负无穷且不高于当前格中心值的邻居参与：更高邻居被跳过（只降不升）；空气格保持 {@code -Infinity}
 *       且不参与，所以洞不会被邻居填上，边缘也不会被向外抹平。</li>
 *   <li>参与邻居的加权平均差 {@code deltaSum / weight} 加到中心值上，再以原始采样值做上界钳制；权重为 0 时保持原值。
 *       结果不会高于对应原始采样值。</li>
 *   <li>共 3 轮；若原始数组满足「首元素不是 {@code -0.0f} 且所有元素按原始位模式逐位相同」，视为等高/全空场，
 *       直接把原始数组拷贝到输出并跳过迭代（快速路径）。</li>
 *   <li><b>乒乓缓冲：</b>{@code smoothField} 把 {@code rawField} 当作奇数轮的输出缓冲交替读写。
 *       首次 {@code smooth()} 结束后原始采样数组已被覆盖为第 2 轮结果，平滑数组保存第 3 轮结果。
 *       因此对同一实例再次调用 {@code smooth()} 不是幂等操作，也不是再从原始采样重新平滑，而是从中间结果继续收敛
 *       （本实现中每次额外调用等价于从当前状态再推进 2 轮平滑）；需要从原始数据重新得到三轮结果时应重新
 *       {@code rebuild} 或重新 {@code setColumn}。见 {@link #smooth()}。</li>
 * </ul>
 *
 * <p><b>查询现状与边界（{@link #getHeight}、{@link #getNormal}）。</b></p>
 * <ul>
 *   <li>{@code getHeight} 按主格点（{@code x0,z0}）的表面类型路由到硬质或软质平滑场，再对四角做双线性插值；
 *       若高度场尚未初始化、坐标为非有限值、查询点越出采样格点中心包络 {@code [originX + 0.5, originX + size - 0.5]}
 *       × {@code [originZ + 0.5, originZ + size - 0.5]}、主格点为 NONE，或四个角中<b>任意一个</b>为负无穷
 *       （包括权重为 0 的角、跨硬软交界或靠近断崖），整个查询直接返回 {@code -Infinity}，不做线性外推，
 *       让上层安全退回真实地形碰撞。</li>
 *   <li>恰好落在末格点中心（{@code u == size - 1} 或 {@code v == size - 1}）时，索引归并到 {@code size - 2}
 *       且权重取 {@code 1.0}，精确读取边缘采样点而不越界。</li>
 *   <li><b>半径边界：</b>{@code radius < 0} 时构造即抛出 {@link NegativeArraySizeException}；
 *       {@code radius == 0}（{@code size < 2}）时对象可构造但无插值单元，{@code getHeight} 直接返回 {@code -Infinity}。</li>
 *   <li>{@code getNormal} 使用固定步长 {@code eps = 0.5} 米做中心差分；四个采样中任意一个为无穷（包括
 *       {@code -Infinity} 的无效或越界区域）时回退为竖直向上 {@code (0, 1, 0)}。</li>
 * </ul>
 *
 * <p><b>接触求解现状（{@link #solveContact}）。</b>最多 3 次固定点迭代（当轮心与初始接触点距离平方
 * {@code > 1e-6} 米² 时），用高度场法线反推球面接触点的 X/Z；没有残差或收敛判据，迭代次数固定。
 * 返回 {@code contact.y = getHeight(contact.x, contact.z)}，{@code penetration = radius - (center.y - h) / normal.y}。
 * 不校验输入是否为 {@code null}/有限/半径正负。无效/NaN 输入下接触点水平坐标是否仍为初始值，取决于失效发生的时机
 * （首次读取即无效、迭代过程中或最终查询才无效、NaN 导致整个循环被跳过等）以及哪些分量含 NaN，
 * 具体现状**详见 {@link #solveContact} 方法说明**，类级不再概括为“无效时保留初始 X/Z”。</p>
 *
 * <p><b>线程安全与快照一致性。</b>本类是<b>物理线程独占的可变对象，非线程安全</b>：{@code rebuild}、{@code setColumn}、
 * {@code smooth} 会原地写入内部数组，{@code getHeight}/{@code getNormal}/{@code solveContact} 读取这些数组；
 * 所有访问必须在同一物理线程上串行进行，不要跨线程共享，也不要在渲染线程查询，加入锁会拖慢每个物理步的热路径。
 * 一次 {@code rebuild} 内部的上百次 {@link TerrainSamples} 采样是逐次读取当前已发布快照的，<b>不是事务快照</b>：
 * 期间若有其它线程发布新快照或 {@code markRemoved}，不同列可能来自不同版本；本类不会检测这种混合。
 * 本类不持有任何 {@link PhysicsLevel} 或快照引用（{@code rebuild(PhysicsLevel, ...)} 只临时创建读取器）。</p>
 *
 * <p><b>来源。</b>算法、字段顺序与数值常量照搬 Machine-Max 的
 * {@code io.github.sweetzonzi.machine_max.util.terrain.LocalHeightField}，迁移时仅调整包名、公共可见性与 Javadoc。</p>
 */
public class LocalHeightField {

    /** 表面类型：硬质（镐/斧可挖掘或基岩）、软质（锹可挖掘）、无（空气/树叶/仅锄可采等其余方块）。 */
    public enum SurfaceType { HARD, SOFT, NONE }

    /**
     * 高度场半径（单位：方块）。网格覆盖以重建中心为基准的 {@code (2 * radius + 1)²} 列。
     * 构造器不校验该值，只有 {@code radius >= 1} 时可正常查询（见类说明）。
     */
    private final int radius;

    /**
     * 网格尺寸 = 2R+1。
     */
    private final int size;

    /** 硬质表面原始高度（镐/斧可挖掘或基岩），单位为世界 Y（米）；非硬质列为负无穷。 */
    private final float[][] hardRawHeight;
    /** 软质表面原始高度（锹可挖掘），单位为世界 Y（米）；非软质列为负无穷。 */
    private final float[][] softRawHeight;
    /** 硬质表面平滑高度，单位为世界 Y（米）；非硬质列为负无穷。注意：它也是奇数轮平滑的输入来源之一。 */
    private final float[][] hardSmoothHeight;
    /** 软质表面平滑高度，单位为世界 Y（米）；非软质列为负无穷。 */
    private final float[][] softSmoothHeight;
    /** 每格表面类型（原始采样的顶层地表分类），决定 {@link #getHeight} 查询时使用哪张高度场。 */
    private final SurfaceType[][] surfaceType;

    /**
     * 高度场左下角（最小网格索引 {@code (0,0)}）对应方块列的世界方块坐标。
     * {@code rebuild} 之前保持默认值 0；所有查询都依赖它换算世界坐标。
     */
    private int originX;
    private int originZ;
    /** 是否已经过至少一次 {@link #rebuild} 或 {@link #setColumn} 写入。 */
    private boolean initialized;

    /**
     * 创建一个半径给定、尚未采样的局部高度场。
     *
     * <p>构造时把所有数组分配为 {@code (2*radius+1)²}，原始/平滑高度初值为 {@code 0f}、表面类型初值为 {@code null}。
     * 在首次 {@code setColumn}/{@code rebuild} 之前，{@code getHeight} 因主格点类型为 {@code null} 而一律返回
     * {@code -Infinity}（{@code radius >= 1} 时）；原点默认为 {@code (0, 0)}。</p>
     *
     * <p><b>半径限制：</b>构造器不做校验。{@code radius < 0} 时抛出 {@link NegativeArraySizeException}；
     * {@code radius == 0} 可构造出 1×1 对象，但 {@code getHeight}/{@code getNormal}/{@code solveContact}
     * 会抛出 {@link ArrayIndexOutOfBoundsException}（索引 {@code size - 2 = -1}）。需要用于查询时请传 {@code >= 1}。</p>
     *
     * <p><b>部分写入提醒：</b>包内入口 {@code setColumn} 只写单列；未写入列的类型为 {@code null}，但原始/平滑数组仍是
     * 构造时的 {@code 0f}（不是负无穷）。若只手动写入部分列，未写入格点可能以 {@code 0f} 充当相邻 HARD/SOFT 主格点的
     * 插值角点。生产路径的 {@code rebuild} 总会先写入全部列（无地表列写负无穷），不会出现这种混合状态；
     * 手工构造测试场时应写满全部列或对空列显式传 NONE。</p>
     *
     * @param radius 高度场半径（方块格数），生产路径为 3；必须 {@code >= 1} 才能正常查询
     * @throws NegativeArraySizeException 当 {@code radius < 0} 时（数组长度为负）
     */
    public LocalHeightField(int radius) {
        this.radius = radius;
        this.size = radius * 2 + 1;
        this.hardRawHeight = new float[size][size];
        this.softRawHeight = new float[size][size];
        this.hardSmoothHeight = new float[size][size];
        this.softSmoothHeight = new float[size][size];
        this.surfaceType = new SurfaceType[size][size];
    }

    /**
     * 物理线程独立构建局部高度场，采样范围限于本次调用。
     *
     * <p>内部等价于 {@code rebuild(new TerrainSamples(level), centerX, centerZ, baseY)}：每次调用创建新的单区段缓存读取器。
     * 不修改 {@code level}，只读取其物理地形管理器当前已发布的方块碰撞快照。</p>
     *
     * @param level   服务端物理世界 {@link PhysicsLevel}，不能为 {@code null}；其 {@code terrainManager} 必须已初始化
     * @param centerX 高度场中心方块 X（世界方块坐标）
     * @param centerZ 高度场中心方块 Z（世界方块坐标）
     * @param baseY   零件底部参考高度（世界 Y，米）；内部按 {@code floor(baseY)} 采样 {@code [by-2, by+4]} 共 7 层
     * @throws NullPointerException 当 {@code level} 为 {@code null} 时
     * @throws kotlin.UninitializedPropertyAccessException 当物理地形管理器尚未初始化时
     */
    public void rebuild(PhysicsLevel level, int centerX, int centerZ, float baseY) {
        rebuild(new TerrainSamples(level), centerX, centerZ, baseY);
    }

    /**
     * 物理线程使用本次扫描的地形读取器构建局部高度场。
     *
     * <p>各零件以自身底部为基准搜索地表，在自己的网格内独立平滑硬质和软质表面。
     * 原点设为 {@code (centerX - radius, centerZ - radius)}；对网格内全部列重新采样并覆盖原始与平滑数组
     * （上一轮的残留不会保留），随后对硬质、软质各执行一次三轮平滑。</p>
     *
     * <p>每列从 {@code by = floor(baseY)} 起按 {@code by + 4, by + 3, ..., by - 2} 自上而下调用
     * {@code samples.sample}，首个非 NONE 的样本决定该列类型与高度 {@code 方块Y + 样本局部顶高}；找不到则记为 NONE/负无穷。
     * 这会使用并更新 {@code samples} 最近区段缓存；读取不是事务快照。</p>
     *
     * <p><b>线程：</b>仅物理线程；本方法与 {@code samples} 都非线程安全。</p>
     *
     * @param samples 本次扫描中与可爬方块查询共用的读取器，应为同一物理线程创建且不能为 {@code null}
     * @param centerX 高度场中心方块 X（世界方块坐标）
     * @param centerZ 高度场中心方块 Z（世界方块坐标）
     * @param baseY   零件底部参考高度（世界 Y，米）；决定 7 层采样窗口的位置，NaN 时 {@code floor} 转 int 得 0
     * @throws NullPointerException 当 {@code samples} 为 {@code null} 时（首次采样调用即抛出）
     */
    public void rebuild(TerrainSamples samples, int centerX, int centerZ, float baseY) {
        originX = centerX - radius;
        originZ = centerZ - radius;

        int by = (int) Math.floor(baseY);
        var cursor = new BlockPos.MutableBlockPos();
        for (int x = 0; x < size; x++) {
            for (int z = 0; z < size; z++) {
                sampleColumn(samples, cursor, by, x, z);
            }
        }

        smooth();
    }

    /**
     * 分别平滑硬质与软质高度场，并将结果写入对应缓存。
     *
     * <p>每张高度场执行三轮邻域平滑（3×3，轴向权重 1、对角权重 0.5；只纳入等高或更低的有效邻居，空气保持负无穷），
     * 空气列保持为空。详细规则见类说明。</p>
     *
     * <p><b>重复调用语义（现状）。</b>由于 {@code smoothField} 把原始采样数组作为乒乓缓冲交替覆盖，
     * 首次调用后原始数组保存的是第 2 轮中间值；再次调用会从这个中间值继续平滑，而不是重新对最初采样做三轮，
     * 也不是幂等的无操作。对等高（或全空）场，快速路径会直接拷贝原始数组，重复调用不改变结果。
     * 需要从原始数据重新计算时请重新调用 {@code rebuild} 或重新写入全部列（{@code setColumn}）。</p>
     *
     * <p>调用线程：物理线程独占；本方法原地写内部数组，非线程安全。</p>
     */
    public void smooth() {
        smoothField(hardRawHeight, hardSmoothHeight, 3);
        smoothField(softRawHeight, softSmoothHeight, 3);
    }

    /**
     * 判断该方块状态是不是高度场认的地表：硬质（镐/斧可挖掘或基岩）或软质（锹可挖掘）。
     *
     * <p>这是「地形表面」的唯一判据，高度场与攀爬辅助的可爬方块清单都按它分类。
     * 返回 false 的方块（树叶、植株、羊毛、干草捆等既非硬质也非软质的方块）不参与高度场，
     * 因此在高度场接管的地形接触里也没有可供替换的平滑面。</p>
     *
     * <p>分类只看方块状态的标签/是否为基岩：镐或斧可采掘或为基岩 → 硬质；否则锹可采掘 → 软质；
     * 其余（包括仅锄可采的干草捆、苔藓块等）都不是地表。本方法不检查碰撞形状，也不读取世界状态。</p>
     *
     * <p>调用线程：任意（只读、无共享可变状态，依赖方块状态持有的标签数据已绑定）。</p>
     *
     * @param state 待判定的方块状态，不能为 {@code null}
     * @return 方块属于硬质或软质高度场表面时返回 {@code true}；其余返回 {@code false}
     * @throws NullPointerException 当 {@code state} 为 {@code null} 时（标签查询解引用）
     */
    public static boolean isHeightFieldSurface(BlockState state) {
        return surfaceOf(state) != null;
    }

    /**
     * 按方块可挖掘工具类型选择硬质或软质高度场。
     *
     * <p>判定顺序：先检查镐、斧标签与基岩（任一满足即 HARD），再检查锹标签（SOFT），否则返回 {@code null}。
     * 不识别锄标签、剪/剑等其它工具标签，也不做碰撞形状判断。</p>
     *
     * <p>调用线程：任意（只读）；本方法为包内实现细节，供 {@link TerrainSamples} 与同包测试使用。</p>
     *
     * @param state 待分类的方块状态，不能为 {@code null}
     * @return 对应的高度场表面类型；方块不属于任一类型时返回 {@code null}
     * @throws NullPointerException 当 {@code state} 为 {@code null} 时
     */
    static SurfaceType surfaceOf(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)
                || state.is(BlockTags.MINEABLE_WITH_AXE)
                || state.is(Blocks.BEDROCK)) {
            return SurfaceType.HARD;
        }
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) return SurfaceType.SOFT;
        return null;
    }

    /**
     * 物理线程从上向下取搜索窗口内首个有效地表，避免地下空洞影响表面高度。
     *
     * <p>窗口为世界 Y {@code by + 4} 到 {@code by - 2}（含端点）；命中后写入该列分类与顶高并返回，
     * 全窗口无地表时写入 NONE 与负无穷。{@code samples} 会同步缓存本次访问的区段。</p>
     *
     * @param samples 本次扫描的地形读取器
     * @param cursor 本次重建复用的方块坐标
     * @param by 零件底部所在方块的 Y 坐标（{@code floor(baseY)}）
     * @param gx 网格 X 索引
     * @param gz 网格 Z 索引
     */
    private void sampleColumn(TerrainSamples samples, BlockPos.MutableBlockPos cursor, int by, int gx, int gz) {
        for (int dy = 4; dy >= -2; dy--) {
            var surface = samples.sample(cursor.set(originX + gx, by + dy, originZ + gz));
            if (surface.type() == SurfaceType.NONE) continue;
            setColumn(gx, gz, surface.type(), cursor.getY() + (float) surface.height());
            return;
        }
        setColumn(gx, gz, SurfaceType.NONE, Float.NEGATIVE_INFINITY);
    }

    /**
     * 写入网格列的表面分类与原始高度，并同步设置硬质、软质两张高度场。
     *
     * <p>未使用的表面类型以负无穷标记，避免平滑或查询时跨越不同表面。写入后该列原始值会同时写入平滑缓存，
     * 但此时尚未执行邻域平滑；需要平滑时应随后调用 {@link #smooth()}（{@link #rebuild} 会自动调用）。
     * 这是包内/测试可见的底层写入入口，不校验索引范围，越界时由数组访问抛出
     * {@link ArrayIndexOutOfBoundsException}。</p>
     *
     * @param gx 网格内的 X 索引，范围为 {@code [0, size)}
     * @param gz 网格内的 Z 索引，范围为 {@code [0, size)}
     * @param highestType 该列地表所属的高度场类型；{@code null} 按 NONE 处理（三张场均置负无穷）
     * @param highestHeight 该列地表顶面的世界高度，单位为米；无地表时应传负无穷
     * @throws ArrayIndexOutOfBoundsException 当 {@code gx} 或 {@code gz} 越出网格范围时
     */
    /** 原点设置入口，用于在不经 {@link #rebuild} 时直接设定网格左下角世界坐标。 */
    public void setOrigin(int originX, int originZ) {
        this.originX = originX;
        this.originZ = originZ;
    }

    /**
     * 判断高度场是否已初始化，且指定方块列落在内缩 {@code margin} 格后的有效覆盖范围内。
     *
     * <p>高度场总网格列范围为 {@code [originX, originX + size - 1]} × {@code [originZ, originZ + size - 1]}。
     * 取 {@code margin = 1} 时，目标方块内任意接触点连同 {@link #getNormal} 的 ±0.5 格中心差分采样均落在
     * 合法双线性插值区间内，不会越界。</p>
     *
     * @param blockX 目标方块列的世界 X 坐标
     * @param blockZ 目标方块列的世界 Z 坐标
     * @param margin 距离网格边界保留的最小方块列数，负值按 0 处理
     * @return 高度场已初始化且目标列位于内缩后的覆盖区间内时返回 {@code true}
     */
    public boolean coversBlock(int blockX, int blockZ, int margin) {
        if (!initialized) return false;
        int m = Math.max(0, margin);
        int minX = originX + m;
        int maxX = originX + size - 1 - m;
        int minZ = originZ + m;
        int maxZ = originZ + size - 1 - m;
        return blockX >= minX && blockX <= maxX && blockZ >= minZ && blockZ <= maxZ;
    }

    public void setColumn(int gx, int gz, SurfaceType highestType, float highestHeight) {
        initialized = true;
        surfaceType[gx][gz] = highestType;
        if (highestType == SurfaceType.HARD) {
            hardRawHeight[gx][gz] = highestHeight;
            hardSmoothHeight[gx][gz] = highestHeight;
            softRawHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            softSmoothHeight[gx][gz] = Float.NEGATIVE_INFINITY;
        } else if (highestType == SurfaceType.SOFT) {
            hardRawHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            hardSmoothHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            softRawHeight[gx][gz] = highestHeight;
            softSmoothHeight[gx][gz] = highestHeight;
        } else {
            hardRawHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            hardSmoothHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            softRawHeight[gx][gz] = Float.NEGATIVE_INFINITY;
            softSmoothHeight[gx][gz] = Float.NEGATIVE_INFINITY;
        }
    }

    /**
     * 物理线程对单张高度场进行邻域平滑。每轮只纳入等高或更低的有效邻居，空列保持负无穷。
     *
     * <p><b>实现现状（照搬）。</b>采样场与输出场交替读写（乒乓），共 {@code iterations} 轮；由于从 {@code rawField}
     * 起步，奇数轮写入 {@code smoothField}、偶数轮写回 {@code rawField}，三轮结束后 {@code rawField} 已被覆盖为
     * 第 2 轮结果、{@code smoothField} 为第 3 轮结果。因此调用方不能假定 {@code rawField} 仍是原始采样，
     * 再次调用会从中间结果继续推进。每次重建都会完整采样并重置两种地表。</p>
     *
     * <p>快速路径：若 {@code rawField[0][0]} 的原始位模式不是 {@code -0.0f} 且所有元素与其逐位相同，
     * 直接把采样场拷贝到输出场并返回（等高面/全空场无需计算）。</p>
     *
     * <p>边界邻居通过钳制索引到网格内采样（边缘列重复参与）；中心为负无穷时直接输出负无穷；
     * 非有限或更高的邻居被跳过；结果再以 {@code rawField[x][z]}（当前数组中的值，偶数轮时正被逐步覆盖）
     * 作为上界钳制，保证不高于该值。</p>
     *
     * @param rawField    采样高度，单位为米；同时充当偶数轮输出缓冲（会被覆盖）
     * @param smoothField 独立的平滑高度输出缓冲，单位为米
     * @param iterations  非负的平滑轮数（生产调用固定为 3）
     */
    private void smoothField(float[][] rawField, float[][] smoothField, int iterations) {

        float[][] src = rawField;
        float[][] dst = smoothField;

        // 等高面和空场每轮卷积均原样输出。
        float first = rawField[0][0];
        boolean flat = Float.floatToRawIntBits(first) != Float.floatToRawIntBits(-0f);
        for (int x = 0; flat && x < size; x++) {
            for (int z = 0; z < size; z++) {
                if (Float.floatToIntBits(rawField[x][z]) != Float.floatToIntBits(first)) {
                    flat = false;
                    break;
                }
            }
        }
        if (flat) {
            for (int x = 0; x < size; x++) System.arraycopy(rawField[x], 0, smoothField[x], 0, size);
            return;
        }

        for (int iter = 0; iter < iterations; iter++) {

            for (int x = 0; x < size; x++) {
                for (int z = 0; z < size; z++) {

                    float center = src[x][z];

                    // 如果该列为空气（断崖）
                    if (center == Float.NEGATIVE_INFINITY) {
                        dst[x][z] = center;
                        continue;
                    }

                    float deltaSum = 0f;
                    float weight = 0f;

                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {

                            if (dx == 0 && dz == 0) continue;

                            // 将邻域索引钳制在网格边界内。
                            int sx = Math.max(0, Math.min(size - 1, x + dx));
                            int sz = Math.max(0, Math.min(size - 1, z + dz));

                            float h = src[sx][sz];

                            // 跳过空气
                            if (h == Float.NEGATIVE_INFINITY) continue;

                            float w = (dx == 0 || dz == 0) ? 1f : 0.5f;

                            float delta = h - center;
                            if (delta > 0) continue; // 比自身高的地形不纳入考虑，避免被额外抬高产生突变阶梯
                            deltaSum += delta * w;
                            weight += w;
                        }
                    }

                    if (weight == 0) {
                        dst[x][z] = center;
                        continue;
                    }

                    float delta = deltaSum / weight;

                    float h = center + delta;

                    // 不允许超过原始高度
                    if (h > rawField[x][z]) {
                        h = rawField[x][z];
                    }

                    dst[x][z] = h;
                }
            }

            // 交换本轮输入与输出缓冲区。
            float[][] tmp = src;
            src = dst;
            dst = tmp;
        }

        // 偶数轮的结果位于采样场。
        if (src == smoothField) return;
        for (int x = 0; x < size; x++) {
            System.arraycopy(src[x], 0, smoothField[x], 0, size);
        }
    }

    /**
     * 双线性插值获取高度
     * <p>
     * 根据查询位置所在网格的表面类型，自动路由到硬质或软质高度场。
     * 硬质路面与软质地面的平滑结果彼此隔离，互不干扰。
     *
     * <p><b>坐标映射与越界保护。</b>{@code u = worldX - (originX + 0.5)}、{@code v = worldZ - (originZ + 0.5)}；
     * 合法双线性插值区间为 {@code [0, size - 1]} × {@code [0, size - 1]}。未初始化、{@code size < 2}、
     * 非有限坐标，或任一轴超出 {@code [0, size - 1]}（包括网格最外半格与网格外部）时直接返回
     * {@link Float#NEGATIVE_INFINITY}，不做线性外推，让上层退回真实碰撞。恰好落在末格点中心
     * （{@code u == size - 1} 或 {@code v == size - 1}）时索引归并到 {@code size - 2} 且权重取 {@code 1.0}。</p>
     *
     * <p><b>表面路由。</b>使用主格点 {@code surfaceType[x0][z0]}：HARD 读取硬质平滑场，SOFT 读取软质平滑场，
     * 其余返回负无穷。当两列属于不同材质、主格点为 NONE、或所选场在任一角为负无穷时，返回负无穷——即使该角权重为 0。</p>
     *
     * <p>调用线程：物理线程独占（读取可变数组，无同步）。</p>
     *
     * @param worldX 查询点的世界 X 坐标（方块坐标，单位为米）
     * @param worldZ 查询点的世界 Z 坐标（方块坐标，单位为米）
     * @return 高度场表面世界 Y（米）；未初始化、越界、非有限坐标、无表面或四角任一角为断崖/跨材质时返回
     *         {@link Float#NEGATIVE_INFINITY}
     */
    public float getHeight(float worldX, float worldZ) {
        return getHeight((double) worldX, (double) worldZ);
    }

    /**
     * 双精度世界坐标版本的 {@link #getHeight(float, float)}。
     *
     * <p>世界坐标超出 {@code ±8.3e6} 时单精度 {@code float} 已无法表达 0.5 格精度；
     * 本重载先在双精度下减去 {@code originX + 0.5} / {@code originZ + 0.5} 再计算网格索引与权重，
     * 保证远坐标与 GameTest 随机原点下双线性插值不漂移。未初始化、非有限坐标、{@code size < 2}
     * 或越出采样格点中心包络 {@code [0, size - 1]} 时直接返回 {@link Float#NEGATIVE_INFINITY}，
     * 不做线性外推，让消费方安全退回真实碰撞。</p>
     */
    public float getHeight(double worldX, double worldZ) {
        if (!initialized || size < 2 || !Double.isFinite(worldX) || !Double.isFinite(worldZ)) {
            return Float.NEGATIVE_INFINITY;
        }
        // 将世界坐标映射到网格坐标（网格原点为左下角方块中心）
        double u = worldX - (originX + 0.5);
        double v = worldZ - (originZ + 0.5);

        // 越出采样格点中心包络 [0, size - 1] 时拒绝线性外推，返回负无穷让上层退回真实碰撞。
        double maxCoord = size - 1;
        if (u < 0.0 || u > maxCoord || v < 0.0 || v > maxCoord) {
            return Float.NEGATIVE_INFINITY;
        }

        int x0 = (int) Math.floor(u);
        int z0 = (int) Math.floor(v);
        if (x0 >= size - 1) x0 = size - 2;
        if (z0 >= size - 1) z0 = size - 2;

        float fx = (float) (u - x0);   // 插值权重（范围 [0,1]）
        float fz = (float) (v - z0);

        // 根据主格点表面类型选择对应高度场
        SurfaceType type = surfaceType[x0][z0];
        float[][] field;
        if (type == SurfaceType.HARD) {
            field = hardSmoothHeight;
        } else if (type == SurfaceType.SOFT) {
            field = softSmoothHeight;
        } else {
            return Float.NEGATIVE_INFINITY;
        }

        float h00 = field[x0][z0];
        float h10 = field[x0 + 1][z0];
        float h01 = field[x0][z0 + 1];
        float h11 = field[x0 + 1][z0 + 1];

        // 若任一角为断崖，则整点无效
        if (h00 == Float.NEGATIVE_INFINITY ||
                h10 == Float.NEGATIVE_INFINITY ||
                h01 == Float.NEGATIVE_INFINITY ||
                h11 == Float.NEGATIVE_INFINITY) {
            return Float.NEGATIVE_INFINITY;
        }

        float hx0 = h00 + (h10 - h00) * fx;
        float hx1 = h01 + (h11 - h01) * fx;
        return hx0 + (hx1 - hx0) * fz;
    }

    /**
     * 根据局部高度场的中心差分梯度估算表面单位法线。
     * <p>查询点附近缺少完整高度样本时返回竖直向上的单位向量。
     *
     * <p><b>公式与单位。</b>取样步长固定为 {@code eps = 0.5} 米：
     * {@code dx = (getHeight(x + eps, z) - getHeight(x - eps, z)) / (2 * eps)}，
     * {@code dz = (getHeight(x, z + eps) - getHeight(x, z - eps)) / (2 * eps)}；
     * 法线为 {@code normalize(-dx, 1, -dz)}，返回新分配的 JME {@link Vector3f}，指向世界 Y 正方向一侧。</p>
     *
     * <p><b>回退与边界现状。</b>{@code getHeight} 的四个采样中只要有一个是无穷（包括负无穷：无表面、跨材质角点、
     * 断崖、网格外某角为负无穷等），直接返回 {@code (0, 1, 0)}，不会尝试单侧差分。由于取样点偏离查询点 ±0.5 米，
     * 靠近网格边缘或硬软交界的查询即使自身高度有效，也可能因某个偏移采样落到无效区而回退为竖直向上。
     * 平面斜坡的返回值为 {@code normalize(-坡度X, 1, -坡度Z)}。零梯度时 {@code -dx}、{@code -dz} 为负零，
     * 单位化后返回的 x/z 分量可能是 {@code -0.0f}（数值上等于 0，但 JME {@code Vector3f.equals} 区分正负零）；
     * 回退分支返回精确的 {@code (0, 1, 0)}。</p>
     *
     * <p><b>NaN 与异常。</b>不做有限性校验：{@code NaN} 不是无穷，会进入差分并使结果各分量为 NaN
     * （JME 单位化 NaN 长度得到 NaN）。半径小于 1 时 {@code getHeight} 抛出的
     * {@link ArrayIndexOutOfBoundsException} 原样传播。调用线程：物理线程独占；无副作用，不修改高度场。</p>
     *
     * @param x 查询点的世界 X 坐标（方块坐标，单位为米）
     * @param z 查询点的世界 Z 坐标（方块坐标，单位为米）
     * @return 新分配的高度场表面法线向量，指向世界 Y 上方；缺少完整样本/无效区域时为 {@code (0, 1, 0)}；NaN 输入见上
     * @throws ArrayIndexOutOfBoundsException 当高度场半径小于 1（特别是半径 0）时
     */
    public Vector3f getNormal(float x, float z) {
        return getNormal((double) x, (double) z);
    }

    /** 双精度世界坐标版本的 {@link #getNormal(float, float)}，避免大坐标下 {@code x ± 0.5} 舍入丢失。 */
    public Vector3f getNormal(double x, double z) {

        double eps = 0.5;

        float hL = getHeight(x - eps, z);
        float hR = getHeight(x + eps, z);
        float hD = getHeight(x, z - eps);
        float hU = getHeight(x, z + eps);

        if (Float.isInfinite(hL) ||
                Float.isInfinite(hR) ||
                Float.isInfinite(hD) ||
                Float.isInfinite(hU)) {
            return new Vector3f(0, 1, 0);
        }

        float dx = (hR - hL) / (float) (2.0 * eps);
        float dz = (hU - hD) / (float) (2.0 * eps);

        Vector3f n = new Vector3f(-dx, 1f, -dz);
        return n.normalize();
    }

    /**
     * 求解轮胎球面与高度场的真实接触
     * <p>
     * 使用固定点迭代：
     * <p>
     * 1 初始点使用 Bullet 提供的接触点
     * 2 根据高度场法线反推球面接触点
     * 3 更新接触点并重复
     * <p>
     * 由于地形坡度有限，通常 2~3 次即可收敛。
     *
     * <p><b>精确公式（现状，照搬）。</b>设 {@code x0 = initialContact.x}、{@code z0 = initialContact.z}。
     * 当 {@code wheelCenter.subtract(initialContact).lengthSquared() > 1e-6f}（单位米²，即两者距离大于约 1 毫米）时，
     * 最多执行 3 次：{@code h = getHeight(x, z)}；若 {@code h} 为无穷则立即跳出；{@code normal = getNormal(x, z)}；
     * {@code x = wheelCenter.x - normal.x * radius}；{@code z = wheelCenter.z - normal.z * radius}。
     * 距离不大于该阈值时跳过整个循环，直接沿用初始接触点的 X/Z。循环结束后统一取
     * {@code h = getHeight(x, z)}、{@code normal = getNormal(x, z)}，返回
     * {@code ContactResult(contact = (x, h, z), normal, penetration = radius - (wheelCenter.y - h) / normal.y)}。</p>
     *
     * <p><b>语义与单位。</b>坐标与半径单位为米；{@code contact.x/z} 是由球面法线反推的接触点水平位置，
     * {@code contact.y} 是高度场表面高度（不是 {@code wheelCenter.y - radius}，也不做球面圆方程校验）；
     * {@code penetration} 为正值表示侵入、0 表示相切、负值表示分离。迭代没有残差/收敛判据，次数上限固定为 3；
     * 对于平面高度场法线恒定，第一次迭代即到达固定点；台阶/边界附近法线随位置变化时按上式最多迭代三次。
     * 传入的 {@code wheelCenter} 与 {@code initialContact} 不会被修改（{@code subtract} 返回新向量，内部另分配
     * {@code contact}/{@code normal}）。</p>
     *
     * <p><b>无效/非有限输入现状（不做校验）。</b></p>
     * <ul>
     *   <li><b>高度场无效（{@code getHeight} 返回 {@code -Infinity}）时的 X/Z 取决于失效时机：</b>
     *       只有<b>首次读取</b> {@code getHeight(initial.x, initial.z)} 即为 {@code -Infinity}（例如初始点落在空气列、
     *       无地表或主格点 NONE/跨材质插值格）时，循环在尚未执行任何反推赋值前 {@code break}，
     *       {@code x/z} 才保持初始接触点坐标，返回 {@code contact = (initial.x, -Infinity, initial.z)}；
     *       此时法线为 {@code getNormal(initial.x, initial.z)}（该项目前无效，通常回退 {@code (0, 1, 0)}），
     *       {@code penetration} 为 {@code -Infinity}（{@code radius - (+Infinity)}）。</li>
     *   <li><b>后续迭代或最终查询才无效时不回到初始 X/Z：</b>若首次读取有效，某次迭代把 {@code x/z} 反推到
     *       {@code getHeight} 为 {@code -Infinity} 的位置，则下一次迭代读取时 {@code break}；或者循环正常结束（包括
     *       3 次迭代全部执行）后最终 {@code getHeight(x, z)} 才为 {@code -Infinity}。这两种情况下 {@code x/z}
     *       保留的是当时已经反推得到的坐标，而不是初始接触点值；最终返回 {@code contact = (x, -Infinity, z)}，
     *       法线由 {@code getNormal(x, z)} 按该最终位置计算（其偏移采样遇无穷时回退 {@code (0, 1, 0)}，
     *       否则可为有限法线），{@code penetration = radius - (wheelCenter.y - (-Infinity)) / normal.y}，
     *       在 {@code normal.y} 为有限正值时为 {@code -Infinity}，法线含 NaN 时为 NaN。</li>
     *   <li><b>NaN 输入导致循环被整体跳过：</b>{@code wheelCenter} 或 {@code initialContact} 的任一参与
     *       {@code subtract}/{@code lengthSquared} 的坐标分量（x、y 或 z）为 NaN 时，
     *       {@code wheelCenter.subtract(initialContact).lengthSquared()} 为 NaN，阈值比较
     *       {@code NaN > 1e-6f} 为 false，<b>整个固定点循环被跳过</b>，不会进入无穷检查或任何反推赋值；
     *       {@code x/z} 始终保持初始接触点的相应分量。随后最终查询在初始接触点的 {@code (initial.x, initial.z)} 上取高度与法线：
     *       当 {@code initialContact.x} 为 NaN、其余有限且该处主格点可路由到四角有限的 HARD/SOFT 场时，返回
     *       {@code contact = (NaN, NaN, initial.z)}（x 保留初始 NaN、y 为 NaN、z 保持初始有限分量）、
     *       法线三分量为 NaN（{@code getNormal(NaN, z)} 的传播）、{@code penetration = NaN}；仅有 {@code wheelCenter.y}
     *       为 NaN 而初始接触点有限时，结果接触点与法线均取自有限的初始位置，仅 {@code penetration} 公式得到 NaN。
     *       若 {@code initial.x/z} 为 NaN 且该处按 {@link #getHeight} 的 NaN 现状落入 NONE/无效主格点而返回
     *       {@code -Infinity}，则 {@code contact.y} 为 {@code -Infinity}，法线/侵入量按最终位置的无穷规则计算。</li>
     *   <li>{@code radius} 不校验正负/有限；负半径只会原样代入反推与侵入公式，NaN 半径使反推出的 {@code x/z} 变为 NaN。
     *       异常输入不会被修正，也不会抛出校验异常。</li>
     *   <li>{@code wheelCenter} 或 {@code initialContact} 为 {@code null} 时抛出 {@link NullPointerException}；
     *       半径小于 1 时 {@code getHeight} 抛出的 {@link ArrayIndexOutOfBoundsException} 原样传播。</li>
     * </ul>
     *
     * <p><b>线程与职责。</b>物理线程独占调用；本方法只读取高度场数组、不做同步。返回的 {@code ContactResult}
     * 只是一份数据，不会写入 Bullet 的任何接触点、冲量或刚体状态，需由消费方自行应用。</p>
     *
     * @param wheelCenter    轮胎球心的世界坐标，单位为米；不会被修改，不能为 {@code null}
     * @param radius         轮胎半径，单位为米；不校验，应传正的有限值
     * @param initialContact Bullet 提供的初始接触点（世界坐标，米），只使用其 X/Z；不能为 {@code null}
     * @return 迭代求得的高度场接触点、法线与侵入深度；高度场无效时 {@code contact.y} 与 {@code penetration} 为负无穷，
     *         NaN 输入时相应分量为 NaN
     * @throws NullPointerException 当 {@code wheelCenter} 或 {@code initialContact} 为 {@code null} 时
     * @throws ArrayIndexOutOfBoundsException 当高度场半径小于 1（特别是半径 0）时
     */
    public ContactResult solveContact(
            Vector3f wheelCenter,
            float radius,
            Vector3f initialContact) {

        float x = initialContact.x;
        float z = initialContact.z;

        Vector3f normal = new Vector3f();
        if (wheelCenter.subtract(initialContact).lengthSquared() > 1e-6f)
            for (int i = 0; i < 3; i++) {

                float h = getHeight(x, z);

                if (Float.isInfinite(h)) break;

                normal.set(getNormal(x, z));

                // 根据法线反推球面接触点
                x = wheelCenter.x - normal.x * radius;
                z = wheelCenter.z - normal.z * radius;
            }

        float h = getHeight(x, z);

        Vector3f contact = new Vector3f(x, h, z);

        normal.set(getNormal(x, z));

        float penetration =
                radius - (wheelCenter.y - h) / normal.y;

        return new ContactResult(contact, normal, penetration);
    }

    /**
     * 接触求解结果：一次 {@link LocalHeightField#solveContact} 输出的高度场接触点、法线与侵入深度。
     *
     * <p>所有向量为世界坐标、单位为米；{@code penetration} 单位为米，正值表示侵入、负值表示分离。
     * 本 record 的访问器直接返回内部持有的可变 JME {@link Vector3f}，不做防御性拷贝，调用方应只读；
     * record 本身不修改它们，每次 {@code solveContact} 都分配新实例。高度场无效或 NaN 输入时的数值现状见
     * {@link LocalHeightField#solveContact}。</p>
     *
     * @param contact     接触点世界坐标：X/Z 为按法线反推的球面接触水平位置，Y 为高度场高度（米）
     * @param normal      该接触点处的高度场法线（由 {@link #getNormal} 给出或回退的竖直向上向量；可能为 NaN）
     * @param penetration 侵入深度，单位为米；{@code radius - (wheelCenter.y - contact.y) / normal.y}，
     *                    高度场无效时为 {@code -Infinity}，NaN 输入时为 NaN
     */
    public record ContactResult(Vector3f contact, Vector3f normal, float penetration) {
    }
}
