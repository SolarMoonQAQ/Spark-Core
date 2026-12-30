package cn.solarmoon.spark_core.particle.common;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.util.Map;
import java.util.UUID;

/**
 * 服务端粒子效果播放器（stub）。
 * 当前为无操作实现，未来会发送网络包到客户端。
 */
public class ServerParticleEffectPlayer implements IParticleEffectPlayer {

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position) {
        return null;
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation) {
        return null;
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation, Vec3 scale) {
        return null;
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation, Vec3 scale,
                           Map<String, ? extends Number> variables) {
        return null;
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           IParticleAnchor anchor, String locatorName) {
        return null;
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           IParticleAnchor anchor, String locatorName,
                           Map<String, ? extends Number> variables) {
        return null;
    }

    @Override
    public void stopEmitting(Level level, UUID effectInstanceId) {
        // TODO: 发送 ParticleEffectStopEmittingPacket
    }

    @Override
    public void destroyEmitter(Level level, UUID effectInstanceId) {
        // TODO: 发送 ParticleEffectDestroyPacket
    }

    @Override
    public void setTexture(Level level, UUID effectInstanceId, ResourceLocation texture) {
        // 服务端暂不支持动态换贴图，后续可通过网络包同步到客户端
    }
}
