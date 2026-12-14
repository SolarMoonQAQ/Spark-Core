package cn.solarmoon.spark_core.particle.client.render;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ParticleLightCacheTest {
    private final ParticleLightCache cache = new ParticleLightCache();

    @Test void floorsWorldCoordinatesAndCachesDarkness() {
        assertEquals(0, cache.sample(-0.01f, 68.99f, -1, pos -> {
            assertEquals(new BlockPos(-1, 68, -1), pos);
            return 0;
        }));
        assertEquals(0, cache.sample(-1, 68, -0.01f, pos -> fail("重复取光")));
    }

    @Test void distinguishesNeighboringBlocksAndRetainsOrigin() {
        assertEquals(0xF00010, cache.sample(0, 0, 0, pos -> 0xF00010));
        assertEquals(1, cache.sample(1, 0, 0, pos -> 1));
        assertEquals(2, cache.sample(0, 1, 0, pos -> 2));
        assertEquals(3, cache.sample(0, 0, 1, pos -> 3));
        assertEquals(0xF00010, cache.sample(0.9f, 0, 0, pos -> fail("原点缓存被覆盖")));
    }

    @Test void samplesAgainForEachRenderPass() {
        assertEquals(0xF00000, cache.sample(12, 70, 2, pos -> 0xF00000));
        cache.clear();
        assertEquals(0, cache.sample(12, 70, 2, pos -> 0));
    }
}
