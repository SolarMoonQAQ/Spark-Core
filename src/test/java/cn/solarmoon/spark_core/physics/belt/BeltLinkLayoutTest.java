package cn.solarmoon.spark_core.physics.belt;

import cn.solarmoon.spark_core.physics.geometry.BeltPath2D;
import cn.solarmoon.spark_core.physics.geometry.Circle2D;
import cn.solarmoon.spark_core.physics.geometry.Vec2;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.layout;
import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.rotate;
import static cn.solarmoon.spark_core.physics.belt.BeltTestSupport.wheels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BeltLinkLayout} 的布局 / 构造契约 / 相位集成测试。
 *
 * <p><b>迁移归属。</b>以下 6 个用例从 Machine-Max {@code TrackBeltLayoutTest} 迁移，保留原用例名与断言：
 * {@code supportFlappingKeepsNonEngagedTravelBelowThreeMillimeters}、
 * {@code lockedSprocketRetainsMaterialPositionsAfterTravelAndSuspensionChange}、
 * {@code movingEntryPointDoesNotDragEngagedLinks}、
 * {@code fallbackCarriesExposedSprocketContactAndCanRecover}、
 * {@code engagedLinkRotatesExactlyWithSprocket}、
 * {@code exitAndLoopSeamAreContinuousAndLabelsRepeatOnlyAfterCountLinks}。
 * 适配仅限：{@code TrackBeltLayout}/{@code TrackBeltPhase} 换成公共类型；原测试私有辅助
 * {@code wheels/rotate/layout} 移入 {@link BeltTestSupport}；{@code supportFlapping...} 的垂度滤波系数
 * 改用抽出的 {@link BeltSagDynamics#blendFactor(double)}（原为 {@code TrackBeltState.sagBlendFactor}）。
 * 断言本身未改。</p>
 *
 * <p>其余用例均为公共化后新增，覆盖构造参数校验（含负 sweep 与零长接触回归）、全圆 / 退化接触、
 * {@code engaged} 与 {@code count} 边界、固定角节距与自由段均匀弧长、{@code spacing()} 下限差异、
 * 索引 / 标签周期，以及啮合 {@code arcLength} 跨路径弧长零点的解析口径。</p>
 *
 * <p>依赖 {@code InterpolatedFrame} / {@code TrackRenderer.LINK_LENGTH_RATIO} 的 3 个渲染插值用例留在
 * Machine-Max；纯 {@link BeltLinkPhase} 用例（含 {@code poseDrivesPhase...} 等 4 个迁移用例）在
 * {@link BeltLinkPhaseTest}；{@code freeHeightFollowsProjectedGravityAndTheSpanLengthCap} 是纯几何测试，
 * 随 Phase 1 {@code BeltPath2DTest} 覆盖，未在 belt 包重复。</p>
 */
class BeltLinkLayoutTest {
    @Test
    void supportFlappingKeepsNonEngagedTravelBelowThreeMillimeters() {
        var base = BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)));
        var contact = base.wheelContact(0);
        var buffer = new BeltPath2D.SagBuffer();
        int lower = -1;
        for (int i = 0; i < base.segments().size(); i++) {
            var span = base.segments().get(i);
            if (span.isStraight() && span.start().y() < 0) lower = i;
        }
        assertTrue(lower >= 0);
        int count = base.linkCount(.1875);
        double[] heights = new double[base.segments().size()];
        var fixed = new BeltLinkLayout(base, contact, count, .1875, .4);
        for (int fps : new int[]{20, 30, 60, 120}) {
            for (int phaseMs : new int[]{0, 13, 24}) {
                double[] min = new double[count], max = new double[count];
                Arrays.fill(min, Double.POSITIVE_INFINITY);
                Arrays.fill(max, Double.NEGATIVE_INFINITY);
                heights[lower] = 0;
                for (int frame = 0; frame < fps * 3; frame++) {
                    boolean supported = (frame * 1000 + phaseMs * fps) / (50 * fps) % 2 == 0;
                    double target = supported ? 0 : BeltPath2D.freeSagHeight(3, 1);
                    // 垂度低通系数来自抽出的纯函数 BeltSagDynamics（替代 MM TrackBeltState.sagBlendFactor）。
                    heights[lower] += BeltSagDynamics.blendFactor(1.0 / fps) * (target - heights[lower]);
                    var path = base.withSag(new Vec2(0, -1), heights, buffer);
                    if (frame < fps) continue;
                    var changed = new BeltLinkLayout(path, contact, count, .1875, .4);
                    assertTrue(changed.isValid());
                    for (int i = 0; i < count; i++) {
                        var sample = changed.sample(i);
                        var baseline = fixed.sample(i);
                        if (baseline.edgeIndex() == -1) {
                            assertEquals(baseline.point(), sample.point());
                            assertEquals(.1875, changed.spacing(sample), 1e-12);
                        } else {
                            double travel = sample.arcLength() - baseline.arcLength();
                            min[i] = Math.min(min[i], travel);
                            max[i] = Math.max(max[i], travel);
                        }
                    }
                }
                for (int i = 0; i < count; i++) {
                    if (fixed.sample(i).edgeIndex() != -1) {
                        assertTrue(max[i] - min[i] < .003, "fps=" + fps + ", phaseMs=" + phaseMs
                                + ", link=" + i + ", travel=" + (max[i] - min[i]));
                    }
                }
            }
        }
    }

    @Test
    void lockedSprocketRetainsMaterialPositionsAfterTravelAndSuspensionChange() {
        for (boolean clockwise : new boolean[]{false, true}) {
            for (double travel : new double[]{0, 10, 100, 1000}) {
                var first = BeltPath2D.build(wheels(-.6), 1e-9, clockwise);
                int count = first.linkCount(.19);
                double pitch = first.length() / count;
                var phase = new BeltLinkPhase();
                phase.advance(0, first.wheelContact(0).startAngle(), 0, false);
                double spin = travel / .4;
                double raw = Math.atan2(Math.sin(spin), Math.cos(spin));
                var a = BeltPath2D.build(rotate(wheels(-.6), -spin), 1e-9, clockwise);
                var b = BeltPath2D.build(rotate(wheels(-.5), -spin), 1e-9, clockwise);
                phase.advance(raw, a.wheelContact(0).startAngle() + raw, spin, false);
                var la = layout(a, phase, raw, pitch, count, 1);
                phase.advance(raw, b.wheelContact(0).startAngle() + raw, 0, false);
                var lb = layout(b, phase, raw, pitch, count, 1);
                int compared = 0;
                for (int i = 0; i < count; i++) {
                    var sa = la.sample(i);
                    var sb = lb.sample(i);
                    if (sa.edgeIndex() == -1 && sb.edgeIndex() == -1) {
                        assertEquals(0, sa.point().distance(sb.point()), 1e-10);
                        compared++;
                    }
                }
                assertTrue(compared > 1);
            }
        }
    }

    @Test
    void movingEntryPointDoesNotDragEngagedLinks() {
        var a = BeltPath2D.build(wheels(-.6));
        var b = BeltPath2D.build(rotate(wheels(-.6), .1));
        int count = a.linkCount(.19);
        double pitch = a.length() / count;
        var phase = new BeltLinkPhase();
        phase.advance(0, a.wheelContact(0).startAngle(), 0, false);
        var la = layout(a, phase, 0, pitch, count, 1);
        phase.advance(0, b.wheelContact(0).startAngle(), 0, false);
        var lb = layout(b, phase, 0, pitch, count, 1);
        int compared = 0;
        for (int i = 0; i < count; i++) {
            if (la.sample(i).edgeIndex() == -1 && lb.sample(i).edgeIndex() == -1) {
                assertEquals(0, la.sample(i).point().distance(lb.sample(i).point()), 1e-10);
                compared++;
            }
        }
        assertTrue(compared > 1);
    }

    @Test
    void fallbackCarriesExposedSprocketContactAndCanRecover() {
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.convexFallback(wheels(-.6), clockwise);
            var arc = path.wheelContact(0);
            assertNotNull(arc);
            assertEquals(clockwise ? -1 : 1, Math.signum(arc.sweep()));
            var phase = new BeltLinkPhase();
            phase.advance(0, arc.startAngle(), 0, false);
            var before = layout(path, phase, 0, path.length() / 67, 67, 1);
            var normal = BeltPath2D.build(wheels(-.6), 1e-9, clockwise);
            phase.advance(0, normal.wheelContact(0).startAngle(), 0, false);
            var after = layout(normal, phase, 0, path.length() / 67, 67, 1);
            int compared = 0;
            for (int i = 0; i < 67; i++) {
                if (before.sample(i).edgeIndex() == -1 && after.sample(i).edgeIndex() == -1) {
                    assertEquals(0, before.sample(i).point().distance(after.sample(i).point()), 1e-10);
                    compared++;
                }
            }
            assertTrue(compared > 1);
        }
    }

    @Test
    void engagedLinkRotatesExactlyWithSprocket() {
        var a = BeltPath2D.build(wheels(-.6));
        double spin = .15;
        var b = BeltPath2D.build(rotate(wheels(-.6), -spin));
        int count = a.linkCount(.19);
        double pitch = a.length() / count;
        var phase = new BeltLinkPhase();
        phase.advance(0, a.wheelContact(0).startAngle(), 0, false);
        var la = layout(a, phase, 0, pitch, count, 1);
        phase.advance(spin, b.wheelContact(0).startAngle() + spin, spin, false);
        var lb = layout(b, phase, spin, pitch, count, 1);
        int compared = 0;
        for (int i = 0; i < count; i++) {
            if (la.sample(i).edgeIndex() == -1 && lb.sample(i).edgeIndex() == -1) {
                assertEquals(0, la.sample(i).point().distance(lb.sample(i).point()), 1e-10);
                compared++;
            }
        }
        assertTrue(compared > 1);
    }

    @Test
    void exitAndLoopSeamAreContinuousAndLabelsRepeatOnlyAfterCountLinks() {
        var path = BeltPath2D.build(wheels(-.6));
        var arc = path.wheelContact(0);
        double pitch = path.length() / 67, engaged = arc.contactLength() / pitch;
        var before = new BeltLinkLayout(path, arc, 67, pitch, -engaged + 1e-8);
        var after = new BeltLinkLayout(path, arc, 67, pitch, -engaged - 1e-8);
        assertTrue(before.sample(0).point().distance(after.sample(0).point()) < 1e-7);
        before = new BeltLinkLayout(path, arc, 67, pitch, 1e-8);
        after = new BeltLinkLayout(path, arc, 67, pitch, -1e-8);
        assertTrue(before.sample(0).point().distance(after.sample(0).point()) < 1e-7);
        for (int i = 0; i < 67; i++) {
            assertEquals(0, after.sample(i).point().distance(after.sample(i + 67).point()), 1e-10);
            for (int j = 0; j < i; j++) {
                assertTrue(after.sample(i).point().distance(after.sample(j).point()) > 1e-6);
            }
        }
    }

    @Test
    void sagBlendFactorHandlesZeroTickAndUpperClamp() {
        assertEquals(0.0, BeltSagDynamics.blendFactor(0.0), 0.0);
        assertEquals(0.0, BeltSagDynamics.blendFactor(-1.0), 0.0);
        double atTick = BeltSagDynamics.blendFactor(0.05);
        assertEquals(1.0 - Math.exp(-1.0 / 3.0), atTick, 1e-15);
        assertEquals(atTick, BeltSagDynamics.blendFactor(1.0), 0.0);
        assertEquals(atTick, BeltSagDynamics.blendFactor(Double.POSITIVE_INFINITY), 0.0);
    }

    // ---------------------------------------------------------------------
    // 构造参数校验契约：null -> NullPointerException，其余非法值 -> IllegalArgumentException。
    // 几何不可行（全圆 / 退化 / engaged >= count）不抛异常，只通过 isValid() == false 报告。
    // ---------------------------------------------------------------------

    @Test
    void rejectsInvalidConstructorParametersAndAcceptsEdgeValidConfigurations() {
        var path = twoWheelPath(false);
        var contact = path.wheelContact(0);

        assertThrows(NullPointerException.class, () -> new BeltLinkLayout(null, contact, 10, .2, 0));
        assertThrows(NullPointerException.class, () -> new BeltLinkLayout(path, null, 10, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, 0, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, -1, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, 20, 0.0, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, 20, -0.2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, 20, Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, contact, 20, .2, Double.NaN));
        assertThrows(IllegalArgumentException.class,
                () -> new BeltLinkLayout(path, contact, 20, .2, Double.POSITIVE_INFINITY));

        var singleLink = new BeltLinkLayout(path, contact, 1, path.length() / 2, 0);
        assertTrue(singleLink.isValid());
        assertEquals(singleLink.sample(0), singleLink.sample(1));

        var overflowEngaged = new BeltLinkLayout(path, contact, 20, Double.MIN_VALUE, 0);
        assertFalse(overflowEngaged.isValid());
    }

    @Test
    void validatesArcContactStructureAndSupportsClockwiseNegativeSweep() {
        var path = twoWheelPath(false);
        var valid = path.wheelContact(0);
        List<Vec2> points = List.of(new Vec2(.4, 0), new Vec2(.4, .4));

        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(-1, valid.startAngle(), valid.sweep(), valid.contactLength(), valid.contactPoints()),
                20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(2, valid.startAngle(), valid.sweep(), valid.contactLength(), valid.contactPoints()),
                20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, 1, .4, List.of()), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, 1, .4, List.of(new Vec2(.4, 0))), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, 1, .4, List.of(new Vec2(Double.NaN, 0), new Vec2(.4, .4))), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, Double.NaN, 1, .4, points), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, Double.NaN, .4, points), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, 1, -0.1, points), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, 0, .4, points), 20, .2, 0));
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path,
                new BeltPath2D.ArcContact(0, 0, -1, 0, points), 20, .2, 0));

        double tolerance = 1e-9 * Math.max(1.0, valid.contactLength());
        assertTrue(new BeltLinkLayout(path, new BeltPath2D.ArcContact(
                valid.wheelIndex(), valid.startAngle(), valid.sweep(),
                valid.contactLength() + tolerance * .1, valid.contactPoints()), 20, .2, 0).isValid());
        assertThrows(IllegalArgumentException.class, () -> new BeltLinkLayout(path, new BeltPath2D.ArcContact(
                valid.wheelIndex(), valid.startAngle(), valid.sweep(),
                valid.contactLength() + tolerance * 2, valid.contactPoints()), 20, .2, 0));

        var cwPath = twoWheelPath(true);
        var cwArc = cwPath.wheelContact(0);
        assertNotNull(cwArc);
        assertTrue(cwArc.sweep() < 0);
        var cwLayout = new BeltLinkLayout(cwPath, cwArc, 20, cwArc.contactLength() / 19.5, 0);
        assertTrue(cwLayout.isValid());
        assertEquals(-1, cwLayout.sample(0).edgeIndex());
    }

    // ---------------------------------------------------------------------
    // 几何边界：全圆接触 / 退化接触 / engaged 与 count 的边界。
    // ---------------------------------------------------------------------

    @Test
    void fullCircleContactConstructsButIsAlwaysInvalidBecauseFreePathIsZero() {
        for (boolean clockwise : new boolean[]{false, true}) {
            var path = BeltPath2D.build(List.of(new Circle2D(0, 0, .8), new Circle2D(.05, 0, .2)),
                    1e-9, clockwise);
            var contact = path.wheelContact(0);
            assertNotNull(contact, "外圆整圈接触");
            assertEquals(2 * Math.PI, Math.abs(contact.sweep()), 0.0);
            assertEquals(contact.sweep() < 0 ? -2 * Math.PI : 2 * Math.PI, contact.sweep(), 0.0);

            // 典型取整：engaged ≈ 50.26 >= count=50，同时 rest=0；构造成功但无效。
            int count = path.linkCount(.1);
            var layout = new BeltLinkLayout(path, contact, count, .1, 0);
            assertEquals(count, layout.count());
            assertFalse(layout.isValid());

            // 单独隔离 rest=0 条件：count 很大、pitch 很大时 engaged=5.03<count，仍因没有自由路径而无效。
            var generous = new BeltLinkLayout(path, contact, 1000, 1.0, 0);
            assertTrue(contact.contactLength() / 1.0 < 1000);
            assertFalse(generous.isValid(), "全圆接触 rest=0，无论 count/pitch 如何都无效");
        }
    }

    @Test
    void degenerateZeroLengthContactConstructsButHasNoEngagedLinksAndIsInvalid() {
        var path = twoWheelPath(false);
        var arc = path.wheelContact(0);
        Vec2 point = path.inputCircles().get(arc.wheelIndex()).pointAt(arc.startAngle());
        for (double zero : new double[]{0.0, -0.0}) {
            var degenerate = new BeltPath2D.ArcContact(arc.wheelIndex(), arc.startAngle(), zero, zero,
                    List.of(point));
            var layout = new BeltLinkLayout(path, degenerate, 20, .2, 0);
            assertEquals(20, layout.count());
            assertFalse(layout.isValid(), "engaged = 0 不满足 engaged > 0");
        }
    }

    @Test
    void engagedCountJustBelowCountIsValidButAtOrAboveCountIsInvalid() {
        var path = twoWheelPath(false);
        var arc = path.wheelContact(0);
        int count = 20;
        double contactLength = arc.contactLength();
        // pitch = contactLength / (count - 0.5) => engaged = count - 0.5 ∈ (0, count)，自由路径足够。
        var below = new BeltLinkLayout(path, arc, count, contactLength / (count - 0.5), 0);
        assertTrue(below.isValid());
        assertEquals(count, below.count(), "有效布局的 count 不被 engaged 改写");
        // pitch = contactLength / (count + 0.5) => engaged = count + 0.5 > count，自由路径虽有剩余也分不到节位。
        var above = new BeltLinkLayout(path, arc, count, contactLength / (count + 0.5), 0);
        assertFalse(above.isValid());
        assertEquals(count, above.count());
    }

    // ---------------------------------------------------------------------
    // 采样语义：啮合段固定角节距、自由段均匀弧长、间距下限差异、索引 / 标签周期。
    // ---------------------------------------------------------------------

    @Test
    void engagedLinksKeepFixedAngularPitchAndFreeLinksShareRemainingPathUniformly() {
        var path = twoWheelPath(false);
        var arc = path.wheelContact(0);
        double radius = path.inputCircles().get(arc.wheelIndex()).radius();
        double pitch = .2;
        int count = path.linkCount(pitch);
        double entryLabel = .37;
        var layout = new BeltLinkLayout(path, arc, count, pitch, entryLabel);
        assertTrue(layout.isValid());
        assertEquals(count, layout.count());

        double sign = Math.signum(arc.sweep());
        double angularStep = pitch / radius;
        double start = path.distanceAt(arc.contactPoints().get(0));
        double end = path.distanceAt(arc.contactPoints().get(arc.contactPoints().size() - 1));
        double covered = positive(end - start, path.length());
        double rest = path.length() - covered;
        double engaged = arc.contactLength() / pitch;
        double freeSpacing = rest / (count - engaged);
        // count = linkCount(pitch) 把整圈节数四舍五入到整数，自由路径均分略小于名义 pitch。
        assertTrue(freeSpacing < pitch, "freeSpacing=" + freeSpacing + ", pitch=" + pitch);
        // 无参 spacing() 有 max(pitch, ...) 下限，因此返回 pitch；与 spacing(sample) 的差异是来源实现的既有语义。
        assertEquals(pitch, layout.spacing(), 0.0);

        Vec2 center = path.inputCircles().get(arc.wheelIndex()).center();
        int engagedLinks = 0, freeLinks = 0, adjacentEngagedPairs = 0;
        double previousEngagedAngle = Double.NaN, previousEngagedArc = Double.NaN;
        double previousFreeArc = Double.NaN;
        int previousFreeIndex = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            var sample = layout.sample(i);
            double u = positive(i - entryLabel, count);
            if (u < engaged) {
                engagedLinks++;
                assertEquals(-1, sample.edgeIndex(), "link " + i + " 属于啮合段，edgeIndex 必须是 -1 哨兵");
                double angle = arc.startAngle() + sign * u * pitch / radius;
                Vec2 expectedNormal = Vec2.fromAngle(angle, 1);
                assertEquals(1.0, sample.normal().length(), 1e-12);
                assertEquals(expectedNormal.x(), sample.normal().x(), 1e-12);
                assertEquals(expectedNormal.y(), sample.normal().y(), 1e-12);
                // 采样点 = 轮心 + 半径 × 单位径向，法线指向轮外侧。
                assertEquals(radius, sample.point().distance(center), 1e-12);
                assertEquals(center.x() + expectedNormal.x() * radius, sample.point().x(), 1e-12);
                assertEquals(center.y() + expectedNormal.y() * radius, sample.point().y(), 1e-12);
                // 切线 = 法线左旋 90° 再乘绕向；单位、正交，手性由 sweep 符号决定。
                Vec2 expectedTangent = expectedNormal.leftNormal().mul(sign);
                assertEquals(expectedTangent.x(), sample.tangent().x(), 1e-12);
                assertEquals(expectedTangent.y(), sample.tangent().y(), 1e-12);
                assertEquals(1.0, sample.tangent().length(), 1e-12);
                assertEquals(0.0, sample.tangent().dot(sample.normal()), 1e-12);
                assertEquals(sign, sample.normal().cross(sample.tangent()), 1e-12);
                // arcLength 是从接触起点量起的啮合弧长（米）：start + u * pitch。
                assertEquals(start + u * pitch, sample.arcLength(), 1e-12);
                // 啮合样本的真实节间距恒为 pitch。
                assertEquals(pitch, layout.spacing(sample), 0.0);

                // 相邻标签序号的啮合节：圆心角步距固定为 pitch / r，弧长步距为 pitch。
                double actualAngle = Math.atan2(sample.point().y() - center.y(), sample.point().x() - center.x());
                if (i > 0 && !Double.isNaN(previousEngagedAngle)) {
                    double delta = Math.IEEEremainder(actualAngle - previousEngagedAngle, 2 * Math.PI) * sign;
                    assertEquals(angularStep, delta, 1e-9, "link " + i + " 的固定角步距");
                    assertEquals(pitch, sample.arcLength() - previousEngagedArc, 1e-12);
                    adjacentEngagedPairs++;
                }
                previousEngagedAngle = actualAngle;
                previousEngagedArc = sample.arcLength();
            } else {
                freeLinks++;
                assertTrue(sample.edgeIndex() >= 0, "link " + i + " 属于自由路径，edgeIndex 应为基础折线边下标");
                assertEquals(freeSpacing, layout.spacing(sample), 0.0);
                double expectedArc = end + rest * (u - engaged) / (count - engaged);
                var expectedSample = path.sampleAt(expectedArc);
                assertEquals(expectedSample.edgeIndex(), sample.edgeIndex());
                assertEquals(expectedSample.arcLength(), sample.arcLength(), 1e-12);
                assertEquals(0.0, expectedSample.point().distance(sample.point()), 1e-12);
                assertEquals(0.0, expectedSample.tangent().distance(sample.tangent()), 1e-12);
                assertEquals(0.0, expectedSample.normal().distance(sample.normal()), 1e-12);
                // 连续的自由路径标签序号之间，路径弧长恰好增加 freeSpacing。
                if (previousFreeIndex == i - 1) {
                    assertEquals(freeSpacing, sample.arcLength() - previousFreeArc, 1e-12,
                            "link " + i + " 与上一自由节应等弧长间隔");
                }
                previousFreeArc = sample.arcLength();
                previousFreeIndex = i;
            }
        }
        assertTrue(engagedLinks > 1, "engagedLinks=" + engagedLinks);
        assertTrue(freeLinks > 1, "freeLinks=" + freeLinks);
        assertEquals(count, engagedLinks + freeLinks);
        assertTrue(adjacentEngagedPairs > 1, "应至少有 3 个相邻啮合节用于核对固定角步距");
    }

    @Test
    void engagedArcLengthIsAnalyticFromContactStartAndCrossesThePathSeamWithoutNormalization() {
        // 真实凸包回退路径：折线首点取自轮缘任意位置，主动轮包裹弧跨过路径弧长零点（start 靠近路径末端，end 回绕到前端）。
        var path = BeltPath2D.convexFallback(wheels(-.6), false);
        var arc = path.wheelContact(0);
        assertNotNull(arc);
        double start = path.distanceAt(arc.contactPoints().get(0));
        double end = path.distanceAt(arc.contactPoints().get(arc.contactPoints().size() - 1));
        assertTrue(start > end, "接触弧应跨过路径弧长零点: start=" + start + ", end=" + end);

        double pitch = .19;
        int count = 67;
        var layout = new BeltLinkLayout(path, arc, count, pitch, 0);
        assertTrue(layout.isValid());
        double engaged = arc.contactLength() / pitch;
        assertTrue(start + engaged * pitch > path.length(),
                "啮合段的解析弧长应越过整个路径周长");

        Circle2D wheel = path.inputCircles().get(arc.wheelIndex());
        double sign = Math.signum(arc.sweep());
        int engagedSamples = 0, freeSamples = 0, rawBeyondLength = 0, crossingIndex = -1;
        for (int i = 0; i < count; i++) {
            var sample = layout.sample(i);
            double u = positive(i, count); // entryLabel = 0，且 0 <= i < count
            if (u < engaged) {
                engagedSamples++;
                assertEquals(-1, sample.edgeIndex(), "啮合样本 edgeIndex 固定为 -1 哨兵");
                // 啮合 arcLength 是从接触弧起点量起的解析值 start + u * pitch，不按路径长度取模。
                assertEquals(start + u * pitch, sample.arcLength(), 1e-12, "link " + i + " 解析弧长");
                // 即使越过了 path.length()，采样点、切线、法线仍按同一固定角步距解析放在轮缘上。
                double angle = arc.startAngle() + sign * u * pitch / wheel.radius();
                Vec2 normal = Vec2.fromAngle(angle, 1);
                assertEquals(wheel.radius(), sample.point().distance(wheel.center()), 1e-12);
                assertEquals(wheel.x() + Math.cos(angle) * wheel.radius(), sample.point().x(), 1e-12);
                assertEquals(wheel.y() + Math.sin(angle) * wheel.radius(), sample.point().y(), 1e-12);
                assertEquals(normal.x(), sample.normal().x(), 1e-12);
                assertEquals(normal.y(), sample.normal().y(), 1e-12);
                assertEquals(pitch, layout.spacing(sample), 0.0);
                if (sample.arcLength() >= path.length()) {
                    rawBeyondLength++;
                    crossingIndex = i;
                }
            } else {
                freeSamples++;
                assertTrue(sample.edgeIndex() >= 0, "非啮合样本应来自 path.sampleAt，edgeIndex 非负");
                // 只有非啮合样本经 sampleAt 归一化：arcLength 落在 [0, path.length())。
                assertTrue(sample.arcLength() >= 0.0 && sample.arcLength() < path.length(),
                        "link " + i + " 的路径归一化弧长越界: " + sample.arcLength());
                assertEquals(path.sampleAt(sample.arcLength()).arcLength(), sample.arcLength(), 0.0);
            }
        }
        assertTrue(engagedSamples > 1, "engagedSamples=" + engagedSamples);
        assertTrue(freeSamples > 1, "freeSamples=" + freeSamples);
        assertEquals(count, engagedSamples + freeSamples);
        assertTrue(rawBeyondLength >= 1, "应至少有一个啮合样本的未归一化 arcLength >= path.length()");
        assertTrue(crossingIndex >= 0);

        // 对照：对同一个数值，只有 path.sampleAt 才按路径周长取模；BeltLinkLayout 的啮合样本保留原始解析弧长。
        var raw = layout.sample(crossingIndex);
        assertEquals(-1, raw.edgeIndex());
        assertTrue(raw.arcLength() >= path.length());
        var wrapped = path.sampleAt(raw.arcLength());
        assertTrue(wrapped.edgeIndex() >= 0);
        assertTrue(wrapped.arcLength() < path.length());
        assertEquals(raw.arcLength() - path.length(), wrapped.arcLength(), 1e-12);
    }

    @Test
    void linkIndexAndEntryLabelArePeriodicModuloCount() {
        var path = twoWheelPath(false);
        var arc = path.wheelContact(0);
        double pitch = .2;
        int count = path.linkCount(pitch);
        var base = new BeltLinkLayout(path, arc, count, pitch, 0);
        var shiftedByCount = new BeltLinkLayout(path, arc, count, pitch, count);
        assertTrue(base.isValid());
        assertTrue(shiftedByCount.isValid());

        for (int i = 0; i < count; i++) {
            var expected = base.sample(i);
            // 同一材料节每隔 count 个标签序号重复；负数与多圈偏移同理。
            assertSampleEquals(expected, base.sample(i + count), 1e-10, "i+count, link=" + i);
            assertSampleEquals(expected, base.sample(i - count), 1e-10, "i-count, link=" + i);
            assertSampleEquals(expected, base.sample(i + 5 * count), 1e-10, "i+5count, link=" + i);
            assertSampleEquals(expected, base.sample(i - 3 * count), 1e-10, "i-3count, link=" + i);
            // entryLabel 增加正好一个 count：等价于遍历起点整圈平移，同一标签序号落在同一物理节位。
            assertSampleEquals(expected, shiftedByCount.sample(i), 1e-10, "entryLabel+count, link=" + i);
            assertEquals(base.spacing(expected), shiftedByCount.spacing(shiftedByCount.sample(i)), 0.0);
        }
        assertSampleEquals(base.sample(count - 1), base.sample(-1), 1e-10, "负索引按正模回绕");
        assertSampleEquals(base.sample(0), base.sample(count), 1e-10, "索引 count 回到 0");

        // 非整数、负数的 entryLabel 同样只影响相位；加整数个 count 不改变任何样本。
        var fractional = new BeltLinkLayout(path, arc, count, pitch, -2.3);
        var fractionalShifted = new BeltLinkLayout(path, arc, count, pitch, -2.3 + count);
        for (int i = 0; i < count; i++) {
            assertSampleEquals(fractional.sample(i), fractionalShifted.sample(i), 1e-9,
                    "fractional label shift, link=" + i);
        }
    }

    // ---------------------------------------------------------------------
    // 夹具与断言辅助。
    // ---------------------------------------------------------------------

    /** 两个等半径外离轮：路径起点在轮 0 接触弧首点，弧长零点即 start=0。 */
    private static BeltPath2D twoWheelPath(boolean clockwise) {
        return BeltPath2D.build(List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4)), 1e-9, clockwise);
    }

    /** 与实现同口径的实数正模；测试用它独立计算期望节位 u。 */
    private static double positive(double value, double period) {
        double result = value % period;
        return result < 0 ? result + period : result;
    }

    /** 逐字段比较两个样本：点 / 切线 / 法线 / 弧长按容差，边下标与间距类型精确。 */
    private static void assertSampleEquals(BeltPath2D.Sample expected, BeltPath2D.Sample actual,
                                           double tolerance, String message) {
        assertEquals(expected.edgeIndex(), actual.edgeIndex(), message + ": edgeIndex");
        assertEquals(expected.arcLength(), actual.arcLength(), tolerance, message + ": arcLength");
        assertEquals(expected.point().x(), actual.point().x(), tolerance, message + ": point.x");
        assertEquals(expected.point().y(), actual.point().y(), tolerance, message + ": point.y");
        assertEquals(expected.tangent().x(), actual.tangent().x(), tolerance, message + ": tangent.x");
        assertEquals(expected.tangent().y(), actual.tangent().y(), tolerance, message + ": tangent.y");
        assertEquals(expected.normal().x(), actual.normal().x(), tolerance, message + ": normal.x");
        assertEquals(expected.normal().y(), actual.normal().y(), tolerance, message + ": normal.y");
    }
}
