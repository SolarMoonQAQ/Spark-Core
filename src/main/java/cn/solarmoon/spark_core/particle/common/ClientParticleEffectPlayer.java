package cn.solarmoon.spark_core.particle.common;

import cn.solarmoon.spark_core.SparkCore;
import cn.solarmoon.spark_core.particle.client.ParticleDefinitionLoader;
import cn.solarmoon.spark_core.particle.client.ParticleEmitterManager;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.api.distmarker.Dist;
import org.joml.Quaternionf;

import java.util.Map;
import java.util.UUID;

/**
 * 客户端粒子效果播放器（实际实现）。
 */
@OnlyIn(Dist.CLIENT)
public class ClientParticleEffectPlayer implements IParticleEffectPlayer {

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position) {
        return playEffect(level, effectId, position, new Quaternionf(), new Vec3(1, 1, 1), Map.of());
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation) {
        return playEffect(level, effectId, position, rotation, new Vec3(1, 1, 1), Map.of());
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation, Vec3 scale) {
        return playEffect(level, effectId, position, rotation, scale, Map.of());
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           Vec3 position, Quaternionf rotation, Vec3 scale,
                           Map<String, ? extends Number> variables) {
        ParticleEffectDefinition def = ParticleDefinitionLoader.getInstance().getDefinition(effectId);
        if (def == null) {
            SparkCore.LOGGER.warn("[粒子] 未找到定义: {}，可用定义数: {}",
                    effectId, ParticleDefinitionLoader.getInstance().getAllDefinitions().size());
            return null;
        }

        ParticleEmitterInstance emitter = new ParticleEmitterInstance(def, level);
        applyVariables(emitter, variables);
        emitter.setPosition(position);
        emitter.setRotation(rotation);
        emitter.setScale(scale);
        ParticleEmitterManager.getInstance().add(emitter);
        return emitter.getInstanceId();
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           IParticleAnchor anchor, String locatorName) {
        return playEffect(level, effectId, anchor, locatorName, Map.of());
    }

    @Override
    public UUID playEffect(Level level, ResourceLocation effectId,
                           IParticleAnchor anchor, String locatorName,
                           Map<String, ? extends Number> variables) {
        ParticleEffectDefinition def = ParticleDefinitionLoader.getInstance().getDefinition(effectId);
        if (def == null) {
            SparkCore.LOGGER.warn("[粒子] 未找到定义: {} (锚点模式, locator={})",
                    effectId, locatorName);
            return null;
        }

        ParticleEmitterInstance emitter = new ParticleEmitterInstance(def, level);
        applyVariables(emitter, variables);
        emitter.bindToAnchor(anchor, locatorName);
        // 初始位姿从锚点获取一次
        com.jme3.math.Transform init = anchor.getLocatorTransform(emitter.getInstanceId(), locatorName);
        if (init != null) {
            emitter.setPosition(new Vec3(init.getTranslation().x,
                init.getTranslation().y, init.getTranslation().z));
            // JME Quaternion → JOML Quaternionf
            emitter.setRotation(new org.joml.Quaternionf(
                init.getRotation().getX(), init.getRotation().getY(),
                init.getRotation().getZ(), init.getRotation().getW()));
            emitter.setScale(new Vec3(init.getScale().x,
                init.getScale().y, init.getScale().z));
        }
        ParticleEmitterManager.getInstance().add(emitter);
        return emitter.getInstanceId();
    }

    /** 客户端主线程：把初始变量表写入实例，null 或空表跳过。 */
    private static void applyVariables(ParticleEmitterInstance emitter,
                                       Map<String, ? extends Number> variables) {
        if (variables != null && !variables.isEmpty()) emitter.setVariables(variables);
    }

    @Override
    public void stopEmitting(Level level, UUID effectInstanceId) {
        ParticleEmitterManager.getInstance().stopEmitting(effectInstanceId);
    }

    @Override
    public void destroyEmitter(Level level, UUID effectInstanceId) {
        ParticleEmitterManager.getInstance().destroyEmitter(effectInstanceId);
    }

    @Override
    public void setTexture(Level level, UUID effectInstanceId, ResourceLocation texture) {
        ParticleEmitterManager.getInstance().setTexture(effectInstanceId, texture);
    }
}
