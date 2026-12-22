package cn.solarmoon.spark_core.physics.belt;

import cn.solarmoon.spark_core.physics.geometry.BeltPath2D;
import cn.solarmoon.spark_core.physics.geometry.Circle2D;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.rotate;
import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.wheels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新旧对拍：在固定与确定性随机输入上，把公共 {@link BeltLinkLayout} 与测试内冻结的
 * {@link MmTrackBeltLayoutReference}（Machine-Max {@code TrackBeltLayout} 外层算法原样副本）
 * 逐节比较。凡参考实现布局有效处，要求字段 / 间距逐位一致（{@code doubleToLongBits} 相等）。
 *
 * <p>覆盖：两轮、五轮有序布局、顺/逆时针绕向、凸包回退、全圆退化、包络过短无效布局，
 * 以及随机半径/间距/绕向/任意有限 {@code entryLabel}。</p>
 */
class BeltLinkLayoutParityTest {
    @Test
    void matchesFrozenMmOuterLayoutOnFixedInputs() {
        int comparedLayouts = 0;
        // 1) 五轮有序非凸布局：两个绕向，多个位于环缝 / 啮合边界两侧 / 多圈偏移的 entryLabel。
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.build(wheels(-.6), 1e-9, clockwise);
            var contact = path.wheelContact(0);
            int count = path.linkCount(.19);
            double pitch = path.length() / count;
            double engaged = contact.contactLength() / pitch;
            double[] labels = {
                    -engaged - 1e-8, -engaged + 1e-8, -count, -12.75, -1e-8, 0.0, 1e-8, .4,
                    count - engaged, count - 1e-8, count - .5, count, count + .6, 3 * count + 7.125
            };
            for (double label : labels) {
                compare(path, contact, count, pitch, label);
                comparedLayouts++;
            }
        }
        // 2) 两轮 stadium：显式两个绕向，多个节距取整所得 count。
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)), 1e-9, clockwise);
            var contact = path.wheelContact(0);
            for (double pitch : new double[]{.1, .2, .1875}) {
                int count = path.linkCount(pitch);
                for (double label : new double[]{-.37, 0.0, .37, 5.5, count - .25, count + 12.75}) {
                    compare(path, contact, count, pitch, label);
                    comparedLayouts++;
                }
            }
        }
        // 3) 凸包回退：两绕向、固定 67 节，多种标签。
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.convexFallback(wheels(-.6), clockwise);
            var contact = path.wheelContact(0);
            double pitch = path.length() / 67;
            for (double label : new double[]{-5.2, -.125, 0.0, .4, 33.3, 66.9, 67.1}) {
                compare(path, contact, 67, pitch, label);
                comparedLayouts++;
            }
        }
        // 4) 两轮包含 -> 外圆整圈接触：两边都判无效，count 不变。
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.build(List.of(new Circle2D(0, 0, .8), new Circle2D(.05, 0, .2)),
                    1e-9, clockwise);
            var contact = path.wheelContact(0);
            compare(path, contact, path.linkCount(.1), .1, 0);
            compare(path, contact, 1000, 1.0, 12.5);
            comparedLayouts += 2;
        }
        // 5) 包络过短（engaged >= count）：构造成功、两边都判无效。
        {
            var path = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)));
            var contact = path.wheelContact(0);
            compare(path, contact, 20, contact.contactLength() / 20.5, 0);
            compare(path, contact, 20, contact.contactLength() / 20.5, -.75);
            comparedLayouts += 2;
        }
        assertTrue(comparedLayouts > 50, "comparedLayouts=" + comparedLayouts);
    }

    @Test
    void matchesFrozenMmOuterLayoutOnRandomInputs() {
        Random random = new Random(0x5EEDC0DEL);
        int compared = 0;
        int attempts = 0;
        while (compared < 48 && attempts < 1000) {
            attempts++;
            boolean clockwise = random.nextBoolean();
            List<Circle2D> input;
            if (random.nextBoolean()) {
                // 两个外离圆：随机半径 0.2–0.6 m、圆心距 1.4–4.0 m、随机旋转与弦向位置。
                double r1 = .2 + random.nextDouble() * .4;
                double r2 = .2 + random.nextDouble() * .4;
                double distance = 1.4 + random.nextDouble() * 2.6;
                double direction = random.nextDouble() * 2 * Math.PI;
                input = List.of(new Circle2D(0, 0, r1),
                        new Circle2D(Math.cos(direction) * distance, Math.sin(direction) * distance, r2));
            } else {
                // 五轮非凸有序布局：随机中间轮高度（模拟悬挂行程）并整体旋转。
                double middle = -.9 + random.nextDouble() * .6;
                input = rotate(wheels(middle), random.nextDouble() * 2 * Math.PI);
            }
            BeltPath2D path;
            try {
                path = BeltPath2D.build(input, 1e-9, clockwise);
            } catch (RuntimeException geometryFailure) {
                // 随机轮组偶尔几何退化（如求解器判定不可行）时跳过该样本，不影响固定随机种子的可重复性。
                continue;
            }
            var contact = path.wheelContact(0);
            if (contact == null) continue;
            int count = 16 + random.nextInt(160);
            double pitch = path.length() / count;
            // 任意有限 entryLabel：覆盖负数、多圈偏移、分数与贴近整数边界的值。
            double label = (random.nextDouble() * 8 - 4) * count
                    + (random.nextBoolean() ? random.nextDouble() * 1e-3 : random.nextDouble());
            var expected = new MmTrackBeltLayoutReference(path, contact, count, pitch, label);
            if (!expected.isValid()) continue;
            compare(path, contact, count, pitch, label);
            compared++;
        }
        assertEquals(48, compared, "attempts=" + attempts + "：应收集到足够多的有效随机样本");
    }

    /**
     * 对一次构造做新旧对拍。
     *
     * <p>参考实现无效时只比较 {@code count()} 与 {@code isValid()}（此时采样 / 间距无契约）；
     * 有效时逐节比较全部字段与间距，并要求 {@code double} 位模式完全一致。</p>
     */
    private static void compare(BeltPath2D path, BeltPath2D.ArcContact contact, int count,
                                double pitch, double entryLabel) {
        var expected = new MmTrackBeltLayoutReference(path, contact, count, pitch, entryLabel);
        var actual = new BeltLinkLayout(path, contact, count, pitch, entryLabel);
        String context = "count=" + count + ", pitch=" + pitch + ", entryLabel=" + entryLabel;
        assertEquals(expected.count(), actual.count(), context);
        assertEquals(expected.isValid(), actual.isValid(), context);
        if (!expected.isValid()) return;

        assertEquals(bits(expected.spacing()), bits(actual.spacing()), context + " spacing()");
        // 全量材料节号 0..count-1，再加负数、超过 count、多圈偏移与边界序号。
        for (int index = 0; index < count; index++) {
            compareSample(expected, actual, index, context);
        }
        int[] extra = {-3 * count, -count - 1, -count, -1, count, count + 1, count + 37, 4 * count + 5};
        for (int index : extra) {
            compareSample(expected, actual, index, context);
        }
    }

    /** 比较参考实现与公共实现在同一标签序号上的样本及该样本的节间距（逐位）。 */
    private static void compareSample(MmTrackBeltLayoutReference expected, BeltLinkLayout actual,
                                      int index, String context) {
        BeltPath2D.Sample e = expected.sample(index);
        BeltPath2D.Sample a = actual.sample(index);
        String at = context + ", index=" + index;
        assertEquals(e.edgeIndex(), a.edgeIndex(), at + " edgeIndex");
        assertEquals(bits(e.arcLength()), bits(a.arcLength()), at + " arcLength");
        assertEquals(bits(e.point().x()), bits(a.point().x()), at + " point.x");
        assertEquals(bits(e.point().y()), bits(a.point().y()), at + " point.y");
        assertEquals(bits(e.tangent().x()), bits(a.tangent().x()), at + " tangent.x");
        assertEquals(bits(e.tangent().y()), bits(a.tangent().y()), at + " tangent.y");
        assertEquals(bits(e.normal().x()), bits(a.normal().x()), at + " normal.x");
        assertEquals(bits(e.normal().y()), bits(a.normal().y()), at + " normal.y");
        assertEquals(bits(expected.spacing(e)), bits(actual.spacing(a)), at + " spacing(sample)");
    }

    private static long bits(double value) {
        return Double.doubleToLongBits(value);
    }
}
