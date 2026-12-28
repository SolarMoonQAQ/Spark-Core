package cn.solarmoon.spark_core.molang;

import cn.solarmoon.spark_core.animation.IAnimatable;
import cn.solarmoon.spark_core.js.molang.JSMolangValueKt;
import cn.solarmoon.spark_core.molang.runtime.binding.StringQueryBinding;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

public class MolangContextRegistryTest {
    public static class First extends SparkMolangContext<IAnimatable<?>> {
        @StringQueryBinding("label")
        public String label() { return "first"; }
    }

    public static class Second extends SparkMolangContext<IAnimatable<?>> {
        @StringQueryBinding("label")
        public String label() { return "second"; }
    }

    @Test
    void numericClassificationKeepsReadingCurrentTime() {
        var first = new First();
        var second = new First();
        first.prepareEvaluation(0.5f);
        second.prepareEvaluation(2.5f);
        assertEquals(-2.5, JSMolangValueKt.evalAsDouble("-2.5", first));
        String text = "query.anim_time + 1";
        assertEquals(1.5, JSMolangValueKt.evalAsDouble(text, first));
        assertEquals(3.5, JSMolangValueKt.evalAsDouble(text, second));
        assertSame(MolangContextRegistry.compile(text, first), MolangContextRegistry.compile(text, second));
    }

    @Test
    void stringBindingsResolveAgainstTheirContextClass() {
        var first = new First();
        var second = new Second();
        var expression = MolangContextRegistry.compileString("query.label", first);
        assertEquals("first", expression.evaluate(first));
        assertEquals("second", MolangContextRegistry.compileString("query.label", second).evaluate(second));
        assertSame(expression, MolangContextRegistry.compileString("query.label", new First()));
    }
}
