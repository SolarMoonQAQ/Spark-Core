/*
 * 来源与维护约定
 * 来源：Machine-Max 的 io.github.sweetzonzi.machine_max.common.mech.part.ClimbWallTest，基线提交 e2efdfbd59f8684a4a2363a74974abfb7bca4a27。
 * 同步：本文件是该原测试的包名/注释适配副本；修改前必须与 Machine-Max 原副本同步核对，原测试变化时同步更新，不得静默弱化断言。
 * 许可：用户已确认仓库拥有者/合作者允许 Machine-Max 代码进入 Spark-Core，无需新增许可法律文本。
 */
package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从 Machine-Max {@code ClimbWallTest} 迁移的原测试（6 个用例），只调整包名。
 * <p>锁定虚拟立面的预测接触、越过边界后的法线保持、仍重叠时的保持、步高释放、无支撑/无侧面时忽略，
 * 以及反向接近时的对面法线。</p>
 */
class ClimbWallTest {
    private static final float RADIUS = 0.07525f;
    private static final float STEP = 1.25f;
    private static final float DT = 0.01f;
    private static final float MAX_DEPTH = 0.049f;

    private static ClimbWall wall(BlockPos contact, Vector3f center, Vector3f velocity,
                                 float bottom, double upperTop) {
        Set<BlockPos> climbable = Set.of(new BlockPos(12, 0, 0));
        return ClimbWall.find(contact, center, velocity, RADIUS, bottom, STEP, DT, MAX_DEPTH,
                climbable, pos -> {
                    if (pos.getX() != 11 || pos.getZ() != 0) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> upperTop;
                        default -> Double.NaN;
                    };
                }, (pos, face, point) -> pos.getX() == 11 && pos.getY() == 0 && pos.getZ() == 0
                        && face == Direction.EAST && point.y >= 0f && point.y <= 1f);
    }

    @Test
    void predictsTheBoundaryBeforeTheWheelCrossesIt() {
        ClimbWall wall = wall(new BlockPos(12, 0, 0),
                new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0, 0), 0.565f, 2.0);

        assertTrue(wall.speculative());
        assertEquals(0f, wall.penetration());
        assertEquals(new Vector3f(1, 0, 0), wall.normal());
        assertEquals(2.0f - 0.565f, wall.rise(), 1.0e-5f);
    }

    @Test
    void keepsTheWallNormalAfterTheCenterHasCrossedTheBoundary() {
        ClimbWall wall = wall(new BlockPos(11, 0, 0),
                new Vector3f(11.99f, 0.64f, 0.5f), new Vector3f(-5.3f, 0, 0), 0.565f, 2.0);

        assertFalse(wall.speculative());
        assertEquals(new Vector3f(1, 0, 0), wall.normal());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
    }

    @Test
    void retainsTheSameFaceWhileTheWheelIsStillOverlappingIt() {
        ClimbWall wall = wall(new BlockPos(11, 0, 0),
                new Vector3f(11.99f, 0.64f, 0.5f), new Vector3f(5.3f, 0, 0), 0.565f, 2.0);

        assertFalse(wall.speculative());
        assertEquals(new Vector3f(1, 0, 0), wall.normal());
    }

    @Test
    void releasesTheVirtualFaceOnceTheColumnIsWithinStepHeight() {
        assertNull(wall(new BlockPos(11, 0, 0), new Vector3f(11.99f, 0.825f, 0.5f),
                new Vector3f(-5f, 0, 0), 0.75f, 2.0));
    }

    @Test
    void ignoresColumnsWithoutAClimbableApproachOrARealSideFace() {
        assertNull(wall(new BlockPos(11, 0, 0), new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5f, 0, 0), 0.565f, 1.0));
        assertNull(ClimbWall.find(new BlockPos(11, 0, 0), new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5f, 0, 0), RADIUS, 0.565f, STEP, DT, MAX_DEPTH,
                Set.of(), pos -> pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 2.0 : Double.NaN,
                (pos, face, point) -> true));
        assertNull(ClimbWall.find(new BlockPos(11, 0, 0), new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5f, 0, 0), RADIUS, 0.565f, STEP, DT, MAX_DEPTH,
                Set.of(new BlockPos(12, 0, 0)), pos -> pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 2.0 : Double.NaN,
                (pos, face, point) -> false));
    }

    @Test
    void followsTheApproachDirectionForTheOppositeFace() {
        Set<BlockPos> climbable = Set.of(new BlockPos(11, 0, 0));
        ClimbWall wall = ClimbWall.find(new BlockPos(12, 0, 0),
                new Vector3f(12.01f, 0.64f, 0.5f), new Vector3f(5f, 0, 0), RADIUS,
                0.565f, STEP, DT, MAX_DEPTH, climbable,
                pos -> pos.getX() == 12 && pos.getZ() == 0
                        ? pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 2.0 : Double.NaN
                        : Double.NaN,
                (pos, face, point) -> pos.getX() == 12 && pos.getY() == 0 && pos.getZ() == 0
                        && face == Direction.WEST && point.y >= 0f && point.y <= 1f);

        assertFalse(wall.speculative());
        assertEquals(new Vector3f(-1, 0, 0), wall.normal());
    }
}
