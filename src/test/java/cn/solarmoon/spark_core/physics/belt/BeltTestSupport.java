package cn.solarmoon.spark_core.physics.belt;

import cn.solarmoon.spark_core.physics.geometry.BeltPath2D;
import cn.solarmoon.spark_core.physics.geometry.Circle2D;
import cn.solarmoon.spark_core.physics.geometry.Vec2;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code physics.belt} 测试共用夹具：五轮履带轮组、绕主动轮旋转、角度折回，以及“相位 + 布局”的组合采样。
 *
 * <p>这些方法从 Machine-Max {@code TrackBeltLayoutTest} 的同名私有辅助原样迁入，仅把类型换成公共 API，
 * 以保持相位 / 布局集成用例的输入与断言口径不变。</p>
 */
final class BeltTestSupport {
    private BeltTestSupport() {
    }

    /**
     * 五轮轮组：主动轮 (-2, 1, r=.4)、两个下负重轮、一个高度可调的中间轮、末负重轮。
     *
     * @param middle 中间轮（索引 2）的 y 坐标（米）；调整它模拟悬挂压缩 / 抬轮
     * @return 按“主动轮 → 下行程 → 上行程”锚定顺序排列的轮组
     */
    static List<Circle2D> wheels(double middle) {
        return List.of(new Circle2D(-2, 1, .4), new Circle2D(-1.5, -.6, .35),
                new Circle2D(0, middle, .35), new Circle2D(1.5, -.6, .35), new Circle2D(2, 1, .4));
    }

    /**
     * 把整个轮组绕首个（主动）轮圆心旋转 {@code angle} 弧度，模拟主动轮带动轮系自转。
     *
     * @param wheels 轮组（首元素为旋转中心）
     * @param angle 旋转角（弧度）
     * @return 旋转后的新轮组
     */
    static List<Circle2D> rotate(List<Circle2D> wheels, double angle) {
        Vec2 origin = wheels.get(0).center();
        return wheels.stream().map(c -> {
            Vec2 d = c.center().sub(origin);
            return new Circle2D(origin.x() + d.x() * Math.cos(angle) - d.y() * Math.sin(angle),
                    origin.y() + d.x() * Math.sin(angle) + d.y() * Math.cos(angle), c.radius());
        }).toList();
    }

    /** 把角度折回 {@code (-π, π]}，模拟客户端 {@code atan2} 实测值。 */
    static double wrapAngle(double angle) {
        return Math.atan2(Math.sin(angle), Math.cos(angle));
    }

    /**
     * 按相位当前标签构造主动轮（索引 0、半径 0.4 m）接触的布局，并断言其有效。
     *
     * <p>与来源测试的辅助函数一致：入口角取 {@code arc.startAngle() + wheel}，
     * {@code radiusOverPitch = 0.4 / pitch}，方向取 {@code signum(arc.sweep())}。</p>
     *
     * @param path 当前包络路径（通常由 {@link #rotate(List, double)} 后的轮组构建）
     * @param phase 已推进到当前 tick 的相位
     * @param wheel 当前实测主动轮自转角（弧度，已折回）
     * @param pitch 名义节长（米）
     * @param count 链节数
     * @param t 帧间插值比例
     * @return 断言为有效的布局
     */
    static BeltLinkLayout layout(BeltPath2D path, BeltLinkPhase phase, double wheel,
                                 double pitch, int count, float t) {
        var arc = path.wheelContact(0);
        double label = phase.label(wheel, arc.startAngle() + wheel, t, .4 / pitch, Math.signum(arc.sweep()));
        var result = new BeltLinkLayout(path, arc, count, pitch, label);
        assertTrue(result.isValid());
        return result;
    }
}
