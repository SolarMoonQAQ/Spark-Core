package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.HARD;
import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.NONE;
import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.SOFT;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划 §7.4 的 {@link LocalHeightField} 行为锁定测试：半径、双线性插值、首末半格与网格外线性外推、NaN、
 * 硬软隔离与交界返回负无穷、三轮平滑只降不升/不填洞、重复 {@code smooth()} 语义与法线回退。
 * <p>这些测试固定的是当前 Machine-Max 照搬实现的现状，而不是理想化契约；例如网格外的外推与
 * {@code radius == 0} 的数组越界属于刻意锁定的既有行为，不在迁移时修正。</p>
 */
class LocalHeightFieldContractTest {

    // =====================================================================
    // 半径边界
    // =====================================================================

    @Test
    void negativeRadiusFailsInConstructorWhileZeroRadiusDefersToArrayIndexFailure() {
        assertThrows(NegativeArraySizeException.class, () -> new LocalHeightField(-1));

        LocalHeightField zero = assertDoesNotThrow(() -> new LocalHeightField(0));
        // 1x1 网格可以写入并执行快速路径平滑（全空/等高直接拷贝）。
        assertDoesNotThrow(() -> {
            zero.setColumn(0, 0, HARD, 3f);
            zero.smooth();
        });
        // 但任何查询都会把 x0/z0 钳成 size-2 = -1，随后数组访问越界——NaN 输入也一样。
        assertThrows(ArrayIndexOutOfBoundsException.class, () -> zero.getHeight(0.5f, 0.5f));
        assertThrows(ArrayIndexOutOfBoundsException.class, () -> zero.getHeight(Float.NaN, Float.NaN));
        assertThrows(ArrayIndexOutOfBoundsException.class, () -> zero.getNormal(0.5f, 0.5f));
        assertThrows(ArrayIndexOutOfBoundsException.class, () -> zero.solveContact(
                new Vector3f(0.5f, 1.5f, 0.5f), 0.5f, new Vector3f(0.5f, 1.0f, 0.5f)));

        // 半径 1 起才可用。
        LocalHeightField one = new LocalHeightField(1);
        assertEquals(Float.NEGATIVE_INFINITY, one.getHeight(0.5f, 0.5f));
    }

    @Test
    void freshFieldWithRadiusAtLeastOneReportsNoSurfaceUntilColumnsAreWritten() {
        LocalHeightField field = new LocalHeightField(1);
        // 表面类型默认为 null，getHeight 一律返回负无穷。
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(0.5f, 0.5f));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5f, 1.5f));
        assertEquals(new Vector3f(0f, 1f, 0f), field.getNormal(0.5f, 0.5f));

        // 无效高度场上的接触：x/z 保持初始接触点，contact.y 与 penetration 为负无穷，法线回退向上。
        LocalHeightField.ContactResult result = field.solveContact(
                new Vector3f(0.5f, 1.0f, 0.5f), 0.5f, new Vector3f(0.5f, 0.5f, 0.5f));
        assertEquals(0.5f, result.contact().x);
        assertEquals(Float.NEGATIVE_INFINITY, result.contact().y);
        assertEquals(0.5f, result.contact().z);
        assertEquals(new Vector3f(0f, 1f, 0f), result.normal());
        assertEquals(Float.NEGATIVE_INFINITY, result.penetration());
    }

    // =====================================================================
    // 双线性插值、首末半格与网格外
    // =====================================================================

    @Test
    void getHeightUsesBilinearWeightsAcrossTheInterpolationCell() {
        // 半径 1、原点默认 (0,0)、3x3 硬质网格 h[gx][gz] = 10*gx + gz + 1；不调用 smooth()，
        // 直接验证 getHeight 对平滑缓存的四角双线性公式（setColumn 同时写入 smooth 缓存）。
        LocalHeightField field = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, 10f * gx + gz + 1f);
            }
        }
        // (0.75, 1.25) -> u=0.25, v=0.75, x0=z0=0, fx=0.25, fz=0.75:
        // h00=1, h10=11, h01=2, h11=12 -> hx0=3.5, hx1=4.5 -> 4.25。
        assertEquals(4.25f, field.getHeight(0.75f, 1.25f), 1.0e-6f);
        // (1.25, 2.25) -> u=0.75, v=1.75, x0=0, z0=1, fx=0.75, fz=0.75:
        // h00=2, h10=12, h01=3, h11=13 -> hx0=9.5, hx1=10.5 -> 10.25。
        assertEquals(10.25f, field.getHeight(1.25f, 2.25f), 1.0e-6f);
        // 网格点中心精确返回对应列高度：世界 (0.5,0.5)->h[0][0]=1，(1.5,1.5)->h[1][1]=12，(2.5,2.5)->h[2][2]=23。
        assertEquals(1f, field.getHeight(0.5f, 0.5f));
        assertEquals(12f, field.getHeight(1.5f, 1.5f));
        assertEquals(23f, field.getHeight(2.5f, 2.5f));
    }

    @Test
    void getHeightLinearlyExtrapolatesInFirstLastHalfCellsAndBeyondTheGrid() {
        // 线性平面 h[i][j] = 2*i + 3*j + 5，原点 (0,0)、半径 1、3x3 全 HARD、不调用 smooth。
        // 由于 fx=u-x0、fz=v-z0 在索引钳制后不再限制，双线性公式对任意有限世界坐标都给出
        // 2*(wx-0.5) + 3*(wz-0.5) + 5，即对平面是精确外推（既不是夹取也不是 -Inf）。
        LocalHeightField field = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, 2f * gx + 3f * gz + 5f);
            }
        }
        // 网格内插值格。
        assertLinearPlane(field, 0.75f, 0.75f, 2f * 0.25f + 3f * 0.25f + 5f, 1.0e-5f);
        // 首格点中心 x=0.5 左侧的半格：x=0.25 -> fx=-0.25；夹取会得到 5，实际外推为 4.5。
        assertLinearPlane(field, 0.25f, 0.5f, 4.5f, 1.0e-5f);
        // 网格左边界起点 x=0.0 -> u=-0.5 -> 外推 4.0（不是第一列高度 5）。
        assertLinearPlane(field, 0.0f, 0.5f, 4.0f, 1.0e-5f);
        // 完全在网格外（左、下）：u=-1.75、v=-1.25 -> 有限外推 -2.25。
        assertLinearPlane(field, -1.25f, -0.75f, -2.25f, 1.0e-5f);
        // 末格点中心 x=2.5：u=2.0 被钳成 x0=1、fx=1.0，精确返回最后一列。
        assertLinearPlane(field, 2.5f, 2.5f, 15.0f, 1.0e-5f);
        // 末格点右侧的半格：x=2.75 -> x0=1、fx=1.25；夹取会得到 15，实际外推为 15.5。
        assertLinearPlane(field, 2.75f, 2.5f, 15.5f, 1.0e-5f);
        // 网格右侧、上侧之外：x=4.0 -> x0=1、fx=2.5；z=3.5 -> z0=1、fz=2.0 -> 21.0。
        assertLinearPlane(field, 4.0f, 3.5f, 21.0f, 1.0e-5f);
        // 远处仍在有限地线性外推：x=100.5 -> u=100、fx=99；z=-50.5 -> v=-51、fz=-51 -> 52.0。
        assertLinearPlane(field, 100.5f, -50.5f, 52.0f, 1.0e-3f);

        // 明确对比“不是夹取”：首半格与末半格的读数分别低于/高于边缘列高度。
        assertTrue(field.getHeight(0.25f, 0.5f) < field.getHeight(0.5f, 0.5f));
        assertTrue(field.getHeight(2.75f, 2.5f) > field.getHeight(2.5f, 2.5f));
    }

    private static void assertLinearPlane(LocalHeightField field, float worldX, float worldZ, float expected, float eps) {
        float actual = field.getHeight(worldX, worldZ);
        assertFalse(Float.isInfinite(actual), "平面外推应返回有限值，实际 " + actual + " @" + worldX + "," + worldZ);
        assertEquals(expected, actual, eps, "线性平面外推 @" + worldX + "," + worldZ);
    }

    // =====================================================================
    // NaN 与非有限
    // =====================================================================

    @Test
    void getHeightPropagatesNanWhenRoutedToFiniteFieldButStillReturnsNegativeInfinityWhenUnavailable() {
        LocalHeightField finite = flatField(1, HARD, 2f, false);
        assertTrue(Float.isNaN(finite.getHeight(Float.NaN, 1.0f)));
        assertTrue(Float.isNaN(finite.getHeight(1.0f, Float.NaN)));
        assertTrue(Float.isNaN(finite.getHeight(Float.NaN, Float.NaN)));

        // 未初始化（主格点类型为 null）时即使坐标 NaN 也先走“无表面”分支返回 -Infinity。
        assertTrue(Float.isInfinite(new LocalHeightField(1).getHeight(Float.NaN, Float.NaN)));
        assertEquals(Float.NEGATIVE_INFINITY, new LocalHeightField(1).getHeight(Float.NaN, Float.NaN));

        // 主格点 (0,0) 为 HARD，但角点 (1,0) 是 NONE（硬质场中为 -Infinity）：
        // NaN 坐标 + 断崖角点 -> 仍返回 -Infinity（角点检查先于 NaN 传播结果返回）。
        LocalHeightField cliff = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                cliff.setColumn(gx, gz, NONE, Float.NEGATIVE_INFINITY);
            }
        }
        cliff.setColumn(0, 0, HARD, 2f);
        cliff.setColumn(0, 1, HARD, 2f);
        cliff.setColumn(1, 1, HARD, 2f);
        assertEquals(Float.NEGATIVE_INFINITY, cliff.getHeight(Float.NaN, 0.5f));
    }

    // =====================================================================
    // 硬软隔离与交界
    // =====================================================================

    @Test
    void hardAndSoftFieldsAreSmoothedInIsolationAndInterfaceQueriesReturnNegativeInfinity() {
        // 两种高低关系各验证一次：硬的比软的高 (4,2) 与软的比硬的高 (2,6)。
        // 半径 2、5x5，世界 x<2 的列是 HARD，x>=2 的列是 SOFT，z 方向不变。
        for (float[] pair : new float[][]{{4f, 2f}, {2f, 6f}}) {
            float hardHeight = pair[0];
            float softHeight = pair[1];
            LocalHeightField field = new LocalHeightField(2);
            for (int gx = 0; gx < 5; gx++) {
                for (int gz = 0; gz < 5; gz++) {
                    boolean hard = gx < 2;
                    field.setColumn(gx, gz, hard ? HARD : SOFT, hard ? hardHeight : softHeight);
                }
            }
            field.smooth();

            // 硬质内部：若硬质场被较低软质污染，x=1 附近会被拉低；实际保持原高度。
            assertEquals(hardHeight, field.getHeight(0.5f, 0.5f), 1.0e-6f);
            // 硬软交界插值格 (x0=1) 的右角来自软质列，在硬质场中是 -Infinity -> 整个查询 -Infinity。
            assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5f, 0.5f));
            // 软质内部：若软质场被较低硬质污染，x=2 处会被拉低；实际保持原高度。
            assertEquals(softHeight, field.getHeight(2.5f, 0.5f), 1.0e-6f);
            assertEquals(softHeight, field.getHeight(3.5f, 0.5f), 1.0e-6f);
            // 外侧硬质角点附近仍为有效硬质。
            assertEquals(hardHeight, field.getHeight(0.5f, 3.5f), 1.0e-6f);
            // 平整区域法线数值上向上（零梯度经 -dx/-dz 与单位化后 x/z 为 -0.0f，数值等于 0；
            // 交界附近因偏移采样缺样本回退为精确的 (0,1,0)）。
            assertUp(field.getNormal(0.5f, 0.5f), "硬质平整区域法线");
            assertUp(field.getNormal(2.5f, 0.5f), "软质/交界面平整区域法线");
        }
    }

    // =====================================================================
    // 平滑：只降不升、不填洞、三轮权重、重复调用与重置
    // =====================================================================

    @Test
    void threeRoundSmoothingLowersTheRingButNeverFillsTheCenterHoleOrRaisesAnything() {
        // 半径 1、3x3 硬质：中心 (1,1) 为 0，周围 8 格为 1。若平滑会抬高或填洞，中心会变为正数；
        // 若权重/轮数不同，环上的数值会偏离下面的精确有理数结果（轴向 1、对角 0.5、边界索引钳制并重复计入、
        // 只降不升、共 3 轮；角格的越界邻居与对角邻居权重按 3x3 完整遍历计入）：
        //   第 1 轮：边=5/6，角=11/12，中心=0
        //   第 2 轮：边=5/9，角=115/144，中心=0
        //   第 3 轮：边=10/27，角=1055/1728，中心=0
        LocalHeightField field = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, (gx == 1 && gz == 1) ? 0f : 1f);
            }
        }
        field.smooth();

        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                float height = field.getHeight(gx + 0.5f, gz + 0.5f);
                assertTrue(height >= 0f && height <= 1f, "平滑不得超出原始范围");
                if (gx == 1 && gz == 1) {
                    assertEquals(0f, height, 0f, "坑不能被邻居填平或抬高");
                } else {
                    boolean corner = (gx != 1 && gz != 1);
                    float expected = corner ? 1055f / 1728f : 10f / 27f;
                    assertEquals(expected, height, 1.0e-6f, "环格 (" + gx + "," + gz + ") 的三轮平滑值");
                    assertTrue(height < 1f, "高出的环格只能被邻坑拉低，不得抬高");
                }
            }
        }
    }

    @Test
    void smoothedStepProfileMatchesThreeWeightedRoundsOnEveryColumn() {
        // 沿 X 的合成台阶 h=1（x<3 为 0，x>=3 为 1），z 方向不变；三轮后各列解析解：
        // x=0,1,2 -> 0；x=3 -> 1/6；x=4 -> 11/18；x=5 -> 26/27；x=6 -> 1。
        LocalHeightField field = StepHeightField.atX3(1f);
        float[] expected = {0f, 0f, 0f, 1f / 6f, 11f / 18f, 26f / 27f, 1f};
        for (int gx = 0; gx < 7; gx++) {
            assertEquals(expected[gx], field.getHeight(gx + 0.5f, 3.5f), 1.0e-6f,
                    "列 " + gx + " 的三轮平滑高度");
        }
        // 低侧远处平坦、高侧远处平坦。
        assertEquals(0f, field.getHeight(1.5f, 0.5f), 1.0e-6f);
        assertEquals(1f, field.getHeight(6.5f, 6.5f), 1.0e-6f);
    }

    @Test
    void repeatedSmoothContinuesFromIntermediateRawInsteadOfReSmoothingOriginal() {
        // 首次 smooth 后：平滑场（第 3 轮）= [0,0,0,1/6,11/18,26/27,1]，原始数组已被覆盖为第 2 轮中间值。
        // 再次 smooth 从该中间值继续三轮乒乓（偶数轮写回原始数组并作为后续钳制上界；最右列 x=6 的
        // 越界 dx=+1 邻居被钳制回自身、权重共 2 计入），最终平滑场为：
        //   [0,0,0,1/24,17/72,127/216,895/972]，而不是再次得到第 3 轮结果，也不是简单累计 6 轮的结果。
        LocalHeightField field = StepHeightField.atX3(1f);
        assertEquals(1f / 6f, field.getHeight(3.5f, 3.5f), 1.0e-6f);
        field.smooth();
        float[] afterSecond = {0f, 0f, 0f, 1f / 24f, 17f / 72f, 127f / 216f, 895f / 972f};
        for (int gx = 0; gx < 7; gx++) {
            assertEquals(afterSecond[gx], field.getHeight(gx + 0.5f, 3.5f), 1.0e-6f,
                    "重复 smooth 后列 " + gx + " 的高度");
        }
        // 明确不是幂等：同一位置第二次结果 (1/24) 与第一次 (1/6) 不同，且更低。
        assertNotEquals(1f / 6f, field.getHeight(3.5f, 3.5f));
        assertTrue(field.getHeight(3.5f, 3.5f) < 1f / 6f);

        // 新建实例只执行一次平滑，仍是第 3 轮结果：说明刚才是同一实例被再次调用，而不是平滑定义改变。
        assertEquals(1f / 6f, StepHeightField.atX3(1f).getHeight(3.5f, 3.5f), 1.0e-6f);

        // 手工重新写入全部列（rebuild 每次都会这样做）相当于重置原始/平滑缓存，再 smooth 恢复第 3 轮结果。
        for (int gx = 0; gx < 7; gx++) {
            for (int gz = 0; gz < 7; gz++) {
                field.setColumn(gx, gz, HARD, gx < 3 ? 0f : 1f);
            }
        }
        field.smooth();
        assertEquals(1f / 6f, field.getHeight(3.5f, 3.5f), 1.0e-6f);
        assertEquals(11f / 18f, field.getHeight(4.5f, 3.5f), 1.0e-6f);
        assertEquals(1f, field.getHeight(6.5f, 3.5f), 1.0e-6f);
    }

    // =====================================================================
    // 法线
    // =====================================================================

    @Test
    void getNormalIsUpOnFlatSurfaceAndMatchesCentralDifferenceOnPlanarSlope() {
        LocalHeightField flat = flatField(2, HARD, 3f, true);
        assertUp(flat.getNormal(2.5f, 2.5f), "平坦表面法线");

        // 平面 h(i,j)=0.75*i - 0.5*j + 2 -> 理论梯度 dh/dx=0.75、dh/dz=-0.5 -> normalize(-0.75, 1, 0.5)。
        LocalHeightField slope = new LocalHeightField(3);
        for (int gx = 0; gx < 7; gx++) {
            for (int gz = 0; gz < 7; gz++) {
                slope.setColumn(gx, gz, HARD, 0.75f * gx - 0.5f * gz + 2f);
            }
        }
        Vector3f expected = new Vector3f(-0.75f, 1f, 0.5f).normalize();
        Vector3f actual = slope.getNormal(3.5f, 3.5f);
        assertEquals(expected.x, actual.x, 1.0e-6f);
        assertEquals(expected.y, actual.y, 1.0e-6f);
        assertEquals(expected.z, actual.z, 1.0e-6f);
        assertEquals(1f, actual.length(), 1.0e-6f);
        assertTrue(actual.y > 0f);
    }

    @Test
    void getNormalFallsBackToUpWhenAnyOffsetSampleIsInfiniteButPropagatesNan() {
        // 半径 2 的 5x5 全 HARD=1，仅最后一列 gx=4 为 NONE：中心查询仍有效，但右偏移采样会落入
        // 含 gx=4 角点的插值格 (x0=3) 而得到 -Infinity。
        LocalHeightField field = new LocalHeightField(2);
        for (int gx = 0; gx < 5; gx++) {
            for (int gz = 0; gz < 5; gz++) {
                if (gx == 4) {
                    field.setColumn(gx, gz, NONE, Float.NEGATIVE_INFINITY);
                } else {
                    field.setColumn(gx, gz, HARD, 1f);
                }
            }
        }
        // 中心 (3.25, 2.5) -> x0=2、fx=0.75，四角 gx=2,3 全部有效，高度 1。
        assertEquals(1f, field.getHeight(3.25f, 2.5f));
        // 右偏移采样 x+0.5=3.75 -> u=3.25 -> x0=3，四角包含 gx=4 的硬质 -Inf -> 该采样无效。
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(3.75f, 2.5f));
        // 任一样本为无穷 -> 法线回退竖直向上，而不是用单侧差分。
        assertEquals(new Vector3f(0f, 1f, 0f), field.getNormal(3.25f, 2.5f));

        // NaN 不是无穷，不会被回退拦截：四路采样与差分都为 NaN，单位化结果为 (NaN, NaN, NaN)。
        LocalHeightField finite = flatField(1, HARD, 2f, true);
        Vector3f nanNormal = finite.getNormal(Float.NaN, 1.0f);
        assertTrue(Float.isNaN(nanNormal.x));
        assertTrue(Float.isNaN(nanNormal.y));
        assertTrue(Float.isNaN(nanNormal.z));
    }

    // =====================================================================
    // 辅助
    // =====================================================================

    private static LocalHeightField flatField(int radius, LocalHeightField.SurfaceType type, float height, boolean smooth) {
        int size = radius * 2 + 1;
        LocalHeightField field = new LocalHeightField(radius);
        for (int gx = 0; gx < size; gx++) {
            for (int gz = 0; gz < size; gz++) {
                field.setColumn(gx, gz, type, height);
            }
        }
        if (smooth) field.smooth();
        return field;
    }

    /** 数值比较法线是否为竖直向上：零梯度单位化后的 x/z 可能是 -0.0f，不能用 Vector3f.equals 区分正负零。 */
    private static void assertUp(Vector3f normal, String message) {
        assertTrue(normal.x == 0f && normal.y == 1f && normal.z == 0f,
                message + " 应为数值 (0,1,0)，实际 (" + normal.x + ", " + normal.y + ", " + normal.z + ")");
    }
}
