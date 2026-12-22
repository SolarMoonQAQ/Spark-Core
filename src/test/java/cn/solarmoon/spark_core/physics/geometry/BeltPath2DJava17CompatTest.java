package cn.solarmoon.spark_core.physics.geometry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java 17 机械替换的守护测试与 NaN 运行时行为。
 *
 * <p>MM 原码基于 Java 21：{@code List.getFirst()/getLast()} 与 {@code Math.clamp(double, double, double)}
 * 在 Spark-Core 的 Java 17 工具链下不可用。本类锁定：</p>
 * <ul>
 *   <li>五个几何源文件与 {@code package-info.java} 的<b>代码</b>（去掉注释/字面量之后）不含任何
 *       Java 21 专有 API，也不引入 Minecraft/JME/JOML/Forge 依赖；</li>
 *   <li>{@code BeltPath2D} 的每个 {@code Math.clamp(value, min, max)} 调用点都替换为
 *       {@code Math.min(max, Math.max(value, min))}。该形式对边界有序的有限区间与 JDK 21
 *       {@code Math.clamp} 逐位等价：NaN 继续传播为 NaN，{@code value = -0.0}、{@code min = 0.0}
 *       时经 {@code Math.max} 归一为 {@code +0.0}（会保留 {@code -0.0} 的三元式不满足契约）；</li>
 *   <li>序列集合访问均改写为 {@code get(0)/get(size() - 1)}；</li>
 *   <li>{@code OrderedBeltSolver} 仍为包私有 final，{@code BeltPath2D} 仍为 public final；</li>
 *   <li>NaN/无穷大垂度、方向与退化段在运行时被安全归零，不会抛异常或产生非有限上界。</li>
 * </ul>
 *
 * <p>说明：{@code Math.clamp} 的四个调用点只产生中间量（夹取后的 {@code along} 或参数 {@code u}），
 * {@code -0.0} 与 {@code +0.0} 经过平方或 {@code u == 0} 分支后对外不可区分，因此“{@code -0.0}
 * 归一为 {@code +0.0}”由第一段的源码形状断言锁定，并配合本类对所用 JDK 语义的直接断言；NaN 行为
 * 另有端到端运行时断言。</p>
 */
class BeltPath2DJava17CompatTest {
    private static final List<String> MAIN_SOURCES = List.of(
            "Vec2.java", "Circle2D.java", "ConvexHull2D.java", "BeltPath2D.java", "OrderedBeltSolver.java",
            "package-info.java"
    );

    @Test
    void geometrySourcesUseNoJava21OnlyApisOrGameEngineImports() throws Exception {
        Path dir = geometrySourceDir();
        Pattern forbiddenApi = Pattern.compile(
                "\\bgetFirst\\s*\\(|\\bgetLast\\s*\\(|Math\\s*\\.\\s*clamp\\s*\\(|\\.reversed\\s*\\(|\\bSequenced(Collection|Map|Set)\\b");
        Pattern forbiddenImport = Pattern.compile(
                "\\bimport\\s+(net\\.minecraft|com\\.jme3|org\\.joml|net\\.neoforged|net\\.minecraftforge)\\b");
        for (String name : MAIN_SOURCES) {
            String code = javaCodeOnly(Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
            var api = forbiddenApi.matcher(code);
            boolean foundApi = api.find();
            assertFalse(foundApi, foundApi ? name + " still references a Java 21-only API: " + api.group() : name);
            assertFalse(forbiddenImport.matcher(code).find(), name + " must stay free of Minecraft/JME/JOML imports");
        }
    }

    @Test
    void clampCallSitesUseMinMaxReplacementWithJdk21NaNAndNegativeZeroSemantics() throws Exception {
        String code = javaCodeOnly(Files.readString(geometrySourceDir().resolve("BeltPath2D.java"), StandardCharsets.UTF_8));

        assertEquals(1, occurrences(code, "Math.min(length, Math.max(along, 0))"),
                "limitSag 的 along 夹取必须为 Math.min(max, Math.max(value, min))");
        assertEquals(1, occurrences(code, "Math.min(length * to, Math.max(along, length * from))"),
                "clearsDisk 的 along 区间夹取必须为 Math.min(max, Math.max(value, min))");
        assertEquals(1, occurrences(code, "Math.min(to, Math.max(0.5, from))"),
                "clearsDisk 的曲线峰值位置夹取必须为 Math.min(max, Math.max(value, min))");
        assertEquals(1, occurrences(code,
                        "Math.min(1, Math.max(point.sub(segment.start()).dot(segment.direction()) / segment.baseLength(), 0))"),
                "sagDistanceAt 的参数还原夹取必须为 Math.min(max, Math.max(value, min))");
        assertFalse(code.contains("Math.clamp("), "源码代码中不得残留 Java 21 Math.clamp");

        // 这四个替换都是 Math.min(max, Math.max(value, min)) 形状：锁定所依赖的 JDK 数学语义。
        // value = -0.0、min = 0.0 时 Math.max 返回 +0.0（保留 -0.0 的三元式会破坏该契约）。
        assertEquals(Double.doubleToRawLongBits(0.0),
                Double.doubleToRawLongBits(Math.min(1.0, Math.max(-0.0, 0.0))),
                "替换形式必须把 -0.0 归一为 +0.0");
        assertTrue(Double.isNaN(Math.min(1.0, Math.max(Double.NaN, 0.0))), "替换形式必须让 NaN 继续传播");
        assertTrue(Double.isNaN(Math.min(0.0, Math.max(Double.NaN, 0.0))), "NaN 不能在夹取中被替换成边界值");
        assertEquals(Double.doubleToRawLongBits(0.0),
                Double.doubleToRawLongBits(Math.min(0.25, Math.max(-0.0, 0.0))));
    }

    @Test
    void sequencedCollectionCallSitesUseJava17IndexAccess() throws Exception {
        String code = javaCodeOnly(Files.readString(geometrySourceDir().resolve("BeltPath2D.java"), StandardCharsets.UTF_8));
        assertEquals(1, occurrences(code, "outerIndex, outerIndex, arcs.get(0)"),
                "buildContainedTwo 的 arcs.getFirst() 应替换为 arcs.get(0)");
        assertEquals(1, occurrences(code, "starts.get(0).pointIndex() != 0"),
                "buildSegments 的 starts.getFirst() 应替换为 starts.get(0)");
        assertEquals(1, occurrences(code, "points.get(0).distance(points.get(points.size() - 1)) <= EPS"),
                "buildSegments 的首尾点比较应使用 get(0)/get(size() - 1)");
        assertEquals(1, occurrences(code, "samples.get(samples.size() - 1).sub(wheel.center())"),
                "wheelContact 的 samples.getLast() 应替换为 samples.get(size() - 1)");
        assertEquals(1, occurrences(code, "samples.get(0).sub(wheel.center()).angle()"),
                "wheelContact 的 samples.getFirst() 应替换为 samples.get(0)");
        assertFalse(Pattern.compile("\\bgetFirst\\s*\\(|\\bgetLast\\s*\\(").matcher(code).find());
    }

    @Test
    void solverStaysPackagePrivateFinalAndPathStaysPublicFinal() throws Exception {
        assertEquals("cn.solarmoon.spark_core.physics.geometry", OrderedBeltSolver.class.getPackageName());
        assertFalse(Modifier.isPublic(OrderedBeltSolver.class.getModifiers()), "OrderedBeltSolver 必须保持包私有");
        assertTrue(Modifier.isFinal(OrderedBeltSolver.class.getModifiers()), "OrderedBeltSolver 必须是 final");
        Method solve = OrderedBeltSolver.class.getDeclaredMethod("solve", List.class, double.class, int.class);
        assertTrue(Modifier.isStatic(solve.getModifiers()));
        assertFalse(Modifier.isPublic(solve.getModifiers()), "solve 入口必须保持包级访问");
        assertFalse(Modifier.isProtected(solve.getModifiers()));
        assertTrue(Modifier.isPublic(BeltPath2D.class.getModifiers()));
        assertTrue(Modifier.isFinal(BeltPath2D.class.getModifiers()));
        assertTrue(Modifier.isPublic(BeltPath2D.SagBuffer.class.getModifiers()));
        assertTrue(Modifier.isFinal(BeltPath2D.SagBuffer.class.getModifiers()));
    }

    @Test
    void nonFiniteSagInputsAreSanitizedWithoutThrowingOrProducingNonFiniteBounds() {
        List<Circle2D> wheels = List.of(new Circle2D(0, 0, .4), new Circle2D(3, 0, .4));
        BeltPath2D base = BeltPath2D.build(wheels, 1e-9, false);
        BeltPath2D.Segment upperStraight = base.segments().stream()
                .filter(span -> span.isStraight() && span.start().y() > 0).findFirst().orElseThrow();
        BeltPath2D.Segment arc = base.segments().stream()
                .filter(span -> !span.isStraight()).findFirst().orElseThrow();
        Vec2 down = new Vec2(0, -1);

        for (double height : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.12, 0.0, -0.0}) {
            assertEquals(0.0, base.limitSag(upperStraight, down, height), 0.0, "non-positive/non-finite height");
            assertEquals(Double.doubleToRawLongBits(0.0),
                    Double.doubleToRawLongBits(base.limitSag(upperStraight, down, height)));
        }
        for (Vec2 direction : List.of(new Vec2(Double.NaN, 0), new Vec2(0, Double.NaN),
                new Vec2(Double.POSITIVE_INFINITY, 0), Vec2.ZERO, new Vec2(1e-7, 0))) {
            assertEquals(0.0, base.limitSag(upperStraight, direction, .12), 0.0,
                    "NaN/infinite/too-short direction must collapse sag to zero");
        }
        assertEquals(0.0, base.limitSag(arc, down, .12), 0.0, "arc segments never accept sag");

        // NaN 段坐标：Math.max/min 夹取的 NaN 不被替换成边界，清盘检测保守失败，最终上界为 0 而非 NaN。
        BeltPath2D.Segment nanSegment = new BeltPath2D.Segment(
                new Vec2(Double.NaN, 0), new Vec2(Double.NaN, 0), new Vec2(Double.NaN, Double.NaN),
                0, 1, 0, 0, null, 0, 1);
        double limited = base.limitSag(nanSegment, new Vec2(0, 1), .12);
        assertEquals(Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(limited), "NaN segment must yield +0.0");

        double[] nonFiniteHeights = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.25};
        assertSame(base, base.withSag(down, nonFiniteHeights, new BeltPath2D.SagBuffer()));
        for (double height : nonFiniteHeights) {
            assertEquals(Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(height));
        }

        double[] nanGravityHeights = {0, 0, 0, .12};
        assertSame(base, base.withSag(new Vec2(Double.NaN, Double.NaN), nanGravityHeights, new BeltPath2D.SagBuffer()));
        for (double height : nanGravityHeights) {
            assertEquals(Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(height));
        }

        assertEquals(0.0, BeltPath2D.freeSagHeight(1.0, Double.NaN), 0.0);
        assertEquals(0.0, BeltPath2D.freeSagHeight(1.0, 0.0), 0.0);
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    /**
     * 定位主源码目录：优先从测试工作目录（Gradle 为项目根目录）向上查找，失败时用类文件输出位置反推，
     * 这样在 IDE 或不同子目录启动测试时仍能检查真实源码。
     */
    private static Path geometrySourceDir() throws IOException {
        String relative = "src/main/java/cn/solarmoon/spark_core/physics/geometry";
        Path userDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        Path found = findSourceDir(userDir, relative);
        if (found != null) {
            return found;
        }
        try {
            Path classes = Path.of(BeltPath2D.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            found = findSourceDir(classes.toAbsolutePath(), relative);
        } catch (URISyntaxException | RuntimeException e) {
            throw new IOException("cannot locate compiled classes to derive the geometry source directory", e);
        }
        if (found == null) {
            throw new IOException("cannot locate " + relative + " from " + userDir);
        }
        return found;
    }

    private static Path findSourceDir(Path start, String relative) {
        Path dir = start;
        for (int depth = 0; depth < 12 && dir != null; depth++) {
            Path candidate = dir.resolve(relative);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        return null;
    }

    /** 去掉注释与字符串/字符字面量内容，只保留可执行代码，避免 Javadoc 中提到的 API 名称误报。 */
    private static String javaCodeOnly(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                char quote = c;
                out.append(quote).append(quote);
                i++;
                while (i < n) {
                    char d = source.charAt(i);
                    if (d == '\\') {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (d == quote) {
                        break;
                    }
                }
                continue;
            }
            if (source.startsWith("//", i)) {
                int end = source.indexOf('\n', i);
                i = end < 0 ? n : end;
                continue;
            }
            if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new AssertionError("unterminated block comment");
                }
                i = end + 2;
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
