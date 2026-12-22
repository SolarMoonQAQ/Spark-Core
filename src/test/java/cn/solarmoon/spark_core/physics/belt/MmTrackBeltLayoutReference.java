package cn.solarmoon.spark_core.physics.belt;

import cn.solarmoon.spark_core.physics.geometry.BeltPath2D;
import cn.solarmoon.spark_core.physics.geometry.Vec2;

/**
 * 测试专用：冻结的 Machine-Max {@code TrackBeltLayout} 外层算法（提交 {@code e2efdfbd}），
 * 用于与新公共 {@link BeltLinkLayout} 做逐节数值对拍。
 *
 * <p><b>不是生产代码。</b>只保留原类第 13–56 行与第 171–174 行的外层布局（构造、{@code count/isValid/spacing/spacing(sample)/sample/positive}），
 * 原样复制其字段、运算顺序与常量；不包含 {@code InterpolatedFrame}，也不引入任何渲染依赖。
 * 与原类唯一的文字差异是 Java 21 的 {@code getFirst()/getLast()} 改为 Java 17 的 {@code get(0)/get(size()-1)}，
 * 以及去掉了构造参数校验（原类没有校验）。</p>
 *
 * <p>故意保持“冻结”：不要随新实现一起重构或补校验，否则对拍就失去意义。若未来要删除它，
 * 应先确保有新的独立证据覆盖“公共实现与 MM 数值等价”。</p>
 */
final class MmTrackBeltLayoutReference {
    private final BeltPath2D path;
    private final BeltPath2D.ArcContact contact;
    private final int count;
    private final double pitch, entryLabel, engaged, start, end, rest;

    MmTrackBeltLayoutReference(BeltPath2D path, BeltPath2D.ArcContact contact, int count,
                               double pitch, double entryLabel) {
        this.path = path;
        this.contact = contact;
        this.count = count;
        this.pitch = pitch;
        this.entryLabel = entryLabel;
        start = path.distanceAt(contact.contactPoints().get(0));
        end = path.distanceAt(contact.contactPoints().get(contact.contactPoints().size() - 1));
        double covered = positive(end - start, path.length());
        if (Math.abs(contact.sweep()) > Math.PI * 2 - 1e-8) covered = path.length();
        rest = path.length() - covered;
        engaged = contact.contactLength() / pitch;
    }

    int count() {
        return count;
    }

    boolean isValid() {
        return rest > 1e-8 && engaged < count && engaged > 0;
    }

    double spacing() {
        return Math.max(pitch, rest / (count - engaged));
    }

    double spacing(BeltPath2D.Sample sample) {
        return sample.edgeIndex() == -1 ? pitch : rest / (count - engaged);
    }

    BeltPath2D.Sample sample(int index) {
        double u = positive(index - entryLabel, count);
        if (u < engaged) {
            var circle = path.inputCircles().get(contact.wheelIndex());
            double sign = Math.signum(contact.sweep());
            double angle = contact.startAngle() + sign * u * pitch / circle.radius();
            Vec2 normal = Vec2.fromAngle(angle, 1);
            return new BeltPath2D.Sample(circle.pointAt(angle), normal.leftNormal().mul(sign),
                    normal, -1, start + u * pitch);
        }
        return path.sampleAt(end + rest * (u - engaged) / (count - engaged));
    }

    static double positive(double value, double period) {
        double result = value % period;
        return result < 0 ? result + period : result;
    }
}
