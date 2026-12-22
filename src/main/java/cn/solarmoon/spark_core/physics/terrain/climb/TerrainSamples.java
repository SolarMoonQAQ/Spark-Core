/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.util.terrain.TerrainSamples，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原类的 Java 17/1.20.1 适配副本；修改前必须与 Machine-Max 原副本同步核对，不得静默改变算法、字段顺序、数值常量或边界语义。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection;
import cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import org.jetbrains.annotations.Nullable;

import java.util.function.ToDoubleFunction;

/**
 * 服务端物理线程在一次地形扫描内复用最近的区段引用，把 Spark-Core 的物理方块碰撞快照适配为
 * {@link LocalHeightField}、{@link ClimbRange} 与 {@link ClimbWall} 所需的「方块列顶高」读取器。
 *
 * <p><b>职责边界。</b>本类只读取物理地形快照并给出地表样本/世界顶高，不修改快照或世界，不生成高度场，
 * 也不应用任何接触或驱动；它是「区块碰撞快照 → 高度场/可爬查询」的版本相关适配环。平滑高度场是否生效，
 * 取决于消费方是否使用 {@link LocalHeightField} 返回的数据。</p>
 *
 * <p><b>坐标与单位。</b>输入 {@link BlockPos} 为世界方块坐标；{@link #sample} 返回的局部顶高
 * {@code height} 以<b>该方块自身底面为零</b>，单位为方块（米），范围通常在 {@code [0, 1]}：
 * 完整方块为 {@code 1.0}，非完整形状为碰撞形状的局部最大 Y。{@link #applyAsDouble} 返回
 * {@code 方块Y + 局部顶高}，即方块顶面的世界 Y（米）。没有有效地表时局部顶高与世界顶高均为 {@link Double#NaN}。</p>
 *
 * <p><b>表面分类与采样规则。</b>{@link #sample} 的判定顺序如下（全部基于当前碰撞快照中的 {@code BlockState}）：</p>
 * <ol>
 *   <li>定位并读取最近的 {@link PhysicsChunkSection} 的方块快照；区段不存在（未加载/未构建/未激活发布）或该格为
 *       {@code null}（空气、或无碰撞且未快照的方块、或被 {@code markRemoved}）时返回空样本（NONE / NaN）。</li>
 *   <li>用 {@link LocalHeightField#surfaceOf} 分类：镐/斧可采掘或基岩为 HARD；否则锹可采掘为 SOFT；
 *       其余（包括仅锄可采的干草捆/苔藓块、羊毛等）一律为空样本，即使它有完整碰撞形状。
 *       注意分类只看标签：1.20.1 的矮草（{@code minecraft:grass}）在 {@code mineable/axe} 标签中会被归为 HARD，
 *       但它没有碰撞形状，根本不会进入只保存非空碰撞形状的碰撞快照，因此这里仍返回空样本/NaN。</li>
 *   <li>若 {@code state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)} 为真，
 *       返回共享的 {@code HARD_BLOCK} 或 {@code SOFT_BLOCK}（局部顶高固定 {@code 1.0}），不读取具体形状。</li>
 *   <li>否则取 {@code state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)}：
 *       形状为空返回空样本；非空则返回新样本，局部顶高为 {@code shape.max(Direction.Axis.Y)}。</li>
 * </ol>
 *
 * <p><b>碰撞形状而非轮廓形状。</b>非完整地表的高度取自<b>碰撞</b>形状（与 Bullet 地形碰撞一致），
 * 不是渲染/轮廓形状：例如雪层的碰撞高度为 {@code (layers - 1) * 2 / 16} 方块（1 层碰撞形状为空 → 不成为地表；
 * 4 层为 {@code 0.375}，8 层为 {@code 0.875}），石台阶为 {@code 0.5}。判定使用 {@code EmptyBlockGetter.INSTANCE}
 * 与 {@link BlockPos#ZERO} 作为上下文，因此依赖世界位置或碰撞上下文的形状/完整判定与实际世界形状可能不同，
 * 这是当前实现现状。</p>
 *
 * <p><b>线程安全与快照一致性（重要）。</b>本类是<b>物理线程独占的可变读取器，非线程安全</b>：最近区段引用
 * {@code section} 与缓存坐标 {@code cx/cy/cz} 是普通可变字段，没有同步；不要跨线程共享，也不要交给渲染线程。
 * 它在每次 {@link #sample} 时读取 {@link PhysicsChunkManager} 当前已发布的方块快照：管理器用并发映射与
 * {@code volatile} 引用发布快照，单个引用的读取是安全的，但本类<b>不是事务快照</b>：
 * <ul>
 *   <li>一次 {@link LocalHeightField#rebuild} 或 {@link ClimbWall#find} 的多次采样之间，区段可能被重建并发布新版本，
 *       不同列/不同回调可能读到不同版本的数据。</li>
 *   <li>只缓存最近一个区段的坐标；在多个区段之间来回查询会每次未命中并重新向管理器定位（每次未命中分配
 *       {@code ChunkPos}），缓存只减少同一区段内的定位开销，不会冻结或复制区段内容。</li>
 *   <li>{@code PhysicsChunkSection.getBlockSnapshot} 内部对快照引用的判空与解引用并非原子操作；若恰与
 *       区段销毁/替换并发，理论上存在极小的检查-使用竞态窗口（通常区段只替换不置空）。本类不加锁规避。</li>
 *   <li>方块破坏的即时可见性来自 {@link PhysicsChunkSection#markRemoved} 原地把共享快照的对应槽位设为
 *       {@code null}（无同步的普通数组写）：同一读取器在下一次查询立刻看到空样本，新的读取器在下一物理子步
 *       同样读到空；这是物理线程上的受控写入约定，不是跨线程发布协议。若从非物理线程调用，不保证可见性/一致性。</li>
 * </ul>
 *
 * <p><b>生命周期与异常。</b>构造时捕获 {@code physics.terrainManager} 引用，不创建快照也不加锁；
 * 建议在一次零件扫描/立面搜索内创建并复用，或在同一物理线程上长期保留。参数 {@code physics} 为 {@code null}
 * 时抛出 {@link NullPointerException}；物理地形管理器尚未初始化时会因 Kotlin {@code lateinit} 访问抛出
 * {@link kotlin.UninitializedPropertyAccessException}。{@link #sample} 与 {@link #applyAsDouble} 对
 * {@code null} 坐标不做校验（{@link #applyAsDouble} 直接解引用，抛出 {@link NullPointerException}；
 * {@link #sample} 同样在{@code pos.getX()} 处抛出）。{@link #applyAsDouble} 作为
 * {@link ToDoubleFunction} 可传给 {@link ClimbRange#collect} 与 {@link ClimbWall#find} 的 {@code topAt}。</p>
 *
 * <p><b>来源。</b>行为与字段照搬 Machine-Max 的
 * {@code io.github.sweetzonzi.machine_max.util.terrain.TerrainSamples}，迁移时仅调整包名、公共可见性与 Javadoc。</p>
 */
public final class TerrainSamples implements ToDoubleFunction<BlockPos> {
    /** 局部顶高以方块底面为零，空格与非地表方块用 NaN 表示。 */
    record Surface(SurfaceType type, double height) {}

    private static final Surface EMPTY = new Surface(SurfaceType.NONE, Double.NaN);
    private static final Surface HARD_BLOCK = new Surface(SurfaceType.HARD, 1.0);
    private static final Surface SOFT_BLOCK = new Surface(SurfaceType.SOFT, 1.0);

    private final PhysicsChunkManager manager;
    @Nullable
    private PhysicsChunkSection section;
    private int cx = Integer.MIN_VALUE, cy, cz;

    /**
     * 物理线程为一次零件地形扫描或虚拟立面搜索创建读取器。
     *
     * <p>构造只捕获当前物理世界的地形管理器；第一次 {@link #sample} 才定位区段，之后缓存最近访问的一个区段。
     * 实例有可变缓存，不能跨线程共享；不校验 {@code physics} 非空。</p>
     *
     * @param physics 当前服务端物理世界，不能为 {@code null}；其 {@code terrainManager} 需已初始化
     * @throws NullPointerException 当 {@code physics} 为 {@code null} 时
     * @throws kotlin.UninitializedPropertyAccessException 当地形管理器尚未初始化时（Kotlin lateinit 访问）
     */
    public TerrainSamples(PhysicsLevel physics) {
        manager = physics.getTerrainManager();
    }

    /**
     * 物理线程读取碰撞快照。整块与空格共享固定样本，异形方块保留双精度顶高。
     *
     * <p>按方块坐标所属 section（{@code x >> 4, y >> 4, z >> 4}）检查最近区段缓存；未命中时向
     * {@link PhysicsChunkManager#getSectionForBlockPos} 重新定位并更新缓存。随后经
     * {@code section.getBlockSnapshot(pos)} 读取快照：区段不存在或方块快照为 {@code null} → {@code EMPTY}；
     * 方块分类为 {@code null} → {@code EMPTY}；完整碰撞形状 → 共享的 HARD/SOFT 固定样本（顶高 {@code 1.0}）；
     * 否则取碰撞形状：空形状 → {@code EMPTY}，非空 → 新的 {@code Surface(type, shape.max(Y))}（局部顶高，方块单位）。</p>
     *
     * <p>本方法会更新可变缓存，仅供物理线程调用；每次调用读取当时已发布的数据，不保证多次调用之间版本一致，
     * 具体即时可见性/竞态现状见类说明。</p>
     *
     * @param pos 世界方块位置，调用结束后可复用此坐标，不能为 {@code null}
     * @return 所在方块的地表样本，无碰撞面或不参与高度场时返回空样本（NONE / NaN）；不会返回 {@code null}
     * @throws NullPointerException 当 {@code pos} 为 {@code null} 时
     */
    Surface sample(BlockPos pos) {
        int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
        if (x != cx || y != cy || z != cz) {
            cx = x;
            cy = y;
            cz = z;
            section = manager.getSectionForBlockPos(pos);
        }
        if (section == null) return EMPTY;
        var block = section.getBlockSnapshot(pos);
        if (block == null) return EMPTY;
        var state = block.getState();
        SurfaceType type = LocalHeightField.surfaceOf(state);
        if (type == null) return EMPTY;
        if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return type == SurfaceType.HARD ? HARD_BLOCK : SOFT_BLOCK;
        }
        var shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        return shape.isEmpty() ? EMPTY : new Surface(type, shape.max(Direction.Axis.Y));
    }

    /**
     * 物理线程为可爬方块收集提供世界顶高。
     *
     * <p>返回 {@code pos.getY() + sample(pos).height()}：方块整数 Y 加碰撞形状局部顶高，单位为米（世界 Y）。
     * 空样本的局部顶高为 NaN，因此结果也是 NaN；没有有效地表时调用方（{@link ClimbRange#collect}、
     * {@link ClimbWall#find} 的 {@code topAt}）应把非有限值视为列终止。</p>
     *
     * <p>每次调用都读取当时已发布的最新快照，并更新最近区段缓存；非线程安全，仅供物理线程在一次物理步的扫描内使用。
     * 不是事务快照：同一轮扫描中的不同坐标可能看到不同版本或 {@code markRemoved} 前后的混合状态。</p>
     *
     * @param pos 世界方块位置，不能为 {@code null}；只读，不保留引用
     * @return 顶面世界 Y 高度（米）；无有效地表（空气/非地表/碰撞形状为空/已从快照移除）时返回 {@link Double#NaN}
     * @throws NullPointerException 当 {@code pos} 为 {@code null} 时
     */
    @Override
    public double applyAsDouble(BlockPos pos) {
        return pos.getY() + sample(pos).height();
    }
}
