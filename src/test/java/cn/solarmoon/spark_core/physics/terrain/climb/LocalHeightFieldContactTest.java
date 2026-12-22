package cn.solarmoon.spark_core.physics.terrain.climb;

import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.HARD;
import static cn.solarmoon.spark_core.physics.terrain.climb.LocalHeightField.SurfaceType.NONE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划 §7.4 的 {@link LocalHeightField#solveContact} 行为锁定测试：平地、平面斜坡、合成台阶（三轮平滑后的真实台阶场）、
 * 1 毫米内跳过迭代的阈值、无效高度场与 NaN/null 输入。固定的是照搬 Machine-Max 的固定点公式与现状，
 * 不引入额外校验或收敛修正。
 */
class LocalHeightFieldContactTest {

    // =====================================================================
    // 平地
    // =====================================================================

    @Test
    void flatGroundReturnsProjectedHeightUpNormalAndFormulaPenetration() {
        LocalHeightField flat = flatField(2, HARD, 4f);
        float radius = 0.5f;
        Vector3f initial = new Vector3f(2.5f, 4.0f, 2.5f);

        // 轮心比相切高度低 0.1 米 -> 侵入 0.1。
        Vector3f center = new Vector3f(2.5f, 4.4f, 2.5f);
        Vector3f centerBefore = center.clone();
        Vector3f initialBefore = initial.clone();
        LocalHeightField.ContactResult penetrating = flat.solveContact(center, radius, initial);

        assertEquals(2.5f, penetrating.contact().x, 1.0e-6f);
        assertEquals(4.0f, penetrating.contact().y, 1.0e-6f);
        assertEquals(2.5f, penetrating.contact().z, 1.0e-6f);
        // 平坦高度场零梯度 -> 单位化后 x/z 为 -0.0f、y=1；数值等于 (0,1,0)，但 Vector3f.equals 区分 -0.0f。
        assertUp(penetrating.normal(), "平地接触法线");
        assertEquals(0.1f, penetrating.penetration(), 1.0e-6f);
        // 输入向量不被修改（内部 subtract 不原地改写 wheelCenter）。
        assertEquals(centerBefore, center);
        assertEquals(initialBefore, initial);

        // 轮心比相切高度高 0.3 米 -> 分离，penetration 为负。
        LocalHeightField.ContactResult separated = flat.solveContact(
                new Vector3f(2.5f, 4.8f, 2.5f), radius, initial);
        assertEquals(-0.3f, separated.penetration(), 1.0e-6f);
        assertEquals(4.0f, separated.contact().y, 1.0e-6f);

        // 恰好相切 -> penetration 0。
        LocalHeightField.ContactResult tangent = flat.solveContact(
                new Vector3f(2.5f, 4.5f, 2.5f), radius, initial);
        assertEquals(0f, tangent.penetration(), 1.0e-6f);
    }

    // =====================================================================
    // 平面斜坡
    // =====================================================================

    @Test
    void planarSlopeMatchesClosedFormFixedPoint() {
        // 半径 3、原点 (0,0)、7x7 全 HARD 平面 h(i,j)=0.75*i - 0.5*j + 2，不调用 smooth。
        // 全网格法线恒为 n = normalize(-0.75, 1, 0.5)，固定点一次迭代即到达。
        LocalHeightField field = new LocalHeightField(3);
        for (int gx = 0; gx < 7; gx++) {
            for (int gz = 0; gz < 7; gz++) {
                field.setColumn(gx, gz, HARD, 0.75f * gx - 0.5f * gz + 2f);
            }
        }
        Vector3f normal = new Vector3f(-0.75f, 1f, 0.5f).normalize();
        float radius = 0.5f;
        float centerX = 3.5f;
        float centerZ = 3.5f;

        // 反推的球面接触水平位置：x = centerX - n.x * radius，z = centerZ - n.z * radius。
        float expectedX = centerX - normal.x * radius;
        float expectedZ = centerZ - normal.z * radius;
        // 平面闭式高度 h = 0.75*(x-0.5) - 0.5*(z-0.5) + 2。
        float expectedH = 0.75f * (expectedX - 0.5f) - 0.5f * (expectedZ - 0.5f) + 2f;

        // 令轮心沿法线方向比相切位置低 0.05 米：相切时 center.y = h + n.y*radius。
        float centerY = expectedH + normal.y * radius - 0.05f;
        float expectedPenetration = radius - (centerY - expectedH) / normal.y;

        Vector3f center = new Vector3f(centerX, centerY, centerZ);
        LocalHeightField.ContactResult result = field.solveContact(
                center, radius, new Vector3f(centerX, 1.0f, centerZ));

        assertEquals(expectedX, result.contact().x, 2.0e-5f);
        assertEquals(expectedH, result.contact().y, 2.0e-5f);
        assertEquals(expectedZ, result.contact().z, 2.0e-5f);
        assertEquals(normal.x, result.normal().x, 1.0e-6f);
        assertEquals(normal.y, result.normal().y, 1.0e-6f);
        assertEquals(normal.z, result.normal().z, 1.0e-6f);
        assertEquals(expectedPenetration, result.penetration(), 2.0e-4f);
        assertTrue(result.penetration() > 0f, "轮心压入斜坡 0.05 米应得到正侵入量");

        // 返回的接触点/法线确实取自高度场查询，且侵入量满足既有公式。
        assertEquals(field.getHeight(result.contact().x, result.contact().z), result.contact().y, 1.0e-6f);
        Vector3f fieldNormal = field.getNormal(result.contact().x, result.contact().z);
        assertEquals(fieldNormal.x, result.normal().x, 1.0e-6f);
        assertEquals(fieldNormal.y, result.normal().y, 1.0e-6f);
        assertEquals(fieldNormal.z, result.normal().z, 1.0e-6f);
        assertEquals(radius - (center.y - result.contact().y) / result.normal().y,
                result.penetration(), 1.0e-6f);
    }

    // =====================================================================
    // 合成台阶（StepHeightField：真实三轮平滑后的台阶）
    // =====================================================================

    @Test
    void smoothedStepContactMatchesThreeIterationReferenceAndReportsWhereItStopped() {
        LocalHeightField field = StepHeightField.atX3(1f);
        float radius = 0.5f;
        Vector3f center = new Vector3f(3.4f, 0.45f, 3.5f);
        Vector3f initial = new Vector3f(3.4f, 0.5f, 3.5f);

        LocalHeightField.ContactResult result = field.solveContact(center, radius, initial);
        LocalHeightField.ContactResult reference = referenceContact(field, center, radius, initial);

        // 与“最多三次固定点迭代”的参考公式一致。
        assertEquals(reference.contact().x, result.contact().x, 1.0e-6f);
        assertEquals(reference.contact().y, result.contact().y, 1.0e-6f);
        assertEquals(reference.contact().z, result.contact().z, 1.0e-6f);
        assertEquals(reference.normal().x, result.normal().x, 1.0e-6f);
        assertEquals(reference.normal().y, result.normal().y, 1.0e-6f);
        assertEquals(reference.normal().z, result.normal().z, 1.0e-6f);
        assertEquals(reference.penetration(), result.penetration(), 1.0e-6f);

        // 显式数值回归：轮心 (3.4, 0.45, 3.5)、半径 0.5、初始接触 (3.4, 0.5, 3.5)。
        // 台阶平滑后列 3=1/6、列4=11/18；法线向 -X 倾斜，反推接触点向 +X 移到约 3.5521。
        assertEquals(3.5521f, result.contact().x, 3.0e-3f);
        assertEquals(3.5f, result.contact().z, 1.0e-6f);
        assertEquals(0.1898f, result.contact().y, 3.0e-3f);
        assertEquals(-0.3047f, result.normal().x, 5.0e-3f);
        assertEquals(0.9525f, result.normal().y, 5.0e-3f);
        assertEquals(0f, result.normal().z, 1.0e-6f);
        assertEquals(0.2268f, result.penetration(), 5.0e-3f);
        // 非严格：contact 只在语义上对 y 取了高度场高度，不代表已经收敛到不动点。
        assertEquals(field.getHeight(result.contact().x, result.contact().z), result.contact().y, 1.0e-6f);
        Vector3f atContact = field.getNormal(result.contact().x, result.contact().z);
        assertEquals(atContact.x, result.normal().x, 1.0e-6f);
        assertEquals(atContact.y, result.normal().y, 1.0e-6f);
        assertEquals(atContact.z, result.normal().z, 1.0e-6f);
        assertEquals(radius - (center.y - result.contact().y) / result.normal().y,
                result.penetration(), 1.0e-6f);

        // 三次上限是可观测的：按返回位置再做一步固定点会继续移动超过 0.1 毫米，说明结果尚未完全收敛；
        // 更多次迭代的不动点与返回位置不同，而返回位置恰好等于参考实现的 3 次结果。
        float xAfterThree = result.contact().x;
        float xAfterFour = center.x - field.getNormal(xAfterThree, center.z).x * radius;
        assertTrue(Math.abs(xAfterFour - xAfterThree) > 1.0e-4f,
                "该台阶场景在第 3 次迭代后仍应离不动点超过 0.1 mm，实际步长 " + Math.abs(xAfterFour - xAfterThree));
        float xAfterMany = xAfterThree;
        for (int i = 0; i < 20; i++) {
            xAfterMany = center.x - field.getNormal(xAfterMany, center.z).x * radius;
        }
        assertNotEquals(xAfterMany, xAfterThree, 1.0e-4f);
        assertEquals(xAfterThree, reference.contact().x, 1.0e-6f);
    }

    @Test
    void initialContactWithinOneMillimetreSkipsIterationWhileTwoMillimetresIterates() {
        LocalHeightField field = StepHeightField.atX3(1f);
        float radius = 0.5f;
        Vector3f center = new Vector3f(3.4000f, 0.45f, 3.5f);

        // 初始接触与轮心相距 0.9 mm（平方 8.1e-7 <= 1e-6）：跳过整个循环，X/Z 原样沿用初始接触点，
        // 即使它与轮心不重合。法线与侵入量仍按该位置重新查询。
        Vector3f nearInitial = new Vector3f(3.4009f, 0.45f, 3.5f);
        LocalHeightField.ContactResult skipped = field.solveContact(center, radius, nearInitial);
        assertEquals(3.4009f, skipped.contact().x, 0f);
        assertEquals(3.5f, skipped.contact().z, 0f);
        assertEquals(field.getHeight(3.4009f, 3.5f), skipped.contact().y, 1.0e-6f);
        Vector3f nearNormal = field.getNormal(3.4009f, 3.5f);
        assertEquals(nearNormal.x, skipped.normal().x, 1.0e-6f);
        assertEquals(nearNormal.y, skipped.normal().y, 1.0e-6f);
        assertEquals(radius - (center.y - skipped.contact().y) / skipped.normal().y,
                skipped.penetration(), 1.0e-6f);
        // 跳过迭代时 contact.x 等于初始接触点 3.4009，而任何一次正常迭代都会把它移到 >3.5。
        assertTrue(skipped.contact().x < 3.41f);

        // 相距 2 mm（平方 4e-6 > 1e-6）：进入固定点迭代，接触点被法线反推到台阶上方约 3.55。
        Vector3f farInitial = new Vector3f(3.4020f, 0.45f, 3.5f);
        LocalHeightField.ContactResult iterated = field.solveContact(center, radius, farInitial);
        assertTrue(iterated.contact().x > 3.5f, "超过 1 mm 阈值应执行迭代并移动接触点");
        assertEquals(3.5521f, iterated.contact().x, 3.0e-3f);
    }

    // =====================================================================
    // 无效高度场、NaN 与 null
    // =====================================================================

    @Test
    void invalidHeightFieldReturnsInitialHorizontalPositionWithNegativeInfinityHeightAndPenetration() {
        // 全新半径 2 场：任何位置都没有表面。
        LocalHeightField empty = new LocalHeightField(2);
        Vector3f center = new Vector3f(2.5f, 1.0f, 2.5f);
        Vector3f initial = new Vector3f(2.5f, 0.5f, 2.5f);
        LocalHeightField.ContactResult none = empty.solveContact(center, 0.5f, initial);

        // 首次 getHeight 即 -Infinity -> 循环 break，x/z 保持 initial 的坐标（不是反推后的值）。
        assertEquals(2.5f, none.contact().x);
        assertEquals(Float.NEGATIVE_INFINITY, none.contact().y);
        assertEquals(2.5f, none.contact().z);
        assertEquals(new Vector3f(0f, 1f, 0f), none.normal());
        assertEquals(Float.NEGATIVE_INFINITY, none.penetration());
        assertEquals(center, new Vector3f(2.5f, 1.0f, 2.5f));
        assertEquals(initial, new Vector3f(2.5f, 0.5f, 2.5f));

        // 高度场部分有效、但初始接触落在无效列：同样保留该初始坐标并返回 -Infinity。
        LocalHeightField partial = new LocalHeightField(2);
        for (int gx = 0; gx < 5; gx++) {
            for (int gz = 0; gz < 5; gz++) {
                if (gx == 0) {
                    partial.setColumn(gx, gz, NONE, Float.NEGATIVE_INFINITY);
                } else {
                    partial.setColumn(gx, gz, HARD, 1f);
                }
            }
        }
        Vector3f offSurfaceInitial = new Vector3f(0.5f, 0.5f, 2.5f);
        LocalHeightField.ContactResult badStart = partial.solveContact(center, 0.5f, offSurfaceInitial);
        assertEquals(0.5f, badStart.contact().x, 0f);
        assertEquals(Float.NEGATIVE_INFINITY, badStart.contact().y);
        assertEquals(2.5f, badStart.contact().z, 0f);
        assertEquals(new Vector3f(0f, 1f, 0f), badStart.normal());
        assertEquals(Float.NEGATIVE_INFINITY, badStart.penetration());
    }

    @Test
    void nanCoordinatePropagatesToAllContactResultComponents() {
        LocalHeightField flat = flatField(2, HARD, 4f);
        Vector3f center = new Vector3f(2.5f, 4.4f, 2.5f);
        LocalHeightField.ContactResult result = flat.solveContact(
                center, 0.5f, new Vector3f(Float.NaN, 4.0f, 2.5f));

        // 现状：wheelCenter.subtract(initialContact).lengthSquared() 因 NaN 为 NaN，而 `NaN > 1e-6f` 为 false，
        // 因此固定点循环被整体跳过（不是被无穷检查 break）；x/z 保留初始接触点坐标（NaN 与 2.5），
        // 随后在 (NaN, 2.5) 取高度/法线：contact=(NaN, NaN, 2.5)、normal 三分量全 NaN、penetration=NaN。
        String actual = "contact=" + result.contact() + " normal=" + result.normal()
                + " penetration=" + result.penetration();
        assertTrue(Float.isNaN(result.contact().x), actual);
        assertTrue(Float.isNaN(result.contact().y), actual);
        // 循环被跳过：未被 NaN 污染的 z 分量原样保留初始接触点值 2.5。
        assertEquals(2.5f, result.contact().z, 0f, actual);
        assertTrue(Float.isNaN(result.normal().x), actual);
        assertTrue(Float.isNaN(result.normal().y), actual);
        assertTrue(Float.isNaN(result.normal().z), actual);
        assertTrue(Float.isNaN(result.penetration()), actual);

        // 只有轮心 Y 为 NaN 时：水平位置与高度仍来自有限场，法线向上，但侵入量公式产生 NaN。
        LocalHeightField.ContactResult nanY = flat.solveContact(
                new Vector3f(2.5f, Float.NaN, 2.5f), 0.5f, new Vector3f(2.5f, 4.0f, 2.5f));
        assertEquals(2.5f, nanY.contact().x, 1.0e-6f);
        assertEquals(4.0f, nanY.contact().y, 1.0e-6f);
        assertEquals(2.5f, nanY.contact().z, 1.0e-6f);
        assertUp(nanY.normal(), "仅有轮心 Y 为 NaN 时平地法线仍应为数值 (0,1,0)");
        assertTrue(Float.isNaN(nanY.penetration()));
    }

    @Test
    void nullArgumentsThrowNullPointerException() {
        LocalHeightField flat = flatField(1, HARD, 2f);
        Vector3f center = new Vector3f(1.5f, 2.5f, 1.5f);
        Vector3f initial = new Vector3f(1.5f, 2.0f, 1.5f);
        assertThrows(NullPointerException.class, () -> flat.solveContact(null, 0.5f, initial));
        assertThrows(NullPointerException.class, () -> flat.solveContact(center, 0.5f, null));
    }

    // =====================================================================
    // 辅助
    // =====================================================================

    private static LocalHeightField flatField(int radius, LocalHeightField.SurfaceType type, float height) {
        int size = radius * 2 + 1;
        LocalHeightField field = new LocalHeightField(radius);
        for (int gx = 0; gx < size; gx++) {
            for (int gz = 0; gz < size; gz++) {
                field.setColumn(gx, gz, type, height);
            }
        }
        field.smooth();
        return field;
    }

    /** 数值比较法线是否为竖直向上（容忍零梯度产生的 -0.0f 分量）。 */
    private static void assertUp(Vector3f normal, String message) {
        assertTrue(normal.x == 0f && normal.y == 1f && normal.z == 0f,
                message + " 应为数值 (0,1,0)，实际 (" + normal.x + ", " + normal.y + ", " + normal.z + ")");
    }

    /**
     * 测试内的独立参考实现：逐字执行 Javadoc 描述的“最多三次固定点迭代”公式，只通过公共查询
     * {@link LocalHeightField#getHeight} / {@link LocalHeightField#getNormal} 读数，不调用 {@code solveContact}。
     */
    private static LocalHeightField.ContactResult referenceContact(LocalHeightField field, Vector3f center,
                                                                   float radius, Vector3f initial) {
        float x = initial.x;
        float z = initial.z;
        Vector3f normal = new Vector3f();
        if (center.subtract(initial).lengthSquared() > 1.0e-6f) {
            for (int i = 0; i < 3; i++) {
                float h = field.getHeight(x, z);
                if (Float.isInfinite(h)) break;
                normal.set(field.getNormal(x, z));
                x = center.x - normal.x * radius;
                z = center.z - normal.z * radius;
            }
        }
        float h = field.getHeight(x, z);
        Vector3f contact = new Vector3f(x, h, z);
        normal.set(field.getNormal(x, z));
        float penetration = radius - (center.y - h) / normal.y;
        return new LocalHeightField.ContactResult(contact, normal, penetration);
    }
}
