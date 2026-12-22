package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划 §7.4 的 {@link ClimbWall} 行为锁定测试：Z 轴两侧立面、预测与当前侵入分离、候选排序
 * （预测侵入优先、接近速度次之、完全平局取先遍历者）、早退守卫、NaN 与非有限参数现状。
 */
class ClimbWallContractTest {
    private static final float RADIUS = 0.07525f;
    private static final float STEP = 1.25f;
    private static final float DT = 0.01f;
    private static final float MAX_DEPTH = 0.049f;
    private static final float BOTTOM = 0.565f;

    /** 排序场景的统一参数：dt 恰好为 1/64 秒、半径为 0.25 米，使坐标/预测侵入量可用二进制精确小数表达。 */
    private static final float ORDER_DT = 1f / 64f;
    private static final float ORDER_RADIUS = 0.25f;

    // =====================================================================
    // Z 轴两面
    // =====================================================================

    @Test
    void zAxisApproachReturnsSouthFaceWithPositiveZNormal() {
        Set<BlockPos> climbable = Set.of(new BlockPos(0, 0, 12));
        ClimbWall wall = ClimbWall.find(new BlockPos(0, 0, 12),
                new Vector3f(0.5f, 0.64f, 12.08f), new Vector3f(0f, 0f, -5.3f),
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable,
                pos -> {
                    if (pos.getX() != 0 || pos.getZ() != 11) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> 2.0;
                        default -> Double.NaN;
                    };
                },
                (pos, face, point) -> pos.getX() == 0 && pos.getY() == 0 && pos.getZ() == 11
                        && face == Direction.SOUTH && point.y >= 0f && point.y <= 1f);

        assertNotNull(wall);
        assertEquals(new BlockPos(0, 0, 11), wall.obstacle());
        assertEquals(new Vector3f(0f, 0f, 1f), wall.normal());
        assertTrue(wall.speculative());
        assertEquals(0f, wall.penetration());
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    @Test
    void zAxisMotionTowardPositiveZReturnsNorthFaceWithNegativeZNormal() {
        Set<BlockPos> climbable = Set.of(new BlockPos(0, 0, 11));
        ClimbWall wall = ClimbWall.find(new BlockPos(0, 0, 12),
                new Vector3f(0.5f, 0.64f, 12.01f), new Vector3f(0f, 0f, 5f),
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable,
                pos -> {
                    if (pos.getX() != 0 || pos.getZ() != 12) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> 2.0;
                        default -> Double.NaN;
                    };
                },
                (pos, face, point) -> pos.getX() == 0 && pos.getY() == 0 && pos.getZ() == 12
                        && face == Direction.NORTH && point.y >= 0f && point.y <= 1f);

        assertNotNull(wall);
        assertEquals(new BlockPos(0, 0, 12), wall.obstacle());
        assertEquals(new Vector3f(0f, 0f, -1f), wall.normal());
        assertFalse(wall.speculative());
        // 当前侵入量 0.07525 - (-0.01) = 0.08525，写入时被 maxPenetration=0.049 截断。
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    // =====================================================================
    // 预测与当前侵入分离
    // =====================================================================

    @Test
    void currentlyPenetratingFaceIsStillReturnedWhenPredictionHasSeparated() {
        // center.x=11.99：当前侵入量 0.07525 - (-0.01) = 0.08525 > 0；
        // 下一位置 x=12.09：预测侵入量 0.07525 - 0.09 = -0.01475 < 0，法线一侧正在远离（approach=-10）。
        ClimbWall wall = xOverlapWall(new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(10f, 0f, 0f), MAX_DEPTH, 2.0);

        assertNotNull(wall);
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), wall.normal());
        // 当前仍有正侵入量：不是 speculative，penetration 仍是当前侵入量被 maxPenetration 截断后的值。
        assertFalse(wall.speculative());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    @Test
    void noWallWhenNotYetTouchingAndMovingAwayOrPredictionDoesNotReach() {
        // (a) 当前未侵入（0.07525-0.08=-0.00475<=0）且正远离（approach=-10<=0）：跳过。
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f),
                new Vector3f(10f, 0f, 0f), MAX_DEPTH, 2.0));
        // (b) 当前未侵入且正接近（approach=+1>0），但预测也不侵入（0.07525-0.08=-0.00475<=0）：跳过。
        assertNull(xOverlapWall(new Vector3f(12.09f, 0.64f, 0.5f),
                new Vector3f(-1f, 0f, 0f), MAX_DEPTH, 2.0));
    }

    @Test
    void speculativeContactHasZeroPenetrationAndIgnoresMaxPenetration() {
        ClimbWall wall = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), 0f, 2.0);
        assertNotNull(wall);
        assertTrue(wall.speculative());
        assertEquals(0f, wall.penetration());

        // 即使 maxPenetration 为负或 NaN，speculative 分支仍固定写入 +0f。
        ClimbWall negativeCap = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), -0.5f, 2.0);
        assertTrue(negativeCap.speculative());
        assertEquals(0f, negativeCap.penetration());
        ClimbWall nanCap = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), Float.NaN, 2.0);
        assertTrue(nanCap.speculative());
        assertEquals(0f, nanCap.penetration());
    }

    @Test
    void maxPenetrationIsOnlyAnUpperBoundOnCurrentPenetration() {
        // 当前侵入量 0.08525。
        assertEquals(0.02f, xOverlapWall(new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), 0.02f, 2.0).penetration(), 1.0e-7f);
        // 负数不会被钳到 0，NaN 也不会回退。
        assertEquals(-0.02f, xOverlapWall(new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), -0.02f, 2.0).penetration(), 1.0e-7f);
        assertTrue(Float.isNaN(xOverlapWall(new Vector3f(11.99f, 0.64f, 0.5f),
                new Vector3f(-5.3f, 0f, 0f), Float.NaN, 2.0).penetration()));
    }

    // =====================================================================
    // 候选排序
    // =====================================================================

    @Test
    void equalPredictedPenetrationAndApproachKeepsFirstVisitedXAxis() {
        // 下一个轮心 x=z=12.0625；两侧预测侵入量均为 0.25-(12.0625-12)=0.1875，接近速度均为 2。
        // 遍历顺序 X 先于 Z -> 保留 X 正法线立面 (11,0,12)。
        ClimbWall wall = orderedWall(12.09375f, 12.09375f, -2f, -2f);
        assertNotNull(wall);
        assertEquals(new BlockPos(11, 0, 12), wall.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), wall.normal());
        assertFalse(wall.speculative());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    @Test
    void equalPredictedPenetrationIsReplacedByHigherApproachSpeedFromLaterZAxis() {
        // 下一个轮心 x=12.09375-2/64=12.0625、z=12.109375-3/64=12.0625；预测侵入量同为 0.1875。
        // 接近速度 X=2、Z=3：后遍历的 Z 立面因接近速度更大而替换先到的 X 立面。
        ClimbWall wall = orderedWall(12.09375f, 12.109375f, -2f, -3f);
        assertNotNull(wall);
        assertEquals(new BlockPos(12, 0, 11), wall.obstacle());
        assertEquals(new Vector3f(0f, 0f, 1f), wall.normal());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
    }

    @Test
    void largerPredictedPenetrationWinsEvenWithLowerApproachSpeed() {
        // 下一轮心 x=12.125-6/64=12.03125 -> 预测侵入量 0.21875；Z=12.03125-1/64=12.015625 -> 0.234375。
        // X 先到且接近速度更高（6 vs 1），但 Z 的预测侵入量更大，仍由 Z 替换。
        ClimbWall wall = orderedWall(12.125f, 12.03125f, -6f, -1f);
        assertNotNull(wall);
        assertEquals(new BlockPos(12, 0, 11), wall.obstacle());
        assertEquals(new Vector3f(0f, 0f, 1f), wall.normal());
        assertFalse(wall.speculative());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
    }

    @Test
    void fullTieKeepsNegativeSideDirectionBeforePositiveSideDirection() {
        // 轮心恰好位于 X 边界 x=12.0，速度为零：EAST(+X 法线，障碍 x=11) 与 WEST(-X 法线，障碍 x=12)
        // 预测侵入量均为 0.2、接近速度均为 0。方向 0（normal=+1）先遍历，因此保留 EAST 立面。
        Set<BlockPos> climbable = Set.of(new BlockPos(12, 0, 0), new BlockPos(11, 0, 0));
        ClimbWall wall = ClimbWall.find(new BlockPos(12, 0, 0),
                new Vector3f(12.0f, 0.64f, 0.5f), new Vector3f(0f, 0f, 0f),
                0.2f, BOTTOM, STEP, DT, MAX_DEPTH, climbable,
                pos -> {
                    if (pos.getY() != 0 && pos.getY() != 1) return Double.NaN;
                    if (pos.getZ() == 0 && (pos.getX() == 11 || pos.getX() == 12)) {
                        return pos.getY() == 0 ? 1.0 : 2.0;
                    }
                    return Double.NaN;
                },
                (pos, face, point) -> pos.getY() == 0 && pos.getZ() == 0
                        && point.y >= 0f && point.y <= 1f
                        && ((pos.getX() == 11 && face == Direction.EAST)
                        || (pos.getX() == 12 && face == Direction.WEST)));

        assertNotNull(wall);
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), wall.normal());
        assertFalse(wall.speculative());
        assertEquals(MAX_DEPTH, wall.penetration(), 1.0e-6f);
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    @Test
    void lateralTieKeepsFirstAscendingLateralColumn() {
        Set<BlockPos> both = Set.of(new BlockPos(12, 0, 0), new BlockPos(12, 0, 1));
        ClimbWall first = lateralWall(both);
        assertNotNull(first);
        // 横向从 floor(center.z)-1 = -1 升序到 1：z=0 的障碍列 (11,0,0) 先被接受。
        assertEquals(new BlockPos(11, 0, 0), first.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), first.normal());
        assertTrue(first.speculative());
        assertEquals(0f, first.penetration());

        // 仅保留 z=1 的可爬支撑时，同一位置能成功返回 (11,0,1)，证明另一个候选确实合格、只是排序靠后。
        ClimbWall second = lateralWall(Set.of(new BlockPos(12, 0, 1)));
        assertNotNull(second);
        assertEquals(new BlockPos(11, 0, 1), second.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), second.normal());
    }

    @Test
    void firstAcceptedFaceBlockInAscendingYWins() {
        // sideFace 对 y=0、1 都返回 true；面内 y 从 floor(center.y)-1=-1 升序到 1，首个命中的 y=0 被写入。
        ClimbWall wall = ClimbWall.find(new BlockPos(12, 0, 0),
                new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f),
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, Set.of(new BlockPos(12, 0, 0)),
                pos -> {
                    if (pos.getX() != 11 || pos.getZ() != 0) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> 2.0;
                        default -> Double.NaN;
                    };
                },
                (pos, face, point) -> pos.getX() == 11 && pos.getZ() == 0
                        && (pos.getY() == 0 || pos.getY() == 1)
                        && face == Direction.EAST && point.y <= 1f);
        assertNotNull(wall);
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
    }

    // =====================================================================
    // 守卫、NaN 与异常
    // =====================================================================

    @Test
    void earlyGuardsReturnNullForNonPositiveRadiusStepOrTimeAndEmptyClimbableSet() {
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f), MAX_DEPTH, 2.0, 0f, STEP, DT));
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f), MAX_DEPTH, 2.0, -0.01f, STEP, DT));
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f), MAX_DEPTH, 2.0, RADIUS, -0.01f, DT));
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f), MAX_DEPTH, 2.0, RADIUS, STEP, 0f));
        assertNull(xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f), MAX_DEPTH, 2.0, RADIUS, STEP, -0.01f));

        // 空可爬集合在解引用其余参数之前就返回 null：即使其余参数为 null 也不会 NPE。
        assertNull(ClimbWall.find(null, null, null, RADIUS, BOTTOM, STEP, DT, MAX_DEPTH,
                Set.of(), null, null));
        // radius<=0 的早退同样发生在解引用其余参数之前。
        assertNull(ClimbWall.find(null, null, null, 0f, BOTTOM, STEP, DT, MAX_DEPTH,
                Set.of(new BlockPos(12, 0, 0)), null, null));
    }

    @Test
    void nanRadiusPassesGuardsAndYieldsNonSpeculativeWallWithNanPenetration() {
        // radius=NaN：<=0 为 false，不早退；所有侵入比较为 false，但合格立面仍被接受为 best==null。
        // speculative = NaN <= 0 -> false；penetration = Math.min(NaN, 0.049) = NaN。
        ClimbWall wall = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f),
                MAX_DEPTH, 2.0, Float.NaN, STEP, DT);
        assertNotNull(wall);
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), wall.normal());
        assertFalse(wall.speculative());
        assertTrue(Float.isNaN(wall.penetration()));
        assertEquals(2.0f - BOTTOM, wall.rise(), 1.0e-5f);
    }

    @Test
    void nanStepHeightPassesGuardsAndDoesNotLimitRise() {
        // 障碍顶高 5.0，升高 4.435 远超 stepHeight=1.25；但 stepHeight=NaN 时
        // 超限检查 (top-bottomY > NaN) 与 rise <= NaN 均为 false，因此仍返回该立面。
        ClimbWall wall = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f),
                MAX_DEPTH, 5.0, RADIUS, Float.NaN, DT);
        assertNotNull(wall);
        assertTrue(wall.speculative());
        assertEquals(0f, wall.penetration());
        assertEquals(5.0f - BOTTOM, wall.rise(), 1.0e-5f);
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
    }

    @Test
    void nanStepSecondsPassesGuardsAndCollapsesPredictedFaceSearchToUnitYRange() {
        // stepSeconds=NaN -> 预测轮心为 NaN；预测侵入量为 NaN（不触发跳过，因为 <=0 为 false）。
        // 面高搜索范围 floor(min/max(center.y=0.64, NaN))-1..+1 = floor(NaN)-1..floor(NaN)+1 = -1..1。
        // 当前未侵入（0.07525-0.08=-0.00475<=0）且 approach=5.3>0 -> 仍以 speculative 立面返回。
        ClimbWall wall = xOverlapWall(new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f),
                MAX_DEPTH, 2.0, RADIUS, STEP, Float.NaN);
        assertNotNull(wall);
        assertTrue(wall.speculative());
        assertEquals(0f, wall.penetration());
        assertEquals(new BlockPos(11, 0, 0), wall.obstacle());
        assertEquals(new Vector3f(1f, 0f, 0f), wall.normal());
    }

    @Test
    void nullArgumentsThrowNullPointerExceptionWhenNotShortCircuited() {
        Vector3f center = new Vector3f(12.08f, 0.64f, 0.5f);
        Vector3f velocity = new Vector3f(-5.3f, 0f, 0f);
        Set<BlockPos> climbable = Set.of(new BlockPos(12, 0, 0));
        java.util.function.ToDoubleFunction<BlockPos> topAt = pos -> pos.getY() == 0 ? 1.0
                : pos.getY() == 1 ? 2.0 : Double.NaN;
        ClimbWall.SideFace sideFace = (pos, face, point) -> true;

        assertThrows(NullPointerException.class, () -> ClimbWall.find(null, center, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable, topAt, sideFace));
        assertThrows(NullPointerException.class, () -> ClimbWall.find(new BlockPos(12, 0, 0), null, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable, topAt, sideFace));
        assertThrows(NullPointerException.class, () -> ClimbWall.find(new BlockPos(12, 0, 0), center, null,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable, topAt, sideFace));
        assertThrows(NullPointerException.class, () -> ClimbWall.find(new BlockPos(12, 0, 0), center, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, null, topAt, sideFace));
        assertThrows(NullPointerException.class, () -> ClimbWall.find(new BlockPos(12, 0, 0), center, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable, null, sideFace));
        assertThrows(NullPointerException.class, () -> ClimbWall.find(new BlockPos(12, 0, 0), center, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable, topAt, null));
    }

    @Test
    void inputsAreNotMutatedByFind() {
        Vector3f center = new Vector3f(12.08f, 0.64f, 0.5f);
        Vector3f velocity = new Vector3f(-5.3f, 0f, 0f);
        Vector3f centerCopy = center.clone();
        Vector3f velocityCopy = velocity.clone();
        Set<BlockPos> climbable = Set.of(new BlockPos(12, 0, 0));

        ClimbWall wall = ClimbWall.find(new BlockPos(12, 0, 0), center, velocity,
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable,
                pos -> pos.getX() == 11 ? (pos.getY() == 0 ? 1.0 : pos.getY() == 1 ? 2.0 : Double.NaN) : Double.NaN,
                (pos, face, point) -> point.y >= 0f && point.y <= 1f);
        assertNotNull(wall);
        assertEquals(centerCopy, center);
        assertEquals(velocityCopy, velocity);
    }

    // =====================================================================
    // 场景构造辅助
    // =====================================================================

    /**
     * 沿 X 轴 -X 方向接近/位于障碍 x=11 的立面场景：可爬列 (12,0,0)，contact=(12,0,0)，
     * 顶高 y=0 -> 1.0、y=1 -> upperTop，EAST 侧面仅接受 y=0、z=0 且轮心 y 在 [0,1]。
     */
    private static ClimbWall xOverlapWall(Vector3f center, Vector3f velocity, float maxPenetration, double upperTop) {
        return xOverlapWall(center, velocity, maxPenetration, upperTop, RADIUS, STEP, DT);
    }

    private static ClimbWall xOverlapWall(Vector3f center, Vector3f velocity, float maxPenetration,
                                          double upperTop, float radius, float stepHeight, float dt) {
        return ClimbWall.find(new BlockPos(12, 0, 0), center, velocity, radius, BOTTOM, stepHeight, dt, maxPenetration,
                Set.of(new BlockPos(12, 0, 0)), pos -> {
                    if (pos.getX() != 11 || pos.getZ() != 0) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> upperTop;
                        default -> Double.NaN;
                    };
                }, (pos, face, point) -> pos.getX() == 11 && pos.getY() == 0 && pos.getZ() == 0
                        && face == Direction.EAST && point.y >= 0f && point.y <= 1f);
    }

    /**
     * 排序测试共用的对称双立面场景：可爬列为 (12,0,12)；X 正法线障碍为 (11,0,12)（EAST 面），
     * Z 正法线障碍为 (12,0,11)（SOUTH 面）。两个方向的横向范围都只命中可爬列 x=z=12。
     */
    private static ClimbWall orderedWall(float centerX, float centerZ, float vx, float vz) {
        Set<BlockPos> climbable = Set.of(new BlockPos(12, 0, 12));
        return ClimbWall.find(new BlockPos(12, 0, 12),
                new Vector3f(centerX, 0.64f, centerZ), new Vector3f(vx, 0f, vz),
                ORDER_RADIUS, BOTTOM, STEP, ORDER_DT, MAX_DEPTH, climbable,
                pos -> {
                    boolean xNormalObstacle = pos.getX() == 11 && pos.getZ() == 12;
                    boolean zNormalObstacle = pos.getX() == 12 && pos.getZ() == 11;
                    if (!xNormalObstacle && !zNormalObstacle) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> 2.0;
                        default -> Double.NaN;
                    };
                },
                (pos, face, point) -> {
                    if (pos.getY() != 0 || point.y < 0f || point.y > 1f) return false;
                    if (face == Direction.EAST) {
                        return pos.getX() == 11 && pos.getZ() == 12;
                    }
                    if (face == Direction.SOUTH) {
                        return pos.getX() == 12 && pos.getZ() == 11;
                    }
                    return false;
                });
    }

    /** 横向排序场景：固定 X 轴 -X 方向接近的球心与速度，仅改变可爬支撑集合。 */
    private static ClimbWall lateralWall(Set<BlockPos> climbable) {
        return ClimbWall.find(new BlockPos(12, 0, 0),
                new Vector3f(12.08f, 0.64f, 0.5f), new Vector3f(-5.3f, 0f, 0f),
                RADIUS, BOTTOM, STEP, DT, MAX_DEPTH, climbable,
                pos -> {
                    if (pos.getX() != 11 || (pos.getZ() != 0 && pos.getZ() != 1)) return Double.NaN;
                    return switch (pos.getY()) {
                        case 0 -> 1.0;
                        case 1 -> 2.0;
                        default -> Double.NaN;
                    };
                },
                (pos, face, point) -> pos.getX() == 11 && pos.getY() == 0
                        && (pos.getZ() == 0 || pos.getZ() == 1)
                        && face == Direction.EAST && point.y >= 0f && point.y <= 1f);
    }
}
