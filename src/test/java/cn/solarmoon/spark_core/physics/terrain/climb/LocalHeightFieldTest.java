/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.util.terrain.LocalHeightFieldTest，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原测试的包名/注释适配副本；修改前必须与 Machine-Max 原副本同步核对，原测试变化时同步更新，不得静默弱化断言。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 从 Machine-Max {@code LocalHeightFieldTest} 迁移的原测试（1 个用例），只调整包名。
 * <p>同一实例交替采样台阶、平地与空列，验证两种材质的平滑结果只取决于本轮采样。</p>
 */
class LocalHeightFieldTest {
    /**
     * 在同一实例交替采样台阶、平地和空列。两种材质的平滑结果应只取决于本轮采样。
     */
    @Test
    void rebuildsAcrossSurfacesWithoutCarryingOverHeights() {
        var field = new LocalHeightField(3);
        for (var type : new LocalHeightField.SurfaceType[]{HARD, SOFT}) {
            sample(field, type, -2f, -1f);
            float edge = field.getHeight(3.5f, 3.5f);
            assertTrue(edge > -2f && edge < -1f);
            assertEquals(-2f, field.getHeight(2.5f, 3.5f));

            sample(field, type, 8.5f, 8.5f);
            assertEquals(8.5f, field.getHeight(3.5f, 3.5f));
            assertEquals(0f, Vector3f.UNIT_Y.distance(field.getNormal(3.5f, 3.5f)));

            sample(field, NONE, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
            assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(3.5f, 3.5f));
        }
    }

    /**
     * 测试线程填充半径为三格的高度场并执行平滑。
     *
     * @param field 本次测试复用的高度场
     * @param type 全部采样列的表面材质
     * @param left 左侧三列的高度，单位为米，空列为负无穷
     * @param right 右侧四列的高度，单位为米，空列为负无穷
     */
    private static void sample(LocalHeightField field, LocalHeightField.SurfaceType type, float left, float right) {
        for (int x = 0; x < 7; x++) {
            for (int z = 0; z < 7; z++) {
                field.setColumn(x, z, type, x < 3 ? left : right);
            }
        }
        field.smooth();
    }

    @Test
    void bilinearInterpolationMatchesCellWeights() {
        var field = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, 10f * gx + gz + 1f);
            }
        }
        assertEquals(1f, field.getHeight(0.5f, 0.5f));
        assertEquals(12f, field.getHeight(1.5f, 1.5f));
        assertEquals(4.25f, field.getHeight(0.75f, 1.25f), 1.0e-6f);
        assertEquals(10.25f, field.getHeight(1.25f, 2.25f), 1.0e-6f);
    }

    @Test
    void hardAndSoftFieldsSmoothInIsolationAndInterfaceReturnsNegativeInfinity() {
        for (float[] pair : new float[][]{{4f, 2f}, {2f, 6f}}) {
            var field = new LocalHeightField(2);
            for (int gx = 0; gx < 5; gx++) {
                for (int gz = 0; gz < 5; gz++) {
                    boolean hard = gx < 2;
                    field.setColumn(gx, gz, hard ? HARD : SOFT, hard ? pair[0] : pair[1]);
                }
            }
            field.smooth();

            assertEquals(pair[0], field.getHeight(0.5f, 0.5f), 1.0e-6f);
            assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5f, 0.5f));
            assertEquals(pair[1], field.getHeight(2.5f, 0.5f), 1.0e-6f);
            assertEquals(pair[1], field.getHeight(3.5f, 0.5f), 1.0e-6f);
        }
    }

    @Test
    void smoothingLowersHigherRingWithoutFillingPitOrRaisingCells() {
        var field = new LocalHeightField(1);
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, (gx == 1 && gz == 1) ? 0f : 1f);
            }
        }
        field.smooth();

        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                float h = field.getHeight(gx + 0.5f, gz + 0.5f);
                if (gx == 1 && gz == 1) {
                    assertEquals(0f, h, 0f);
                } else {
                    boolean corner = (gx != 1 && gz != 1);
                    assertEquals(corner ? 1055f / 1728f : 10f / 27f, h, 1.0e-6f);
                    assertTrue(h < 1f);
                }
            }
        }
    }

    @Test
    void normalMatchesCentralDifferenceOnSlopeAndFallsBackToUpAtBoundary() {
        var slope = new LocalHeightField(3);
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

        var cliff = new LocalHeightField(2);
        for (int gx = 0; gx < 5; gx++) {
            for (int gz = 0; gz < 5; gz++) {
                cliff.setColumn(gx, gz, gx == 4 ? NONE : HARD, gx == 4 ? Float.NEGATIVE_INFINITY : 1f);
            }
        }
        assertEquals(1f, cliff.getHeight(3.25f, 2.5f));
        assertEquals(new Vector3f(0f, 1f, 0f), cliff.getNormal(3.25f, 2.5f));
    }

    @Test
    void solveContactMatchesClosedFormOnFlatGroundAndPlanarSlope() {
        var flat = new LocalHeightField(2);
        for (int gx = 0; gx < 5; gx++) {
            for (int gz = 0; gz < 5; gz++) {
                flat.setColumn(gx, gz, HARD, 4f);
            }
        }
        flat.smooth();
        Vector3f initial = new Vector3f(2.5f, 4.0f, 2.5f);
        var penetrating = flat.solveContact(new Vector3f(2.5f, 4.4f, 2.5f), 0.5f, initial);
        assertEquals(4.0f, penetrating.contact().y, 1.0e-6f);
        assertEquals(0.1f, penetrating.penetration(), 1.0e-6f);
        assertEquals(0f, Vector3f.UNIT_Y.distance(penetrating.normal()), 1.0e-6f);
        assertEquals(-0.3f, flat.solveContact(new Vector3f(2.5f, 4.8f, 2.5f), 0.5f, initial).penetration(), 1.0e-6f);

        var slope = new LocalHeightField(3);
        for (int gx = 0; gx < 7; gx++) {
            for (int gz = 0; gz < 7; gz++) {
                slope.setColumn(gx, gz, HARD, 0.75f * gx - 0.5f * gz + 2f);
            }
        }
        Vector3f n = new Vector3f(-0.75f, 1f, 0.5f).normalize();
        float radius = 0.5f;
        float expectedX = 3.5f - n.x * radius;
        float expectedZ = 3.5f - n.z * radius;
        float expectedH = 0.75f * (expectedX - 0.5f) - 0.5f * (expectedZ - 0.5f) + 2f;
        float centerY = expectedH + n.y * radius - 0.05f;
        float expectedPen = radius - (centerY - expectedH) / n.y;

        var res = slope.solveContact(new Vector3f(3.5f, centerY, 3.5f), radius, new Vector3f(3.5f, 1.0f, 3.5f));
        assertEquals(expectedX, res.contact().x, 2.0e-5f);
        assertEquals(expectedH, res.contact().y, 2.0e-5f);
        assertEquals(expectedZ, res.contact().z, 2.0e-5f);
        assertEquals(n.x, res.normal().x, 1.0e-6f);
        assertEquals(n.y, res.normal().y, 1.0e-6f);
        assertEquals(n.z, res.normal().z, 1.0e-6f);
        assertEquals(expectedPen, res.penetration(), 2.0e-4f);
    }

    @Test
    void solveContactSkipsIterationWithinOneMillimetreAndIteratesBeyond() {
        var field = StepHeightField.atX3(1f);
        Vector3f center = new Vector3f(3.4000f, 0.45f, 3.5f);

        var skipped = field.solveContact(center, 0.5f, new Vector3f(3.4009f, 0.45f, 3.5f));
        assertEquals(3.4009f, skipped.contact().x, 0f);
        assertEquals(field.getHeight(3.4009f, 3.5f), skipped.contact().y, 1.0e-6f);

        var iterated = field.solveContact(center, 0.5f, new Vector3f(3.4020f, 0.45f, 3.5f));
        assertTrue(iterated.contact().x > 3.5f);
        assertEquals(field.getHeight(iterated.contact().x, iterated.contact().z), iterated.contact().y, 1.0e-6f);
    }

    @Test
    void doubleOverloadsPreserveSubBlockPrecisionAtLargeWorldCoordinates() {
        int originX = -12_148_212;
        int originZ = 13_131_766;
        var field = new LocalHeightField(3);
        field.setOrigin(originX, originZ);
        // 用未平滑平面验证双精度插值与法线在 |x| > 8.3e6 时仍精确到亚格级。
        for (int gx = 0; gx < 7; gx++) {
            for (int gz = 0; gz < 7; gz++) {
                field.setColumn(gx, gz, HARD, 0.5f * gx - 0.25f * gz + 2f);
            }
        }
        double qx = originX + 3.25 + 0.5;
        double qz = originZ + 2.75 + 0.5;
        assertEquals(0.5f * 3.25f - 0.25f * 2.75f + 2f, field.getHeight(qx, qz), 1.0e-5f);

        Vector3f expectedNormal = new Vector3f(-0.5f, 1f, 0.25f).normalize();
        Vector3f actualNormal = field.getNormal(qx, qz);
        assertEquals(expectedNormal.x, actualNormal.x, 1.0e-5f);
        assertEquals(expectedNormal.y, actualNormal.y, 1.0e-5f);
        assertEquals(expectedNormal.z, actualNormal.z, 1.0e-5f);
    }

    @Test
    void outOfBoundsAndNonFiniteQueriesReturnNegativeInfinityInsteadOfExtrapolating() {
        var uninitialized = new LocalHeightField(2);
        assertEquals(Float.NEGATIVE_INFINITY, uninitialized.getHeight(2.5, 2.5));
        assertFalse(uninitialized.coversBlock(2, 2, 0));

        var degenerate = new LocalHeightField(0);
        degenerate.setColumn(0, 0, HARD, 1f);
        assertEquals(Float.NEGATIVE_INFINITY, degenerate.getHeight(0.5, 0.5));

        var field = new LocalHeightField(1); // size = 3, 有效中心范围 [0.5, 2.5]
        for (int gx = 0; gx < 3; gx++) {
            for (int gz = 0; gz < 3; gz++) {
                field.setColumn(gx, gz, HARD, 2f * gx + gz + 1f);
            }
        }
        // 边界中心点精确有效
        assertEquals(1f, field.getHeight(0.5, 0.5), 1.0e-6f);
        assertEquals(7f, field.getHeight(2.5, 2.5), 1.0e-6f);

        // 越出中心包络（包括边缘外侧半格与远处）必须返回 -Infinity，绝不线性外推
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(0.499, 1.5));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(-3.0, 1.5));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(2.501, 1.5));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(8.0, 1.5));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5, 0.499));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5, 2.501));

        // 非有限坐标返回 -Infinity
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(Double.NaN, 1.5));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(1.5, Double.POSITIVE_INFINITY));
        assertEquals(Float.NEGATIVE_INFINITY, field.getHeight(Double.NEGATIVE_INFINITY, 1.5));

        // solveContact 越界时返回非有限深度，让上层退回真实碰撞
        var outContact = field.solveContact(new Vector3f(8.0f, 10.0f, 1.5f), 0f, new Vector3f(8.0f, 10.0f, 1.5f));
        assertFalse(Float.isFinite(outContact.penetration()));
    }

    @Test
    void coversBlockRespectsInitializedStateAndMargin() {
        var field = new LocalHeightField(3); // size = 7
        assertFalse(field.coversBlock(0, 0, 0));

        field.setOrigin(10, -20); // 覆盖 X:[10, 16], Z:[-20, -14]
        field.setColumn(0, 0, HARD, 1f);

        assertTrue(field.coversBlock(10, -20, 0));
        assertTrue(field.coversBlock(16, -14, 0));
        assertFalse(field.coversBlock(9, -20, 0));
        assertFalse(field.coversBlock(17, -14, 0));

        // margin = 1 内缩一格：X:[11, 15], Z:[-19, -15]
        assertFalse(field.coversBlock(10, -17, 1));
        assertFalse(field.coversBlock(16, -17, 1));
        assertTrue(field.coversBlock(11, -19, 1));
        assertTrue(field.coversBlock(15, -15, 1));
    }
}
