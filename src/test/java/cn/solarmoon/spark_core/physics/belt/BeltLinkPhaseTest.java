package cn.solarmoon.spark_core.physics.belt;

import org.junit.jupiter.api.Test;

import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.wrapAngle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BeltLinkPhase} 的纯相位测试：角度展开、输送积分、断带冻结、首次接触锚定、实际姿态插值与离屏跨圈。
 *
 * <p><b>迁移归属。</b>按源码顺序第 5、6、7、9 个 {@code @Test} 从 Machine-Max {@code TrackBeltLayoutTest}
 * 的原用例迁入，保留用例名与断言：
 * {@code poseDrivesPhaseAcrossAngleWrapAndBrokenTransportStaysFrozen}、
 * {@code partialFramesFollowActualPoseRatherThanLinearAngularPrediction}、
 * {@code firstVisibleFrameAnchorsAtItsActualPoseAndKeepsThatAnchorOnTheNextTick}、
 * {@code offscreenWheelSamplesPreserveTransportThroughWrapReversalAndRepair}。
 * 适配仅限把 {@code TrackBeltPhase} 换成 {@link BeltLinkPhase}，以及原私有辅助
 * {@code wrapAngle} 改由 {@link BeltTestSupport#wrapAngle(double)} 提供。</p>
 *
 * <p>其余 5 个用例（{@code nearUnwrapsToTheNearestTwoPiBranchAndRoundsTiesToEven}、
 * {@code advanceAfterOffscreenTrackingAnchorsAtFirstContactWithoutResettingTransport}、
 * {@code labelCountsLinksProportionallyToUnwrappedTravelAcrossManyTurns}、
 * {@code labelDoesNotClampPartialTickOutsideUnitInterval}、
 * {@code reanchoringMovesTheZeroPointWithoutResettingAccumulatedTransport}）为公共化后新增的边界 /
 * 文档语义测试，并非从 MM 迁入。依赖 {@code InterpolatedFrame} / 渲染常量的用例留在 Machine-Max。</p>
 */
class BeltLinkPhaseTest {
    @Test
    void nearUnwrapsToTheNearestTwoPiBranchAndRoundsTiesToEven() {
        // 已在参考角同一圈：保持不变。
        assertEquals(0.3, BeltLinkPhase.near(0.3, 0.2), 0.0);
        // 正向跨过 +π：-3 展开为 -3 + 2π，落在参考角 3 附近。
        assertEquals(-3 + 2 * Math.PI, BeltLinkPhase.near(-3, 3), 1e-12);
        // 反向跨过 -π：3 展开为 3 - 2π，落在参考角 -3 附近。
        assertEquals(3 - 2 * Math.PI, BeltLinkPhase.near(3, -3), 1e-12);
        // 参考角本身已经跨了多圈时，结果跟随参考角所在圈数。
        assertEquals(0.1 + 2 * Math.PI, BeltLinkPhase.near(0.1, 2 * Math.PI + 0.15), 1e-12);
        assertEquals(0.1 + 5 * 2 * Math.PI, BeltLinkPhase.near(0.1, 5 * 2 * Math.PI - 0.05), 1e-12);
        assertEquals(2 * Math.PI, BeltLinkPhase.near(4 * Math.PI, 2 * Math.PI + 0.01), 1e-12);
        // 恰在 ±π 边界：rint 取偶整数倍（0 圈）。
        assertEquals(0.0, BeltLinkPhase.near(0.0, Math.PI), 0.0);
        assertEquals(0.0, BeltLinkPhase.near(0.0, -Math.PI), 0.0);
        // 对任意参考角，结果与 angle 同余且差落在 [-π, π]。
        for (double angle = -20; angle <= 20; angle += 0.7) {
            for (double reference = -30; reference <= 30; reference += 1.3) {
                double unwrapped = BeltLinkPhase.near(angle, reference);
                double difference = unwrapped - reference;
                assertTrue(difference >= -Math.PI - 1e-12 && difference <= Math.PI + 1e-12,
                        "angle=" + angle + ", reference=" + reference + ", diff=" + difference);
                double turns = (unwrapped - angle) / (2 * Math.PI);
                assertEquals(Math.rint(turns), turns, 1e-9, "must differ by an integer number of turns");
            }
        }
        // 非有限输入按 IEEE 传播。
        assertTrue(Double.isNaN(BeltLinkPhase.near(Double.NaN, 0)));
        assertTrue(Double.isNaN(BeltLinkPhase.near(0, Double.NaN)));
        assertTrue(Double.isNaN(BeltLinkPhase.near(Double.POSITIVE_INFINITY, 0)));
        assertEquals(Double.POSITIVE_INFINITY, BeltLinkPhase.near(0, Double.POSITIVE_INFINITY), 0.0);
    }

    @Test
    void advanceAfterOffscreenTrackingAnchorsAtFirstContactWithoutResettingTransport() {
        var phase = new BeltLinkPhase();
        double wheel = 0.2;
        phase.advanceWheel(wheel, 0, false);
        for (int i = 0; i < 5; i++) {
            wheel += .3;
            phase.advanceWheel(wheel, .3, false);
        }
        assertFalse(phase.hasEntry(), "只有 advanceWheel 时尚未建立接触零点");

        double rawEntry = 1.0;
        phase.advance(wheel, rawEntry, .3, false);
        assertTrue(phase.hasEntry(), "首次 advance 用本 tick 的实际时刻自动锚定");
        // 锚定后已累计的离屏输送角（1.7 rad）不归零，也不改变零点前不产生产量这一事实。
        assertEquals(0.0, phase.label(wheel, rawEntry, 1f, 2, 1), 1e-12);
        phase.advanceWheel(wheel + .1, .1, false);
        assertEquals(-.2, phase.label(wheel + .1, rawEntry, 1f, 2, 1), 1e-12);
    }

    @Test
    void labelCountsLinksProportionallyToUnwrappedTravelAcrossManyTurns() {
        var phase = new BeltLinkPhase();
        phase.advance(0, 1, 0, false);
        double total = 0;
        for (int tick = 0; tick < 40; tick++) {
            double delta = .37;
            total += delta;
            double raw = wrapAngle(total);
            phase.advance(raw, 1, delta, false);
            double signPositive = -2.0 * total;
            // 入口角不变、轮角跨多圈前进：每弧度走 radiusOverPitch 节，符号由 sign 决定。
            assertEquals(signPositive, phase.label(raw, 1, 1f, 2, 1), 1e-9, "tick=" + tick);
            assertEquals(-signPositive, phase.label(raw, 1, 1f, 2, -1), 1e-9, "tick=" + tick);
            assertEquals(signPositive * .25, phase.label(raw, 1, 1f, .5, 1), 1e-9, "tick=" + tick);
            // label 只读：重复调用不推进状态。
            double firstCall = phase.label(raw, 1, 1f, 2, 1);
            double secondCall = phase.label(raw, 1, 1f, 2, 1);
            assertEquals(firstCall, secondCall, 0.0);
        }
        assertTrue(total > 4 * Math.PI, "用例应覆盖多圈展开");
    }

    @Test
    void labelDoesNotClampPartialTickOutsideUnitInterval() {
        var phase = new BeltLinkPhase();
        phase.advance(0, 1, 0, false);
        phase.advance(1, 1, 1, false);
        for (float t : new float[]{-.5f, 1.5f}) {
            double actual = t * t;
            assertEquals(-actual, phase.label(actual, 1, t, 1, 1), 1e-12, "t=" + t);
        }
    }

    @Test
    void poseDrivesPhaseAcrossAngleWrapAndBrokenTransportStaysFrozen() {
        var phase = new BeltLinkPhase();
        phase.advance(3, 1, 0, false);
        phase.advance(-3, 1, .3, false);
        assertEquals(-(2 * Math.PI - 6), phase.label(-3, 1, 1, 1, 1), 1e-12);
        double locked = phase.label(-3, 1, 1, 1, 1);
        phase.advance(-2, 1, 1, true);
        assertEquals(locked, phase.label(-2, 1, 1, 1, 1), 1e-12);
        phase.advance(-1, 1, 1, false);
        assertEquals(locked, phase.label(-1, 1, 1, 1, 1), 1e-12);
        phase.advance(0, 1, 1, false);
        assertEquals(locked - 1, phase.label(0, 1, 1, 1, 1), 1e-12);
    }

    @Test
    void partialFramesFollowActualPoseRatherThanLinearAngularPrediction() {
        var phase = new BeltLinkPhase();
        phase.advance(0, 1, 0, false);
        phase.advance(1, 1, 1, false);
        for (float t : new float[]{0, .2f, .5f, .9f, 1}) {
            double actual = t * t;
            assertEquals(-actual, phase.label(actual, 1, t, 1, 1), 1e-12);
        }
    }

    @Test
    void firstVisibleFrameAnchorsAtItsActualPoseAndKeepsThatAnchorOnTheNextTick() {
        var phase = new BeltLinkPhase();
        phase.advanceWheel(3, 0, false);
        phase.advanceWheel(wrapAngle(3.8), .8, false);
        assertFalse(phase.hasEntry());

        phase.anchorEntry(wrapAngle(3.3), .7, .5f);
        assertTrue(phase.hasEntry());
        assertEquals(0, phase.label(wrapAngle(3.3), .7, .5f, 2, 1), 1e-12);
        assertEquals(-.56, phase.label(wrapAngle(3.6), .72, .75f, 2, 1), 1e-12);

        phase.advance(wrapAngle(4.1), .74, .3, false);
        assertEquals(-1.52, phase.label(wrapAngle(4.1), .74, 1, 2, 1), 1e-12);
    }

    @Test
    void reanchoringMovesTheZeroPointWithoutResettingAccumulatedTransport() {
        var phase = new BeltLinkPhase();
        phase.advanceWheel(0, 0, false);
        phase.advanceWheel(.5, .5, false);
        phase.anchorEntry(.5, 2.0, 1f);
        assertEquals(0.0, phase.label(.5, 2.0, 1f, 1, 1), 1e-12);
        phase.advance(.7, 2.0, .2, false);
        assertEquals(-.2, phase.label(.7, 2.0, 1f, 1, 1), 1e-12);
        // 入口角可以传相差整圈 2π 的等价展开值：near 把它收回与存储入口角最近的同一分支。
        assertEquals(-.2, phase.label(.7, 2.0 + 2 * Math.PI, 1f, 1, 1), 1e-12,
                "标签只依赖入口角相对输送角的偏移，入口角换成等价展开值不改变结果");

        // 再次锚定：零点移到此刻，但输送角保持 .7，不回到 0。
        phase.anchorEntry(.7, 3.0, 1f);
        assertEquals(0.0, phase.label(.7, 3.0, 1f, 1, 1), 1e-12);
        phase.advanceWheel(.8, .1, false);
        assertEquals(-.1, phase.label(.8, 3.0, 1f, 1, 1), 1e-12);
    }

    @Test
    void offscreenWheelSamplesPreserveTransportThroughWrapReversalAndRepair() {
        var phase = new BeltLinkPhase();
        double wheel = 2.8;
        phase.advance(wheel, 3, 0, false);

        double[] steps = {3.7, 2.5, -4.8, -1.2, .8, -3.6, .65};
        boolean[] frozen = {false, false, false, true, true, false, false};
        for (int i = 0; i < steps.length - 1; i++) {
            wheel += steps[i];
            phase.advanceWheel(wrapAngle(wheel), frozen[i] ? 0 : steps[i], frozen[i]);
        }
        wheel += steps[steps.length - 1];
        double entry = wrapAngle(3.7);
        double beforeTick = phase.label(wrapAngle(wheel), entry, 1, 1, 1);
        phase.advance(wrapAngle(wheel), entry, steps[steps.length - 1], false);
        assertEquals(-1.35, beforeTick, 1e-12);
        assertEquals(beforeTick, phase.label(wrapAngle(wheel), entry, 1, 1, 1), 1e-12);
    }
}
