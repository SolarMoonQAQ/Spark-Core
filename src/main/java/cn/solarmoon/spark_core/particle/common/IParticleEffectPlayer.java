package cn.solarmoon.spark_core.particle.common;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.util.Map;
import java.util.UUID;

/**
 * 粒子效果播放器接口（双端共享）。
 * 参考 ISpreadingSoundPlayer 的工厂模式。
 * 方法在 common 包中双端可用，当前仅客户端实际实现。
 * <p>
 * 所有 playEffect 方法返回效果实例的 UUID，可用于后续 {@link #stopEmitting} 或
 * {@link #destroyEmitter}。
 */
public interface IParticleEffectPlayer {

    /**
     * 在指定位置触发粒子效果，无旋转和缩放。
     *
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    Vec3 position);

    /**
     * 在指定位置触发粒子效果，带旋转（四元数）。
     *
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    Vec3 position, Quaternionf rotation);

    /**
     * 在指定位置触发粒子效果，带旋转和非均匀缩放。
     *
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    Vec3 position, Quaternionf rotation, Vec3 scale);

    /**
     * 在指定位置触发粒子效果，带旋转、缩放与初始 MoLang 变量。
     * <p>
     * 初始变量在建表后、首个 tick 求值前写入实例私有变量空间；变量对实例的所有存活粒子共享，
     * 之后可通过 {@link ParticleEmitterInstance#setVariable} 实时更新。
     *
     * @param variables 初始变量表，裸变量名到有限数值；null 按空表处理，客户端会复制
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    Vec3 position, Quaternionf rotation, Vec3 scale,
                    Map<String, ? extends Number> variables);

    /**
     * 触发持久粒子效果并绑定到定位器锚点。
     * 发射器每 tick 从 anchor 轮询 locatorName 的实时位姿以跟随移动。
     *
     * @param level       维度
     * @param effectId    粒子效果标识符
     * @param anchor      定位器锚点（位姿轮询源）
     * @param locatorName 定位器名称（如 "muzzle"）
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    IParticleAnchor anchor, String locatorName);

    /**
     * 触发持久粒子效果并绑定到定位器锚点，同时设置初始 MoLang 变量。
     *
     * @param variables 初始变量表，裸变量名到有限数值；null 按空表处理
     * @return 效果实例 UUID，可用于停止
     */
    UUID playEffect(Level level, ResourceLocation effectId,
                    IParticleAnchor anchor, String locatorName,
                    Map<String, ? extends Number> variables);

    /**
     * 停止出生新粒子（双端可用），在场粒子按各自寿命走完。
     * 服务的对象是发射器的"发射行为"，不动实例本身。
     *
     * @param level            维度
     * @param effectInstanceId 效果实例 UUID
     */
    void stopEmitting(Level level, UUID effectInstanceId);

    /**
     * 立即销毁发射器实例（双端可用），在场粒子一并消失。
     * 服务的对象是发射器实例本身，用于要立刻清场的场合。
     *
     * @param level            维度
     * @param effectInstanceId 效果实例 UUID
     */
    void destroyEmitter(Level level, UUID effectInstanceId);

    /**
     * 动态修改指定发射器实例的运行时贴图。
     * 在发射器存活期间可多次调用切换贴图。
     * 服务端当前为无操作实现。
     *
     * @param level            维度
     * @param effectInstanceId 效果实例 UUID
     * @param texture          新的贴图路径
     */
    void setTexture(Level level, UUID effectInstanceId, ResourceLocation texture);
}
