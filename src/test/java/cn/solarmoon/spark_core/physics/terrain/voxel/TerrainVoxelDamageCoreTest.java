package cn.solarmoon.spark_core.physics.terrain.voxel;

import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 地形 16³ 微体素破坏核心算法单元测试（纯逻辑，无需启动世界）。
 */
class TerrainVoxelDamageCoreTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 内存网格 Provider，用于隔离测试切片遍历、跨块雕刻与多材质混合阻力。 */
    private static final class InMemoryGrid implements VoxelBlockProvider {
        final Map<Long, BlockState> blocks = new HashMap<>();
        final Map<Long, BlockVoxelDamage> damages = new HashMap<>();

        void setBlock(int bx, int by, int bz, BlockState state) {
            blocks.put(BlockPos.asLong(bx, by, bz), state);
        }

        int carveCone(Vec3 start, Vec3 end, float startR, float endR, VoxelCarveProfile profile) {
            int[] total = {0};
            VoxelCarveMath.forEachBlockInCone(start, end, startR, endR, profile, (bx, by, bz) -> {
                long key = BlockPos.asLong(bx, by, bz);
                BlockState st = blocks.get(key);
                if (st == null) return kotlin.Unit.INSTANCE;
                long[] solid = VoxelSolidMaskCache.getMask(st);
                BlockVoxelDamage existing = damages.get(key);
                long[] delta = VoxelCarveMath.computeConeDelta(
                    new BlockPos(bx, by, bz),
                    solid,
                    existing != null ? existing.getCarvedMask() : null,
                    null,
                    start, end, startR, endR, profile
                );
                if (delta != null) {
                    BlockVoxelDamage dmg = damages.computeIfAbsent(key, k -> new BlockVoxelDamage());
                    total[0] += dmg.mergeCarvedMask(delta, solid);
                }
                return kotlin.Unit.INSTANCE;
            });
            return total[0];
        }

        int carveSphere(Vec3 center, float radius, VoxelCarveProfile profile) {
            int[] total = {0};
            VoxelCarveMath.forEachBlockInSphere(center, radius, profile, (bx, by, bz) -> {
                long key = BlockPos.asLong(bx, by, bz);
                BlockState st = blocks.get(key);
                if (st == null) return kotlin.Unit.INSTANCE;
                long[] solid = VoxelSolidMaskCache.getMask(st);
                BlockVoxelDamage existing = damages.get(key);
                long[] delta = VoxelCarveMath.computeSphereDelta(
                    new BlockPos(bx, by, bz),
                    solid,
                    existing != null ? existing.getCarvedMask() : null,
                    null,
                    center, radius, profile
                );
                if (delta != null) {
                    BlockVoxelDamage dmg = damages.computeIfAbsent(key, k -> new BlockVoxelDamage());
                    total[0] += dmg.mergeCarvedMask(delta, solid);
                }
                return kotlin.Unit.INSTANCE;
            });
            return total[0];
        }

        double integrateEffectiveThickness(Vec3 start, Vec3 end, float probeRadius) {
            double[] sum = {0.0};
            VoxelSliceWalker.walk(this, start, end, probeRadius, slice -> {
                sum[0] += slice.thickness() * slice.solidFillRatio();
                return true;
            });
            return sum[0];
        }

        @Override
        public BlockState getSolidBlockState(int bx, int by, int bz) {
            return blocks.get(BlockPos.asLong(bx, by, bz));
        }

        @Override
        public long[] getOriginalSolidMask(BlockState state) {
            return VoxelSolidMaskCache.getMask(state);
        }

        @Override
        public boolean isFullSolidCube(BlockState state) {
            return VoxelSolidMaskCache.isFullCube(state);
        }

        @Override
        public boolean hasHoleDamage(int bx, int by, int bz) {
            return damages.containsKey(BlockPos.asLong(bx, by, bz));
        }

        @Override
        public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
            BlockVoxelDamage dmg = damages.get(BlockPos.asLong(bx, by, bz));
            return dmg != null && VoxelBitMath.isBitSet(dmg.getCarvedMask(), localIndex);
        }
    }

    @Test
    void isotropyHoldsForAxisAlignedAndDiagonalRays() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        // 0 度正射 X 轴，穿透 1m 石块
        double straight = grid.integrateEffectiveThickness(new Vec3(-1.0, 0.5, 0.5), new Vec3(2.0, 0.5, 0.5), 0f);
        assertEquals(1.0, straight, 1e-4, "正射 1m 完整方块等效厚度应为 1.0");

        // 45 度斜射 XY 平面，穿透对角线 sqrt(2)
        double diagonal = grid.integrateEffectiveThickness(new Vec3(-0.5, -0.5, 0.5), new Vec3(1.5, 1.5, 0.5), 0f);
        assertEquals(Math.sqrt(2.0), diagonal, 0.08, "45° 对角斜射等效厚度应接近 sqrt(2)");
    }

    @Test
    void smallPinholeReducesLargeShellEnergyConsumptionAcrossSameDepth() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.53125, 0.53125); // 精确对准 (ly=8, lz=8) 中心
        Vec3 end = new Vec3(1.5, 0.53125, 0.53125);

        // 先测大口径炮弹（r=0.13m → rCells=2 → K=13）直接打完整墙的等效实心厚度
        float bigShellRadius = 0.13f;
        int footprintK = VoxelSliceWalker.footprintCountForRadius(bigShellRadius);
        assertEquals(13, footprintK);

        double intactResistance = grid.integrateEffectiveThickness(start, end, bigShellRadius);
        assertEquals(1.0, intactResistance, 1e-3);

        // 小口径步枪弹先打穿 1 格宽小孔（半径 0.01m，平整切口）
        int carvedByRifle = grid.carveCone(start, end, 0.01f, 0.01f, VoxelCarveProfile.CLEAN);
        assertEquals(16, carvedByRifle, "细步枪弹应沿中心线挖通 16 格微体素");

        // 另一发步枪弹从同一个小孔射入：阻力应为 0（完全无损穿过）
        double secondRifleResistance = grid.integrateEffectiveThickness(start, end, 0f);
        assertEquals(0.0, secondRifleResistance, 1e-6, "后续细弹应无损穿过已有弹孔");

        // 大口径炮弹从同方向射入：穿透深度依然是 1.0m，但每片只有 12/13 为实心，消耗能量理应严格降低 1/13
        double[] minDist = {Double.POSITIVE_INFINITY};
        double[] maxDist = {Double.NEGATIVE_INFINITY};
        double[] effectiveThickness = {0.0};
        VoxelSliceWalker.walk(grid, start, end, bigShellRadius, slice -> {
            minDist[0] = Math.min(minDist[0], slice.startDistance());
            maxDist[0] = Math.max(maxDist[0], slice.endDistance());
            effectiveThickness[0] += slice.thickness() * slice.solidFillRatio();
            return true;
        });

        assertEquals(1.0, maxDist[0] - minDist[0], 1e-3, "大炮弹穿越的总深度应仍为 1.0m");
        assertEquals(12.0 / 13.0, effectiveThickness[0], 0.02, "大炮弹穿过已有小孔时能耗应按 (K-1)/K 降低");
    }

    @Test
    void partialPenetrationDrillsBlindHoleThenSecondShotBreaksThrough() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.53125, 0.53125);
        Vec3 end = new Vec3(1.5, 0.53125, 0.53125);
        double penBudget = 0.55; // 只够穿 0.55m 石头

        // 第一发：穿深耗尽停在方块内 0.55m 处（距起点 0.5 + 0.55 = 1.05m）
        double[] remaining1 = {penBudget};
        double[] stopDist1 = {Double.NaN};
        VoxelSliceWalker.walk(grid, start, end, 0f, slice -> {
            double cost = slice.thickness() * slice.solidFillRatio();
            if (remaining1[0] >= cost) {
                remaining1[0] -= cost;
                return true;
            }
            stopDist1[0] = slice.startDistance() + slice.thickness() * (remaining1[0] / cost);
            return false;
        });
        assertFalse(Double.isNaN(stopDist1[0]), "第一发应停在方块内部");
        assertEquals(1.05, stopDist1[0], 1e-3);

        // 按精确停点挖出盲孔
        Vec3 stopPoint = new Vec3(start.x + stopDist1[0], start.y, start.z);
        grid.carveCone(new Vec3(0.0, start.y, start.z), stopPoint, 0.01f, 0.01f, VoxelCarveProfile.CLEAN);

        // 第二发同样穿深（0.55m）：飞过前 0.55m 盲孔后，只剩 ~0.45m 实心，应该直接穿通！
        double[] remaining2 = {penBudget};
        boolean[] stopped2 = {false};
        VoxelSliceWalker.walk(grid, start, end, 0f, slice -> {
            double cost = slice.thickness() * slice.solidFillRatio();
            if (remaining2[0] >= cost) {
                remaining2[0] -= cost;
                return true;
            }
            stopped2[0] = true;
            return false;
        });
        assertFalse(stopped2[0], "第二发应借由第一发挖出的盲孔顺利穿通整块石头");
        assertTrue(remaining2[0] > 0.05, "穿通后应仍有富余穿深");
    }

    @Test
    void mixedMaterialSeamReportsBothBlocksWithExactVoxelCounts() {
        InMemoryGrid grid = new InMemoryGrid();
        // 左半 (z=0) 为木板，右半 (z=1) 为铁块，炮弹沿 X 轴擦着 z=1.0 接缝飞过
        grid.setBlock(0, 0, 0, Blocks.OAK_PLANKS.defaultBlockState());
        grid.setBlock(0, 0, 1, Blocks.IRON_BLOCK.defaultBlockState());

        Vec3 start = new Vec3(-0.5, 0.5, 1.0);
        Vec3 end = new Vec3(1.5, 0.5, 1.0);
        float radius = 0.13f; // rCells=2, K=13

        boolean[] sawMixedSlice = {false};
        VoxelSliceWalker.walk(grid, start, end, radius, slice -> {
            assertEquals(13, slice.footprintVoxelCount());
            assertEquals(13, slice.solidVoxelCount());
            if (slice.entryCount() == 2) {
                sawMixedSlice[0] = true;
                int sum = slice.solidVoxelCount(0) + slice.solidVoxelCount(1);
                assertEquals(slice.solidVoxelCount(), sum, "各材质体素数之和应严格等于切片实心总数");
                assertNotEquals(slice.blockState(0), slice.blockState(1));
            }
            return true;
        });
        assertTrue(sawMixedSlice[0], "擦过木铁交界时切片应同时汇报两种材质");
    }

    @Test
    void taperedConeCarvesWiderExitThanEntry() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());

        grid.carveCone(
            new Vec3(0.0, 0.5, 0.5),
            new Vec3(1.0, 0.5, 0.5),
            0.05f,  // 入口窄
            0.25f,  // 出口扩口崩落
            VoxelCarveProfile.CLEAN
        );

        BlockVoxelDamage dmg = grid.damages.get(BlockPos.asLong(0, 0, 0));
        assertNotNull(dmg);

        int entryFaceHoles = 0;
        int exitFaceHoles = 0;
        for (int ly = 0; ly < 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                if (VoxelBitMath.isBitSet(dmg.getCarvedMask(), 0, ly, lz)) entryFaceHoles++;
                if (VoxelBitMath.isBitSet(dmg.getCarvedMask(), 15, ly, lz)) exitFaceHoles++;
            }
        }
        assertTrue(entryFaceHoles > 0, "入口面应有开孔");
        assertTrue(exitFaceHoles > entryFaceHoles * 3, "圆台出口面开孔面积应显著大于入口面");
    }

    @Test
    void sphereCarveSpansBlockBoundaryAndSmallRadiusStillCarvesAtLeastOneVoxel() {
        InMemoryGrid grid = new InMemoryGrid();
        grid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());
        grid.setBlock(1, 0, 0, Blocks.STONE.defaultBlockState());

        // 球心恰好落在两块石头交界 (1.0, 0.5, 0.5)，两块都应被削出缺口
        int carved = grid.carveSphere(new Vec3(1.0, 0.5, 0.5), 0.25f, VoxelCarveProfile.rough(0.4f, 42));
        assertTrue(carved > 20);
        assertTrue(grid.hasHoleDamage(0, 0, 0));
        assertTrue(grid.hasHoleDamage(1, 0, 0));

        // 极小半径跳弹点：保底至少挖掉 1 格微体素
        InMemoryGrid ricochetGrid = new InMemoryGrid();
        ricochetGrid.setBlock(0, 0, 0, Blocks.STONE.defaultBlockState());
        int tiny = ricochetGrid.carveSphere(new Vec3(0.02, 0.5, 0.5), 0.005f, VoxelCarveProfile.CLEAN);
        assertTrue(tiny >= 1, "极小半径点挖洞也应保底挖掉至少 1 格微体素");
    }

    @Test
    void bitmaskTrimExpandAndMergeAreLosslessAndIdempotent() {
        BlockVoxelDamage dmg = new BlockVoxelDamage();
        long[] delta = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(delta, 0, 0, 0);
        VoxelBitMath.setBit(delta, 15, 7, 3);

        int first = dmg.mergeCarvedMask(delta, VoxelBitMath.FULL_BLOCK_MASK);
        int second = dmg.mergeCarvedMask(delta, VoxelBitMath.FULL_BLOCK_MASK);
        assertEquals(2, first);
        assertEquals(0, second, "重复合入同一掩码应幂等返回 0");

        long[] trimmed = VoxelBitMath.trimTrailingZeros(dmg.getCarvedMask());
        assertTrue(trimmed.length < VoxelBitMath.WORD_COUNT, "尾部全 0 应被压缩截断");
        long[] expanded = VoxelBitMath.expandToFull(trimmed);
        assertArrayEquals(dmg.getCarvedMask(), expanded, "截断并还原后位图应完全一致");
    }

    @Test
    void compactMaskRleRoundTripsAndSavesBandwidth() {
        // 1) 沿 Z 切开的半削球面（含大量全 -1 与全 0 行）：应高比例压缩且无损还原
        long[] zCarved = VoxelCarveMath.computeSphereDelta(
            new BlockPos(0, 0, 0),
            VoxelBitMath.FULL_BLOCK_MASK,
            null, null,
            new Vec3(0.5, 0.5, -0.3),
            0.95f,
            VoxelCarveProfile.rough(0.6f, 12345)
        );
        assertNotNull(zCarved);

        FriendlyByteBuf bufZ = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(bufZ, zCarved);
        int zBytes = bufZ.readableBytes();
        assertArrayEquals(zCarved, VoxelBitMath.readCompactMask(bufZ), "Z 轴球面 RLE 编解码应无损还原");
        assertTrue(zBytes < 256, "Z 轴球面 RLE 编码应远小于 512 字节，实际=" + zBytes);

        // 2) 细子弹穿孔（稀疏非零字）：应压到极小字节数
        long[] bulletCarved = VoxelCarveMath.computeConeDelta(
            new BlockPos(0, 0, 0),
            VoxelBitMath.FULL_BLOCK_MASK,
            null, null,
            new Vec3(0.5, 0.5, 0.0),
            new Vec3(0.5, 0.5, 1.0),
            0.08f, 0.10f,
            VoxelCarveProfile.rough(0.35f, 77)
        );
        assertNotNull(bulletCarved);
        FriendlyByteBuf bufB = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(bufB, bulletCarved);
        int bBytes = bufB.readableBytes();
        assertArrayEquals(bulletCarved, VoxelBitMath.readCompactMask(bufB), "细弹孔 RLE 编解码应无损还原");
        assertTrue(bBytes < 350, "细弹孔 RLE 编码应远小于 512 字节，实际=" + bBytes);

        // 3) 沿 X 切开的噪声球面：通用重复字 RLE 无损还原
        long[] xCarved = VoxelCarveMath.computeSphereDelta(
            new BlockPos(0, 0, 0),
            VoxelBitMath.FULL_BLOCK_MASK,
            null, null,
            new Vec3(-0.3, 0.5, 0.5),
            0.95f,
            VoxelCarveProfile.rough(0.6f, 12345)
        );
        assertNotNull(xCarved);
        FriendlyByteBuf bufX = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(bufX, xCarved);
        assertArrayEquals(xCarved, VoxelBitMath.readCompactMask(bufX), "X 轴噪声球面 RLE 编解码应无损还原");

        FriendlyByteBuf emptyBuf = new FriendlyByteBuf(Unpooled.buffer());
        VoxelBitMath.writeCompactMask(emptyBuf, new long[VoxelBitMath.WORD_COUNT]);
        assertEquals(1, emptyBuf.readableBytes());
        assertEquals(0, VoxelBitMath.readCompactMask(emptyBuf).length);
    }

    @Test
    void sectionVoxelOpsPayloadRoundTripsCompactly() {
        short[] indices = new short[40];
        short[] radii = new short[40];
        for (int i = 0; i < 40; i++) {
            indices[i] = (short) (i * 17);
            radii[i] = VoxelBitMath.quantizeRadius(1.5f + i * 0.02f);
        }
        SectionVoxelOpsPayload original = new SectionVoxelOpsPayload(
            SectionPos.of(2, -4, -3),
            java.util.List.of(
                new SectionVoxelOpsPayload.Op.PerBlockSphere(10.5, -57.5, -40.2, 0.65f, 98765, indices, radii),
                new SectionVoxelOpsPayload.Op.ConeCarve(0.0, 0.5, 0.5, 1.0, 0.5, 0.5, 0.08f, 0.12f, 0.35f, 42, new short[]{5}),
                new SectionVoxelOpsPayload.Op.ClearBlocks(new short[]{12, 34})
            )
        );

        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        SectionVoxelOpsPayload.getSTREAM_CODEC().encode(buf, original);
        int totalBytes = buf.readableBytes();
        assertTrue(totalBytes < 350, "40 块爆炸壳层 + 圆台 + 清理原语总包应极小，实际=" + totalBytes);

        SectionVoxelOpsPayload decoded = SectionVoxelOpsPayload.getSTREAM_CODEC().decode(buf);
        assertEquals(original.getSectionPos(), decoded.getSectionPos());
        assertEquals(3, decoded.getOps().size());
        SectionVoxelOpsPayload.Op.PerBlockSphere pbs = (SectionVoxelOpsPayload.Op.PerBlockSphere) decoded.getOps().get(0);
        assertEquals(40, pbs.getLocalIndices().length);
        assertArrayEquals(indices, pbs.getLocalIndices());
        assertArrayEquals(radii, pbs.getQuantizedRadii());
        assertEquals(VoxelBitMath.dequantizeRadius(radii[10]), VoxelBitMath.dequantizeRadius(pbs.getQuantizedRadii()[10]), 1e-6f);
    }

    @Test
    void floatingIslandAndDanglingNeedleArePrunedWhileSupportedVeneerSurvives() {
        // 仅 -Z (dir=4) 有实心支撑邻块，其余 5 面为空气
        VoxelFloatingPruner.NeighborSupportProvider backWall =
            dir -> dir == 4 ? VoxelBitMath.FULL_BLOCK_MASK : null;

        // 构造：z=0 紧贴后墙的 16x16 薄层（256 体素）+ 一根 1 体素悬针 (7,7,1) + 一块悬空的 3x3x3 浮岛 (6..8,6..8,10..12)
        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        java.util.Arrays.fill(holes, -1L);
        // 保留 z=0 贴墙薄层
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                clearBit(holes, VoxelBitMath.index(x, y, 0));
            }
        }
        // 保留悬针 (7,7,1)（仅靠 (7,7,0) 1 个面挂着）
        clearBit(holes, VoxelBitMath.index(7, 7, 1));
        // 保留悬空 3x3x3 浮岛（27 体素）
        for (int z = 10; z <= 12; z++) {
            for (int y = 6; y <= 8; y++) {
                for (int x = 6; x <= 8; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }

        long[] pruned = VoxelFloatingPruner.computePruneDelta(VoxelBitMath.FULL_BLOCK_MASK, holes, backWall);
        assertNotNull(pruned, "应剪除悬针与悬空浮岛");
        assertEquals(28, VoxelBitMath.countBits(pruned), "应恰好剪掉 1 根悬针 + 27 格浮岛 = 28 体素");
        assertTrue(VoxelBitMath.isBitSet(pruned, 7, 7, 1), "单邻悬针应被修剪");
        assertTrue(VoxelBitMath.isBitSet(pruned, 7, 7, 11), "悬空浮岛内部体素应被剪除");
        assertFalse(VoxelBitMath.isBitSet(pruned, 0, 0, 0), "紧贴实心后墙的薄层边角不得被误删");
        assertFalse(VoxelBitMath.isBitSet(pruned, 7, 7, 0), "紧贴实心后墙的薄层中心不得被误删");
    }

    @Test
    void skyblockWithSixAirNeighborsKeepsLargestComponentAndPrunesDetachedFragment() {
        // 6 面皆为空气（MC 浮空块）
        VoxelFloatingPruner.NeighborSupportProvider allAir = dir -> null;

        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        java.util.Arrays.fill(holes, -1L);
        // 主体 6x6x6（216 体素）
        for (int z = 1; z <= 6; z++) {
            for (int y = 1; y <= 6; y++) {
                for (int x = 1; x <= 6; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }
        // 分离出的小碎片 2x2x2（8 体素）
        for (int z = 12; z <= 13; z++) {
            for (int y = 12; y <= 13; y++) {
                for (int x = 12; x <= 13; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }

        long[] pruned = VoxelFloatingPruner.computePruneDelta(VoxelBitMath.FULL_BLOCK_MASK, holes, allAir);
        assertNotNull(pruned);
        assertEquals(8, VoxelBitMath.countBits(pruned), "浮空块应保留 216 格主体，仅剪掉 8 格分离碎片");
        assertTrue(VoxelBitMath.isBitSet(pruned, 12, 12, 12));
        assertFalse(VoxelBitMath.isBitSet(pruned, 3, 3, 3));
    }

    @Test
    void completelySeveredChunkWithSupportedFloorIsFullyPruned() {
        // 仅底面 -Y (dir=2) 有实心支撑，块内仅在 y=6..9 悬着一块 4x4x4
        VoxelFloatingPruner.NeighborSupportProvider floorOnly =
            dir -> dir == 2 ? VoxelBitMath.FULL_BLOCK_MASK : null;

        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        java.util.Arrays.fill(holes, -1L);
        for (int z = 6; z <= 9; z++) {
            for (int y = 6; y <= 9; y++) {
                for (int x = 6; x <= 9; x++) {
                    clearBit(holes, VoxelBitMath.index(x, y, z));
                }
            }
        }

        long[] pruned = VoxelFloatingPruner.computePruneDelta(VoxelBitMath.FULL_BLOCK_MASK, holes, floorOnly);
        assertNotNull(pruned);
        assertEquals(64, VoxelBitMath.countBits(pruned), "完全脱离支撑底面的悬空残块应整块剪净");
    }

    @Test
    void voxelBlockClipperPassesThroughHoleAndHitsCavityWallPrecisely() {
        BlockPos pos = new BlockPos(10, 64, -5);
        // 沿 Z 轴在方块正中挖出一个半径 0.25m 的通孔
        long[] holes = VoxelCarveMath.computeConeDelta(
            pos, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(10.5, 64.5, -5.0),
            new Vec3(10.5, 64.5, -4.0),
            0.25f, 0.25f,
            VoxelCarveProfile.CLEAN
        );
        assertNotNull(holes);

        // 1) 正中穿孔射线：应完全穿过返回 null
        var passHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -6.0),
            new Vec3(10.5, 64.5, -3.0),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNull(passHit, "沿通孔中心穿行的射线必须无阻挡穿过受损方块");

        // 2) 从通孔内部起飞的射线（模拟慢速箭矢下一 tick 从洞内续飞）：也应穿过返回 null
        var insidePassHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -4.5),
            new Vec3(10.5, 64.5, -3.5),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNull(insidePassHit, "从弹孔内部出发的射线不得被困在方块内");

        // 3) 斜向射入洞口并撞击弹孔内侧壁：应命中块内精确位置而非方块外表面 (z=-5.0)
        var wallHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.5, 64.5, -5.5),
            new Vec3(10.95, 64.5, -4.2),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNotNull(wallHit, "斜射入弹孔内壁的射线应命中剩余实心微体素");
        assertEquals(pos, wallHit.getBlockPos());
        assertTrue(wallHit.getLocation().z > -4.95,
            "命中点应深入弹孔内壁而非停在方块外表面 z=-5.0，实际=" + wallHit.getLocation());

        // 4) 射向未受损边缘区域：应精准停在方块外表面 z=-5.0 且法线朝 NORTH (-Z)
        var rimHit = VoxelBlockClipper.clipSingleMask(
            new Vec3(10.1, 64.1, -6.0),
            new Vec3(10.1, 64.1, -3.0),
            pos, VoxelBitMath.FULL_BLOCK_MASK, holes
        );
        assertNotNull(rimHit);
        assertEquals(net.minecraft.core.Direction.NORTH, rimHit.getDirection());
        assertEquals(-5.0, rimHit.getLocation().z, 1e-4);
    }

    @Test
    void halfVoxelCollisionDropsCarvedOctantsAndKeepsSmallBulletHolesUnchanged() {
        VoxelSolidMaskCache.Entry fullEntry = new VoxelSolidMaskCache.Entry(
            VoxelBitMath.FULL_BLOCK_MASK,
            VoxelBitMath.VOXEL_COUNT,
            true,
            0xFF,
            new int[]{512, 512, 512, 512, 512, 512, 512, 512}
        );

        // 1) 细子弹穿孔：每个 0.5m 象限仅挖去极少体素，有效半格掩码应保持 UNCHANGED（零物理重建）
        long[] smallBullet = VoxelCarveMath.computeConeDelta(
            BlockPos.ZERO, VoxelBitMath.FULL_BLOCK_MASK, null, null,
            new Vec3(0.5, 0.5, 0.0), new Vec3(0.5, 0.5, 1.0),
            0.08f, 0.08f, VoxelCarveProfile.CLEAN
        );
        assertNotNull(smallBullet);
        assertEquals(VoxelHalfCollision.UNCHANGED,
            VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, smallBullet, 0.20f),
            "细弹孔不得改变 2x2x2 半格碰撞");

        // 2) 掏空整个上半层 (y ∈ 8..15)：高 4 位清零，仅留低 4 位 (0x0F = 下半砖)
        long[] upperHalfCarved = new long[VoxelBitMath.WORD_COUNT];
        for (int z = 0; z < 16; z++) {
            for (int y = 8; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    VoxelBitMath.setBit(upperHalfCarved, x, y, z);
                }
            }
        }
        assertEquals(0x0F,
            VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, upperHalfCarved, 0.20f),
            "掏空上半层后应降采样为下半砖 0x0F");

        // 3) 仅掏空 (+X,+Y,+Z) 一角象限 (bit 7 = 0x80)：应返回 0x7F
        long[] cornerCarved = new long[VoxelBitMath.WORD_COUNT];
        for (int z = 8; z < 16; z++) {
            for (int y = 8; y < 16; y++) {
                for (int x = 8; x < 16; x++) {
                    VoxelBitMath.setBit(cornerCarved, x, y, z);
                }
            }
        }
        assertEquals(0x7F,
            VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, cornerCarved, 0.20f),
            "掏空单个 0.5m 角象限后应清零 bit 7 得到 0x7F");

        // 4) 阈值为 0 表示关闭碰撞变形
        assertEquals(VoxelHalfCollision.UNCHANGED,
            VoxelHalfCollision.computeEffectiveHalfMask(fullEntry, upperHalfCarved, 0.0f));

        // 5) 非半格对齐的复杂方块 (origHalfMask == 0) 永不变形
        VoxelSolidMaskCache.Entry nonHalfComplex = new VoxelSolidMaskCache.Entry(
            VoxelBitMath.FULL_BLOCK_MASK, 256, false, 0, new int[8]
        );
        assertEquals(VoxelHalfCollision.UNCHANGED,
            VoxelHalfCollision.computeEffectiveHalfMask(nonHalfComplex, upperHalfCarved, 0.20f),
            "非半格复杂方块不得被膨胀或变形");
    }

    @Test
    void interiorDirectionalShadeDistinguishesFacesAndDepth() {
        float up = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.UP, 4);
        float north = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.NORTH, 4);
        float east = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.EAST, 4);
        float down = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.DOWN, 4);
        assertTrue(up > north && north > east && east > down,
            "内壁方向光应满足 UP > NORTH > EAST > DOWN");

        float shallow = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.NORTH, 1);
        float deep = cn.solarmoon.spark_core.physics.terrain.voxel.client.VoxelDamageMeshBuilder
            .interiorShadeFor(net.minecraft.core.Direction.NORTH, 8);
        assertTrue(shallow > deep, "深腔体内壁应比近块边缘内壁更暗");
    }

    private static void clearBit(long[] mask, int idx) {
        mask[idx >>> 6] &= ~(1L << (idx & 63));
    }
}
