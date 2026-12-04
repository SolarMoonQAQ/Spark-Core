package cn.solarmoon.spark_core.particle.client;

import cn.solarmoon.spark_core.particle.common.ParticleEmitterInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

/**
 * 粒子发射器管理器。管理所有活跃的发射器实例。
 * <p>
 * 线程安全:
 * - add() 使用 ConcurrentLinkedQueue 暂存新发射器
 * - tick() 在主线程消费入队
 * <p>
 * 收尾的两个入口语义不同：{@link #stopEmitting(UUID)} 只断新粒子的出生，
 * 实例留在表中把在场粒子放完；{@link #destroyEmitter(UUID)} 直接把实例摘出表，
 * 在场粒子随之消失。
 */
public class ParticleEmitterManager {

    private static final ParticleEmitterManager INSTANCE = new ParticleEmitterManager();

    private final Map<UUID, ParticleEmitterInstance> emitters = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<ParticleEmitterInstance> pendingAdd = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<UUID> pendingRemove = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<UUID> pendingStopEmitting = new ConcurrentLinkedQueue<>();

    private ParticleEmitterManager() {}

    public static ParticleEmitterManager getInstance() {
        return INSTANCE;
    }

    /**
     * 添加发射器（线程安全）。
     *
     * @return 发射器实例 UUID，可用于后续 {@link #stopEmitting} / {@link #destroyEmitter}
     */
    public UUID add(ParticleEmitterInstance emitter) {
        pendingAdd.offer(emitter);
        return emitter.getInstanceId();
    }

    /**
     * 让发射器停止出生新粒子（线程安全，下一 tick 生效）。
     * 在场粒子继续老化，实例在排空后自行回收。
     */
    public void stopEmitting(UUID instanceId) {
        pendingStopEmitting.offer(instanceId);
    }

    /**
     * 立即销毁发射器（线程安全，下一 tick 生效），在场粒子一并消失。
     */
    public void destroyEmitter(UUID instanceId) {
        pendingRemove.offer(instanceId);
    }

    /**
     * 按 UUID 查找活跃发射器。
     *
     * @return 发射器实例，未找到时返回 null
     */
    @Nullable
    public ParticleEmitterInstance getEmitter(UUID instanceId) {
        return emitters.get(instanceId);
    }

    /**
     * 动态修改指定发射器的运行时贴图。
     * 在发射器存活期间可多次调用切换贴图。
     *
     * @param instanceId 发射器实例 UUID
     * @param texture    新的贴图路径
     */
    public void setTexture(UUID instanceId, ResourceLocation texture) {
        ParticleEmitterInstance emitter = emitters.get(instanceId);
        if (emitter != null) {
            emitter.setTexture(texture);
        }
    }

    /**
     * 获取所有活跃发射器（仅用于渲染）。
     */
    public List<ParticleEmitterInstance> getActiveEmitters() {
        return emitters.values().stream()
                .filter(ParticleEmitterInstance::isActive)
                .collect(Collectors.toList());
    }

    /**
     * 主线程 tick：消费入队/出队，更新所有发射器。
     */
    public void tick(Level level, float tickDt) {
        // 消费待添加
        ParticleEmitterInstance pending;
        while ((pending = pendingAdd.poll()) != null) {
            emitters.put(pending.getInstanceId(), pending);
        }

        // 消费待移除
        UUID removeId;
        while ((removeId = pendingRemove.poll()) != null) {
            emitters.remove(removeId);
        }

        // 消费待停喷（排在添加之后：同一 tick 里起后又立刻停的实例也能被找到）
        UUID stopId;
        while ((stopId = pendingStopEmitting.poll()) != null) {
            ParticleEmitterInstance emitter = emitters.get(stopId);
            if (emitter != null) {
                emitter.stopEmitting();
            }
        }

        // tick 所有发射器
        for (ParticleEmitterInstance emitter : emitters.values()) {
            if (!emitter.isExpired()) {
                emitter.tick(level, tickDt);
            }
        }

        // 移除已过期的发射器
        emitters.values().removeIf(ParticleEmitterInstance::isExpired);
    }

    /**
     * 获取当前发射器数量。
     */
    public int getEmitterCount() {
        return emitters.size();
    }

    /**
     * 清空所有发射器。
     */
    public void clear() {
        emitters.clear();
        pendingAdd.clear();
        pendingRemove.clear();
        pendingStopEmitting.clear();
    }
}
