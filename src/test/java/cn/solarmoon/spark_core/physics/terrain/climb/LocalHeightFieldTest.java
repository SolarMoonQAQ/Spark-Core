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
}
