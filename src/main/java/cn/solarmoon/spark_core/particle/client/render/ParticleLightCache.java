package cn.solarmoon.spark_core.particle.client.render;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;

import java.util.function.ToIntFunction;

/** 渲染线程独占。同一批次内所有发射器共享方块光照，缓存仅保存坐标和打包光照。 */
final class ParticleLightCache {
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private final Long2IntOpenHashMap values = new Long2IntOpenHashMap(256);

    ParticleLightCache() {
        values.defaultReturnValue(-1); // 0 是有效的全暗光照
    }

    int sample(float x, float y, float z, ToIntFunction<BlockPos> lookup) {
        long key = pos.set(x, y, z).asLong();
        int light = values.get(key);
        if (light == -1) {
            light = lookup.applyAsInt(pos);
            values.put(key, light);
        }
        return light;
    }

    void clear() {
        values.clear();
    }
}
