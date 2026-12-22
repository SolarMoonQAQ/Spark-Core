package cn.solarmoon.spark_core.physics.belt;

import org.junit.jupiter.api.Test;

import java.util.function.DoubleUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BeltSagDynamics#blendFactor(double)} 的纯函数测试：常量、公式、钳制边界、NaN / 负零与收敛性。
 */
class BeltSagDynamicsTest {
    @Test
    void constantsMatchTheSourceStateValues() {
        assertEquals(1.0 / 20.0, BeltSagDynamics.TICK_SECONDS, 0.0);
        assertEquals(0.15, BeltSagDynamics.SAG_SECONDS, 0.0);
    }

    @Test
    void blendFactorFollowsFirstOrderLowPassAndClampsElapsedTimeToZeroTick() {
        DoubleUnaryOperator sourceFormula = seconds ->
                -Math.expm1(-Math.min(0.05, Math.max(0.0, seconds)) / 0.15);
        double[] frameTimes = {1e-9, 1e-6, .001, 1.0 / 240, 1.0 / 144, 1.0 / 120, 1.0 / 60,
                1.0 / 30, 1.0 / 20, .05, .06, 1.0, 100.0};
        for (double seconds : frameTimes) {
            double expected = sourceFormula.applyAsDouble(seconds);
            double actual = BeltSagDynamics.blendFactor(seconds);
            // 与来源实现 Math.clamp(seconds, 0, TICK_SECONDS) 的公式逐位一致。
            assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual),
                    "seconds=" + seconds);
            // 独立用 1 - exp(-t/τ) 口径核对（-expm1 与 1-exp 仅有末位舍入差异）。
            double closedForm = 1.0 - Math.exp(-Math.min(0.05, Math.max(0.0, seconds)) / 0.15);
            assertEquals(closedForm, actual, 1e-15, "seconds=" + seconds);
        }
        double max = 1.0 - Math.exp(-1.0 / 3.0);
        assertEquals(0.28346868942621073, max, 1e-16);
        assertEquals(max, BeltSagDynamics.blendFactor(BeltSagDynamics.TICK_SECONDS), 1e-15);
        // 达到或超过上限（含 +∞）都钳制到同一个最大系数。
        double atTick = BeltSagDynamics.blendFactor(BeltSagDynamics.TICK_SECONDS);
        assertEquals(atTick, BeltSagDynamics.blendFactor(BeltSagDynamics.TICK_SECONDS * 1.0001), 0.0);
        assertEquals(atTick, BeltSagDynamics.blendFactor(1.0), 0.0);
        assertEquals(atTick, BeltSagDynamics.blendFactor(Double.POSITIVE_INFINITY), 0.0);
        assertTrue(atTick > 0.0, "最大值是正的有限系数");
    }

    @Test
    void nonPositiveTimeYieldsPositiveZeroWhileNaNPropagates() {
        // 小于等于 0（含负无穷、-0.0）都钳制到 +0.0；Math.expm1(-0.0) 为 -0.0，取负后是 +0.0。
        for (double seconds : new double[]{-100.0, -1.0, -1e-300, -0.0, 0.0}) {
            double actual = BeltSagDynamics.blendFactor(seconds);
            assertEquals(0.0, actual, 0.0, "seconds=" + seconds);
            assertEquals(Double.doubleToLongBits(0.0), Double.doubleToLongBits(actual),
                    "必须返回 +0.0 而不是 -0.0: seconds=" + seconds);
        }
        for (double seconds : new double[]{Double.NEGATIVE_INFINITY}) {
            assertEquals(Double.doubleToLongBits(0.0),
                    Double.doubleToLongBits(BeltSagDynamics.blendFactor(seconds)));
        }
        assertTrue(Double.isNaN(BeltSagDynamics.blendFactor(Double.NaN)),
                "NaN 必须继续传播，不能被钳成 0 或上限");
        // 最小正数仍是正系数且不溢出。
        double tiny = BeltSagDynamics.blendFactor(Double.MIN_VALUE);
        assertTrue(tiny > 0 && tiny < 1e-300);
    }

    @Test
    void blendFactorIsStrictlyIncreasingInsideTheClampWindow() {
        double previous = -1.0;
        for (int i = 0; i <= 100; i++) {
            double seconds = BeltSagDynamics.TICK_SECONDS * i / 100.0;
            double factor = BeltSagDynamics.blendFactor(seconds);
            assertTrue(factor >= 0 && factor <= 1, "factor must stay in [0, 1]: " + factor);
            assertTrue(factor > previous, "must increase at seconds=" + seconds);
            previous = factor;
        }
        // 20 TPS（1/20 s）与 60 FPS（1/60 s）下分别约走完差值的 28.35% 与 10.52%。
        assertEquals(1.0 - Math.exp(-1.0 / 3.0), BeltSagDynamics.blendFactor(1.0 / 20), 1e-15);
        assertEquals(1.0 - Math.exp(-1.0 / 9.0), BeltSagDynamics.blendFactor(1.0 / 60), 1e-15);
    }

    @Test
    void repeatedBlendingApproachesTargetMonotonicallyWithoutOvershoot() {
        double height = 0.0;
        double target = 0.12;
        for (int frame = 0; frame < 2000; frame++) {
            double factor = BeltSagDynamics.blendFactor(1.0 / 60);
            height += factor * (target - height);
            assertTrue(height >= 0.0 && height <= target, "frame=" + frame + ", height=" + height);
        }
        assertEquals(target, height, 1e-9);
        // 向下收敛同样不过冲。
        height = target;
        for (int frame = 0; frame < 2000; frame++) {
            height += BeltSagDynamics.blendFactor(1.0 / 60) * (0.0 - height);
            assertTrue(height >= 0.0 && height <= target);
        }
        assertEquals(0.0, height, 1e-9);
    }
}
