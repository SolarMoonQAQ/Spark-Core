/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.common.gametest.TerrainSamplesGameTest，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：用例 1 由该 GameTest 适配为 Forge 注解/模板/task 签名并扩展真实快照断言，用例 2/3 为后续扩展；
 *      修改前必须与 Machine-Max 原副本同步核对，不得静默弱化真实快照、非完整形状或 markRemoved 可见性断言。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.gametest;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField;
import cn.solarmoon.spark_core.physics.terrain.climb.TerrainSamples;
import cn.solarmoon.spark_core.util.PPhase;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Predicate;

/**
 * Spark-Core 地形攀爬辅助（{@code physics.terrain.climb}）的 Forge GameTest（{@code runGameTestServer}）。
 *
 * <p>从 Machine-Max 的 NeoForge {@code TerrainSamplesGameTest} 迁移并扩展。差异集中在测试适配与场地：
 * 注解换成 {@code net.minecraftforge.gametest.GameTestHolder/PrefixGameTestTemplate}、holder 为
 * {@code spark_core}、模板改用仓库现有的 {@code empty_platform}（5×3×5，无 {@code part_foundation}），
 * 使用当前 Spark-Core 的 {@code SparkLevel.getPhysicsLevel(level).getTerrainManager()}、
 * {@code SparkLevel.scheduleChunkLoad(level, chunk, yMin, yMax, delay, hold)}（block Y 范围）与
 * {@code physics.submitDelayedTask(PPhase.PRE, 1, ...)} 任务签名。</p>
 *
 * <p><b>场地与显式支撑。</b>实测该 GameTest 服务器中 {@code helper.absolutePos(0,0,0)} 是结构块所在格
 * （世界 Y=-60），模板加载的方块并不位于 helper 相对坐标 y=1 的采样列下方；因此本类只把 {@code empty_platform}
 * 当作 5×3×5 的场地边界，所有用例都在相对 y=0 显式铺设石砖支撑/地板，再在相对 y=1（部分在 y=2）放置待测方块。
 * 不依赖模板自带地板，因此不会因模板内容/放置偏移变化而静默读到错误表面。</p>
 *
 * <p><b>为什么走物理线程。</b>{@link TerrainSamples} 与 {@link LocalHeightField} 是物理线程独占的可变读取器/高度场：
 * 本类的断言都在物理线程任务中执行，经 {@link CompletableFuture} 把成功/异常交回主线程的
 * {@code helper.succeedWhen}；不在主线程直接调用采样，避免违反契约或制造数据竞争。</p>
 *
 * <p><b>真实快照、续约与可见性。</b>用例在主线程摆放方块后，通过公开的 {@code SparkLevel.scheduleChunkLoad}
 * 在 {@code succeedWhen} 的每次重试中续约地形预约（持有 4000 物理步）——实测 GameTestServer 的物理 tick
 * 计数推进远快于墙钟，单次 {@code hold=600} 会在异步构建完成前过期并把 section 待激活标记取消。
 * 物理线程每个物理子步轮询 {@link PhysicsChunkManager#getBlockSnapshotAt} 直到目标方块全部进入碰撞快照，再验证：
 * 石砖完整方块顶高、半砖/雪层的非完整碰撞形状顶高、软硬分类、{@code markRemoved} 对同一读取器即时生效、
 * 以及下一物理子步的新读取器读到被移除的方块。</p>
 *
 * <p><b>批次。</b>自成一档 {@code sparkTerrainClimb}，不注册 {@code @BeforeBatch}/{@code @AfterBatch}。</p>
 */
@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
public final class SparkTerrainClimbGameTest {

    private static final String TEMPLATE = "empty_platform";
    private static final String BATCH = "sparkTerrainClimb";
    private static final int CX = 2;
    private static final int CZ = 2;
    private static final double EPS = 1.0e-4;
    /** 每次续约的物理步持有量；配合主线程每游戏 tick 续约，覆盖异步构建与物理线程轮询。 */
    private static final int TERRAIN_HOLD_TICKS = 4000;

    // =====================================================================
    // 用例 1：迁移自 MM 的半砖高度场与 markRemoved 即时可见性
    // =====================================================================

    /**
     * 主线程铺设等高半砖，物理线程验证平滑高度、方块顶高及破坏后的实时查询。
     *
     * @param helper 提供测试世界、测试结构和异步断言
     */
    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 400)
    public static void heightFieldAndClimbQueriesReadLiveSurfaces(GameTestHelper helper) {
        BlockPos pos = helper.absolutePos(new BlockPos(CX, 1, CZ));
        // 显式在相对 y=0 放中心石砖（与 MM 场景一致，并作为半砖的直接支撑）。
        helper.setBlock(CX, 0, CZ, Blocks.STONE_BRICKS);
        // 铺满高度场，使边缘的低处不会拉低中心高度。
        for (int x = CX - 1; x <= CX + 1; x++) {
            for (int z = CZ - 1; z <= CZ + 1; z++) {
                helper.setBlock(x, 1, z, Blocks.STONE_SLAB);
            }
        }
        Predicate<PhysicsChunkManager> ready = manager -> {
            if (!isBlock(manager, pos.below(), Blocks.STONE_BRICKS)) return false;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (!isBlock(manager, pos.offset(dx, 0, dz), Blocks.STONE_SLAB)) return false;
                }
            }
            return true;
        };
        runOnPhysicsWhenReady(helper, pos, ready, (physics, manager, result) -> {
            TerrainSamples samples = new TerrainSamples(physics);
            // 真实半砖快照：石台阶属于镐可采掘硬质表面，碰撞形状局部顶高 0.5。
            checkNear(pos.getY() + 0.5, samples.applyAsDouble(pos), EPS,
                    "真实半砖快照的 TerrainSamples 顶高应为方块 Y + 0.5");

            LocalHeightField field = new LocalHeightField(1);
            field.rebuild(samples, pos.getX(), pos.getZ(), pos.getY());
            checkNear(pos.getY() + 0.5, field.getHeight(pos.getX() + 0.5f, pos.getZ() + 0.5f), EPS,
                    "平坦半砖的高度场应保留半格顶高（三轮平滑不改变等高面）");

            // 同一次扫描内跨到高空 section：最近区段缓存失效并重查，应读到空样本。
            BlockPos high = pos.above(1 << BlockPos.PACKED_Y_LENGTH);
            check(Double.isNaN(samples.applyAsDouble(high)),
                    "切换到高空区段应读到空格（NaN），实际 " + samples.applyAsDouble(high));
            // 再切回地面区段：缓存重新定位回地面快照，仍应读到半砖顶高。
            checkNear(pos.getY() + 0.5, samples.applyAsDouble(pos), EPS,
                    "回到地面区段应读到半砖顶高，实际 " + samples.applyAsDouble(pos));

            // 模拟碰撞回调在物理线程对快照的即时破坏：同一读取器下一次查询立即读到空格。
            manager.getSectionForBlockPos(pos).markRemoved(pos);
            check(Double.isNaN(samples.applyAsDouble(pos)),
                    "同一读取器应立即反映半砖破坏，实际 " + samples.applyAsDouble(pos));
            check(manager.getBlockSnapshotAt(pos) == null, "markRemoved 后方块快照应为空");
            checkNear(pos.getY(), samples.applyAsDouble(pos.below()), 0.0,
                    "半砖下的石砖应保留整格顶高（方块Y+1 = 半砖所在方块Y）");

            // 下一物理子步的新读取器应读到空格；下面的石砖仍保留整格顶高。
            physics.submitDelayedTask(PPhase.PRE, 1, () -> {
                if (result.isDone()) return null;
                try {
                    TerrainSamples next = new TerrainSamples(physics);
                    check(Double.isNaN(next.applyAsDouble(pos)),
                            "下一物理子步的新读取器应读到空格，实际 " + next.applyAsDouble(pos));
                    checkNear(pos.getY(), next.applyAsDouble(pos.below()), 0.0,
                            "下一物理子步新读取器读到的石砖顶高仍应为整格");
                    result.complete(null);
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                }
                return null;
            });
        });
    }

    // =====================================================================
    // 用例 2：真实快照下的软硬混合高度场（自建石砖地板 + 4 层雪）
    // =====================================================================

    /**
     * 在相对 y=0 铺满 5×5 石砖地板（相对 x,z∈[1,5]），其中相对 (2..3,1,2..3) 四列放 4 层雪（锹可采掘的软质非完整形状）。
     * 验证真实快照下：雪层用碰撞形状顶高 0.375（不是轮廓形状的 0.5）、硬质石砖地板顶高为完整 1.0、
     * 半径 2 高度场能同时采样硬/软两类并在硬软交界的插值格返回负无穷，且软质内部不被更低的硬质地板拉低。
     * <p>高度场中心取相对 (3,1,3)=pos：原点对应相对 (1,0,1)，覆盖相对 x,z∈[1,5] 的全部 25 列，避开结构块所在相对 (0,0)。
     * 必须铺满整个采样网格：实测该世界在 y=-61 存在世界生成的泥土（锹标签 SOFT）；若采样网格有未覆盖列，
     * 这些泥土会成为同一软质场中更低的软质邻居，把雪层经三轮平滑向下拉低（真实快照行为，不是算法缺陷）。</p>
     *
     * @param helper 提供测试世界、测试结构和异步断言
     */
    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 400)
    public static void mixedHardAndSoftSnapshotUsesCollisionShapeHeights(GameTestHelper helper) {
        // 中心取 helper 相对 (3,1,3)：世界坐标 (结构原点 + (3,1,3))；半径 2 的 5×5 网格覆盖相对 x,z∈[1,5]，
        // 完整避开结构块所在相对 (0,0)。(x=5/z=5 超出模板 5×3×5 边界一格，但可由 helper.setBlock 正常放置。)
        BlockPos pos = helper.absolutePos(new BlockPos(3, 1, 3));
        // 必须铺满整个 5×5 网格的 25 列：否则未覆盖列在扫描窗口下端（世界 y=-61）会读到世界生成的泥土（SOFT），
        // 把软质场中的雪层（-58.625）经三轮平滑向下拉低——这是真实快照包含世界生成方块的结果，不是高度场算法缺陷。
        for (int x = 1; x <= 5; x++) {
            for (int z = 1; z <= 5; z++) {
                helper.setBlock(x, 0, z, Blocks.STONE_BRICKS);
            }
        }
        // 相对 (2..3,1,2..3) 的四列雪层：高度场索引 (gx,gz) = (1..2,1..2)。
        BlockState snow4 = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 4);
        for (int x = 2; x <= 3; x++) {
            for (int z = 2; z <= 3; z++) {
                helper.setBlock(x, 1, z, snow4);
            }
        }
        Predicate<PhysicsChunkManager> ready = manager -> {
            // 整个 5×5 网格的 25 列自建石砖地板都必须已进入碰撞快照，避免只看到局部旧快照就提前断言。
            for (int x = 1; x <= 5; x++) {
                for (int z = 1; z <= 5; z++) {
                    if (!isBlock(manager, helper.absolutePos(new BlockPos(x, 0, z)), Blocks.STONE_BRICKS)) return false;
                }
            }
            for (int x = 2; x <= 3; x++) {
                for (int z = 2; z <= 3; z++) {
                    BlockState state = stateAt(manager, helper.absolutePos(new BlockPos(x, 1, z)));
                    if (state == null || !state.is(Blocks.SNOW)
                            || state.getValue(SnowLayerBlock.LAYERS) != 4) return false;
                }
            }
            return true;
        };
        runOnPhysicsWhenReady(helper, pos, ready, (physics, manager, result) -> {
            TerrainSamples samples = new TerrainSamples(physics);
            for (int x = 2; x <= 3; x++) {
                for (int z = 2; z <= 3; z++) {
                    BlockPos snowPos = helper.absolutePos(new BlockPos(x, 1, z));
                    BlockState state = stateAt(manager, snowPos);
                    check(state != null && state.is(Blocks.SNOW), "雪层应已进入真实碰撞快照");
                    // 分类：属于锹可采掘标签、不属于镐/斧标签、不是基岩 -> SOFT。
                    check(state.is(BlockTags.MINEABLE_WITH_SHOVEL), "雪层应在 mineable/shovel 标签中");
                    check(!state.is(BlockTags.MINEABLE_WITH_PICKAXE) && !state.is(BlockTags.MINEABLE_WITH_AXE)
                            && !state.is(Blocks.BEDROCK), "雪层不应归为硬质");
                    check(LocalHeightField.isHeightFieldSurface(state), "雪层应被识别为高度场地表（软质）");

                    double shapeTop = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                            .max(Direction.Axis.Y);
                    checkNear(0.375, shapeTop, 1.0e-6,
                            "4 层雪的碰撞形状顶高应为 (4-1)*2/16 = 0.375（不是轮廓形状的 0.5）");
                    checkNear(snowPos.getY() + shapeTop, samples.applyAsDouble(snowPos), EPS,
                            "软质雪层顶高应为世界方块 Y + 碰撞形状局部顶高");
                }
            }
            // 硬质地板：自建石砖完整方块（相对 y=0，世界 y=-60），顶高 = 方块 Y + 1.0 = pos.y。
            BlockPos floor = pos.below();
            BlockState floorState = stateAt(manager, floor);
            check(floorState != null && floorState.is(Blocks.STONE_BRICKS)
                    && floorState.is(BlockTags.MINEABLE_WITH_PICKAXE), "地板应为镐可采掘硬质石砖");
            check(LocalHeightField.isHeightFieldSurface(floorState), "石砖应被识别为高度场地表（硬质）");
            checkNear(floor.getY() + 1.0, samples.applyAsDouble(floor), EPS,
                    "完整硬质石砖顶高应为世界方块 Y + 1.0");

            // 半径 2（5×5）高度场中心在 pos=(3,1,3)：原点对应相对 (1,0,1)，覆盖相对 x,z∈[1,5] 的全部 25 列。
            // 21 列硬质石砖顶高 pos.y；4 列软质雪层顶高 pos.y+0.375；没有其他材质/世界生成方块混入。
            LocalHeightField field = new LocalHeightField(2);
            field.rebuild(samples, pos.getX(), pos.getZ(), pos.getY());

            // 软质 2×2 内部：取索引 (gx,gz)=(1,1) 雪层格的插值主格点 (x0=z0=1)，四角都在软质场中。
            // 硬质地板顶高 pos.y 低于雪层顶高 pos.y+0.375；软质结果保持 0.375 增量，说明未被更低硬质拉低。
            // 使用 double 重载避免在远坐标（|x| > 8.3e6）处丢失 0.5 格精度。
            double softX = pos.getX() - 0.5;
            double softZ = pos.getZ() - 0.5;
            checkNear(pos.getY() + 0.375, field.getHeight(softX, softZ), EPS,
                    "软质 2×2 内部应返回碰撞形状顶高 pos.y+0.375，不被较低硬质地板拉低");
            // 硬质区域：索引 (gx,gz)=(3,3) 的格中心，主格点 (x0=z0=3)，四角都是硬质石砖地板顶高 pos.y。
            double hardX = pos.getX() + 1.5;
            double hardZ = pos.getZ() + 1.5;
            checkNear(pos.getY(), field.getHeight(hardX, hardZ), EPS,
                    "硬质区域应返回自建石砖地板整格顶高 pos.y");
            // 硬软交界：索引 (gx,gz)=(2,1) 的格中心 x0=2 路由到 SOFT，但四角中 (3,1) 属硬质、在软质场中为 -Infinity，
            // 因此即使查询点位于雪层列中心也整点无效返回 -Infinity。
            checkEquals(Float.NEGATIVE_INFINITY, field.getHeight(pos.getX() + 0.5, pos.getZ() - 0.5),
                    "硬软交界的插值格应返回 -Infinity（四角中任一角不在所选材质场）");
            // 同一点再向左半格（x0=1、四角均在软质场）又恢复为有效软质高度：证实上一查询确实因交界角点失效。
            checkNear(pos.getY() + 0.375, field.getHeight(pos.getX() - 0.25, pos.getZ() - 0.5), EPS,
                    "离开交界插值格回到纯软质四角后应恢复有效高度");
            result.complete(null);
        });
    }

    // =====================================================================
    // 用例 3：真实方块标签与非完整/无碰撞形状分类
    // =====================================================================

    /**
     * 用真实快照验证分类细节：
     * <ul>
     *   <li>雪块（完整方块、锹标签）→ 软质，顶高整格 1.0；</li>
     *   <li>8 层雪（锹标签、非完整形状）→ 软质，顶高 0.875；石台阶（镐标签、非完整形状）→ 硬质，顶高 0.5；</li>
     *   <li>干草捆（仅 {@code mineable/hoe} 标签的完整碰撞方块）→ 不参与高度场（NaN），即使它有完整碰撞形状；</li>
     *   <li>矮草（1.20.1 中位于 {@code mineable/axe} 标签但无碰撞形状）：{@code isHeightFieldSurface} 按斧标签返回
     *       true（HARD 类型），但碰撞形状为空 → 不进入碰撞快照、不成为实际地表样本（NaN）；</li>
     *   <li>1 层雪（锹标签、软质分类，但碰撞形状为空）→ 不进入碰撞快照、不成为地表（NaN）。</li>
     * </ul>
     *
     * @param helper 提供测试世界、测试结构和异步断言
     */
    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 400)
    public static void realTagAndCollisionShapeClassification(GameTestHelper helper) {
        BlockPos pos = helper.absolutePos(new BlockPos(CX, 1, CZ));
        // 显式支撑/对照石砖（相对 y=0，世界 y=-60）：(3,0,0)/(4,0,0) 支撑 1 层/8 层雪；(2,0,2) 是 pos.below() 对照。
        helper.setBlock(3, 0, 0, Blocks.STONE_BRICKS);
        helper.setBlock(4, 0, 0, Blocks.STONE_BRICKS);
        helper.setBlock(CX, 0, CZ, Blocks.STONE_BRICKS);
        // 相对坐标 (x, y, z)；pos 是相对 (2,1,2) 的世界位置。
        helper.setBlock(0, 1, 0, Blocks.SNOW_BLOCK);
        helper.setBlock(1, 1, 0, Blocks.HAY_BLOCK);
        helper.setBlock(2, 1, 0, Blocks.DIRT);
        helper.setBlock(2, 2, 0, Blocks.GRASS); // 1.20.1 的矮草方块（minecraft:grass）；放在泥土上以正常存活。
        helper.setBlock(3, 1, 0, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1));
        helper.setBlock(4, 1, 0, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 8));
        helper.setBlock(0, 1, 1, Blocks.STONE_SLAB);

        BlockPos snowBlock = helper.absolutePos(new BlockPos(0, 1, 0));
        BlockPos hay = helper.absolutePos(new BlockPos(1, 1, 0));
        BlockPos dirt = helper.absolutePos(new BlockPos(2, 1, 0));
        BlockPos grass = helper.absolutePos(new BlockPos(2, 2, 0));
        BlockPos snow1 = helper.absolutePos(new BlockPos(3, 1, 0));
        BlockPos snow8 = helper.absolutePos(new BlockPos(4, 1, 0));
        BlockPos slab = helper.absolutePos(new BlockPos(0, 1, 1));

        Predicate<PhysicsChunkManager> ready = manager -> isBlock(manager, pos.below(), Blocks.STONE_BRICKS)
                && isBlock(manager, snowBlock, Blocks.SNOW_BLOCK)
                && isBlock(manager, hay, Blocks.HAY_BLOCK)
                && isBlock(manager, dirt, Blocks.DIRT)
                && isBlock(manager, snow8, Blocks.SNOW)
                && isBlock(manager, slab, Blocks.STONE_SLAB);

        runOnPhysicsWhenReady(helper, pos, ready, (physics, manager, result) -> {
            TerrainSamples samples = new TerrainSamples(physics);

            // 雪块：完整软质方块（1.0），不是非完整形状。
            BlockState snowBlockState = stateAt(manager, snowBlock);
            check(snowBlockState != null && snowBlockState.is(Blocks.SNOW_BLOCK), "雪块应进入快照");
            check(snowBlockState.is(BlockTags.MINEABLE_WITH_SHOVEL)
                    && !snowBlockState.is(BlockTags.MINEABLE_WITH_PICKAXE)
                    && !snowBlockState.is(BlockTags.MINEABLE_WITH_AXE), "雪块应仅归为软质（锹）");
            check(snowBlockState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                    "雪块应为完整碰撞形状");
            checkNear(snowBlock.getY() + 1.0, samples.applyAsDouble(snowBlock), EPS,
                    "完整软质雪块的顶高应为整格 1.0");

            // 8 层雪：软质、非完整，碰撞形状顶高 (8-1)*2/16 = 0.875。
            BlockState snow8State = stateAt(manager, snow8);
            check(snow8State != null && snow8State.is(Blocks.SNOW)
                    && snow8State.getValue(SnowLayerBlock.LAYERS) == 8, "8 层雪应进入快照");
            check(!snow8State.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                    "8 层雪不是完整方块");
            checkNear(0.875, snow8State.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                    .max(Direction.Axis.Y), 1.0e-6, "8 层雪碰撞形状顶高应为 0.875");
            checkNear(snow8.getY() + 0.875, samples.applyAsDouble(snow8), EPS,
                    "8 层软质雪层的世界顶高应为方块 Y + 0.875");

            // 石台阶：硬质、非完整，碰撞形状顶高 0.5。
            BlockState slabState = stateAt(manager, slab);
            check(slabState != null && slabState.is(Blocks.STONE_SLAB), "石台阶应进入快照");
            check(slabState.is(BlockTags.MINEABLE_WITH_PICKAXE) && !slabState.is(BlockTags.MINEABLE_WITH_SHOVEL),
                    "石台阶应归为硬质（镐）");
            check(!slabState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                    "石台阶不是完整方块");
            checkNear(slab.getY() + 0.5, samples.applyAsDouble(slab), EPS,
                    "非完整硬质石台阶的世界顶高应为方块 Y + 0.5");

            // 干草捆：仅锄可采的完整碰撞方块 -> 快照里有它，但 surfaceOf 返回 null，不参与高度场。
            BlockState hayState = stateAt(manager, hay);
            check(hayState != null && hayState.is(Blocks.HAY_BLOCK), "干草捆应进入碰撞快照");
            check(hayState.is(BlockTags.MINEABLE_WITH_HOE)
                    && !hayState.is(BlockTags.MINEABLE_WITH_PICKAXE)
                    && !hayState.is(BlockTags.MINEABLE_WITH_AXE)
                    && !hayState.is(BlockTags.MINEABLE_WITH_SHOVEL), "干草捆应仅属于 mineable/hoe 标签");
            check(hayState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                    "干草捆应有完整碰撞形状");
            check(!LocalHeightField.isHeightFieldSurface(hayState), "仅锄可采的干草捆不是高度场地表");
            check(Double.isNaN(samples.applyAsDouble(hay)),
                    "仅锄可采的完整碰撞方块应返回 NaN（不参与高度场），实际 " + samples.applyAsDouble(hay));

            // 矮草：1.20.1 中 minecraft:grass 位于 mineable/axe 标签，因此 surfaceOf 按斧标签归为 HARD，
            // isHeightFieldSurface 返回 true；但它没有碰撞形状，不进入碰撞快照通道 A，TerrainSamples 仍为 NaN。
            BlockState grassState = Blocks.GRASS.defaultBlockState();
            check(grassState.is(BlockTags.MINEABLE_WITH_AXE), "1.20.1 中矮草应在 mineable/axe 标签内");
            check(LocalHeightField.isHeightFieldSurface(grassState),
                    "矮草因斧标签被分类为硬质地表类型（分类不等同于有碰撞地表样本）");
            check(manager.getBlockSnapshotAt(grass) == null, "无碰撞植物不进入碰撞快照");
            check(Double.isNaN(samples.applyAsDouble(grass)),
                    "无碰撞矮草不成为高度场地表样本，应返回 NaN，实际 " + samples.applyAsDouble(grass));
            // 它下方的泥土是完整软质地表，顶高仍正常：说明 NaN 来自植物所在格，而不是整列丢失。
            checkNear(dirt.getY() + 1.0, samples.applyAsDouble(dirt), EPS,
                    "矮草下方的泥土应保留完整软质顶高");

            // 1 层雪：BlockState 按锹标签属于软质表面，但碰撞形状为空 -> 不进入快照、不成为地表。
            BlockState snow1State = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1);
            check(LocalHeightField.isHeightFieldSurface(snow1State), "1 层雪按标签仍是软质地表类型");
            check(snow1State.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty(),
                    "1 层雪的碰撞形状为空（轮廓有厚度但碰撞为空）");
            check(manager.getBlockSnapshotAt(snow1) == null, "1 层雪不应进入碰撞快照");
            check(Double.isNaN(samples.applyAsDouble(snow1)),
                    "1 层雪不成为地表，应返回 NaN，实际 " + samples.applyAsDouble(snow1));

            // 空气与完整石砖地板的对照。
            check(Double.isNaN(samples.applyAsDouble(pos.above())), "空气应返回 NaN");
            checkNear(pos.getY(), samples.applyAsDouble(pos.below()), EPS, "石砖地板整格顶高应为 pos.y");
            result.complete(null);
        });
    }

    // =====================================================================
    // 基础设施
    // =====================================================================

    /** 物理线程上的断言体；负责在完成时调用 {@code result.complete(null)}，或经轮询器把异常交回主线程。 */
    @FunctionalInterface
    private interface PhysicsAction {
        void run(PhysicsLevel physics, PhysicsChunkManager manager, CompletableFuture<Void> result);
    }

    /**
     * 在主线程登记/续约地形预约并启动物理线程轮询，直到 {@code ready} 为真才执行 {@code action}。
     * 主线程通过 {@code helper.succeedWhen} 每 tick 等待 {@code result} 完成；失败时用
     * {@code helper.assertTrue(false, ...)} 转成 GameTest 断言异常，让框架在超时后报告失败原因而不是让服务器 tick 崩溃。
     */
    private static void runOnPhysicsWhenReady(GameTestHelper helper, BlockPos scheduleCenter,
                                              Predicate<PhysicsChunkManager> ready, PhysicsAction action) {
        ServerLevel level = helper.getLevel();
        CompletableFuture<Void> result = new CompletableFuture<>();
        boolean[] started = {false};
        helper.succeedWhen(() -> {
            if (result.isDone()) {
                try {
                    result.join();
                } catch (CompletionException error) {
                    Throwable cause = error.getCause() == null ? error : error.getCause();
                    helper.assertTrue(false, "物理线程地形断言失败: " + cause);
                }
                return;
            }
            PhysicsLevel physics = SparkLevel.getPhysicsLevel(level);
            // 每个游戏 tick 续约一次地形预约（租约取更晚过期并保持激活来源），直到物理线程断言完成；
            // GameTestServer 的物理 tick 计数推进很快，单次 hold 可能在异步构建/断言完成前过期。
            // 覆盖场地周围可能跨区块的 3×3 个 chunk；只预约地面附近这一节（pos.y-1 .. pos.y）。
            ChunkPos centerChunk = new ChunkPos(scheduleCenter);
            ChunkPos.rangeClosed(
                            new ChunkPos(centerChunk.x - 1, centerChunk.z - 1),
                            new ChunkPos(centerChunk.x + 1, centerChunk.z + 1))
                    .forEach(chunk -> SparkLevel.scheduleChunkLoad(level, chunk,
                            scheduleCenter.getY() - 1, scheduleCenter.getY(), 0, TERRAIN_HOLD_TICKS));
            if (!started[0]) {
                submitPoll(physics, ready, action, result);
                started[0] = true;
            }
            // 尚未完成时抛出 GameTest 断言 -> succeedWhen 下一 tick 重试；超时后报告最后异常。
            helper.assertTrue(result.isDone(), "等待目标方块进入物理碰撞快照并跨过物理子步");
            result.join();
        });
    }

    /** 在物理线程的下一物理子步检查就绪条件；未就绪则继续预约下一子步，就绪后只执行一次断言体。 */
    private static void submitPoll(PhysicsLevel physics, Predicate<PhysicsChunkManager> ready,
                                   PhysicsAction action, CompletableFuture<Void> result) {
        physics.submitDelayedTask(PPhase.PRE, 1, () -> {
            if (result.isDone()) return null;
            try {
                PhysicsChunkManager manager = physics.getTerrainManager();
                if (!ready.test(manager)) {
                    submitPoll(physics, ready, action, result);
                    return null;
                }
                action.run(physics, manager, result);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
            return null;
        });
    }

    private static boolean isBlock(PhysicsChunkManager manager, BlockPos worldPos, Block block) {
        BlockState state = stateAt(manager, worldPos);
        return state != null && state.is(block);
    }

    private static BlockState stateAt(PhysicsChunkManager manager, BlockPos worldPos) {
        var snapshot = manager.getBlockSnapshotAt(worldPos);
        return snapshot == null ? null : snapshot.getState();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void checkEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + "：预期 " + expected + "，实际 " + actual);
        }
    }

    private static void checkNear(double expected, double actual, double eps, String message) {
        if (!(Math.abs(expected - actual) <= eps)) {
            throw new AssertionError(message + "：预期 " + expected + "（容差 " + eps + "），实际 " + actual);
        }
    }
}
