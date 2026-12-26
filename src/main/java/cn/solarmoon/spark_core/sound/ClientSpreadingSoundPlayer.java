package cn.solarmoon.spark_core.sound;

import cn.solarmoon.spark_core.client.sound.FModSoundPlayer;
import cn.solarmoon.spark_core.mixin_interface.ISoundManagerMixin;
import com.mojang.blaze3d.audio.SoundBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@OnlyIn(Dist.CLIENT)
public class ClientSpreadingSoundPlayer implements ISpreadingSoundPlayer {
    // 集成服务端也从客户端进程进入。定点播放和生命周期控制都按逻辑端分派。
    private final ServerSpreadingSoundPlayer server = new ServerSpreadingSoundPlayer();

    public static final RandomSource RANDOM = RandomSource.create();

    private static final ConcurrentHashMap<UUID, SpreadingSoundInstance> activeInstances = new ConcurrentHashMap<>();

    /** 返回听者的世界速度，单位为方块/秒。乘客随载具移动时由根载具提供速度。 */
    public static Vec3 getListenerVelocity(@Nullable Entity cameraEntity) {
        if (cameraEntity == null) return Vec3.ZERO;
        return cameraEntity.getRootVehicle().getDeltaMovement().scale(20);
    }

    public static void playSpreadingSound(SpreadingSoundInstance soundInstance) {
        ISoundManagerMixin soundManager = (ISoundManagerMixin) Minecraft.getInstance().getSoundManager();
        soundManager.spark_core$playSpreading(soundInstance);
        activeInstances.put(soundInstance.getUUID(), soundInstance);
    }

    @Override
    public void playSpreadingSoundFromPacket(Level level, UUID uuid, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop, float soundSpeed) {
        var sound = new SpreadingSoundInstance(soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop, soundSpeed);
        sound.setUUID(uuid);
        playSpreadingSound(sound);
    }

    @Override
    public UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop, float soundSpeed) {
        if (level instanceof net.minecraft.server.level.ServerLevel) {
            return server.playSpreadingSound(level, soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop, soundSpeed);
        }
        var sound = new SpreadingSoundInstance(soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop, soundSpeed);
        playSpreadingSound(sound);
        return sound.getUUID();
    }

    public @Nullable UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, ISoundSpreader ISoundSpreader, int fadeIn, int fadeOut, boolean loop) {
        if (!isCurrentClientLevel(level)) return null;
        var sound = new SpreadingSoundInstance(soundEvent, soundType, ISoundSpreader, fadeIn, fadeOut, loop);
        playSpreadingSound(sound);
        return sound.getUUID();
    }

    /**
     * 执行音效接力过渡
     * @param oldSoundSource 声源标识（UUID）
     * @param newSoundEvent 新音效事件
     * @param soundType 声音类型
     * @param soundSpreader 动态声源（可为null）
     * @param fadeIn 淡入时长
     * @param fadeOut 淡出时长
     * @param loop 是否循环
     * @return 新实例的UUID
     */
    public @Nullable UUID transitionSound(Level level, UUID oldSoundSource, SoundEvent newSoundEvent, SoundSource soundType,
                                ISoundSpreader soundSpreader, int fadeIn, int fadeOut, boolean loop) {
        if (!isCurrentClientLevel(level)) return null;
        SpreadingSoundInstance oldInstance = activeInstances.get(oldSoundSource);

        // 创建新实例
        SpreadingSoundInstance newInstance = new SpreadingSoundInstance(newSoundEvent, soundType, soundSpreader, fadeIn, fadeOut, loop);

        // 如果存在旧实例，复制声源点并开始淡出
        if (oldInstance != null) {
            // 旧实例没有可用波面时，不覆盖新实例构造时创建的初始波面，避免新实例无法启动播放。
            if (!oldInstance.soundPoints.isEmpty()) {
                newInstance.copySoundPointsFrom(oldInstance);
            }
            oldInstance.startFadeOut();
        }

        // 新实例播放
        ClientSpreadingSoundPlayer.playSpreadingSound(newInstance);
        return newInstance.getUUID();
    }

    @Override
    public void fadeSound(Level level, UUID soundSource) {
        if (level instanceof net.minecraft.server.level.ServerLevel) server.fadeSound(level, soundSource);
        else fadeSound(soundSource);
    }

    @Override
    public void stopSound(Level level, UUID soundSource) {
        if (level instanceof net.minecraft.server.level.ServerLevel) server.stopSound(level, soundSource);
        else stopSound(soundSource);
    }

    /** {@inheritDoc} */
    @Override
    public boolean isFmodBankLoaded(Level level, ResourceLocation bankId) {
        return isCurrentClientLevel(level) && FModSoundPlayer.isBankLoaded(bankId);
    }

    /** {@inheritDoc} */
    @Override
    public @Nullable UUID tryPlayFmodSound(Level level, ResourceLocation bankId, String eventPath,
                                          SoundSource category, Map<String, Float> initialParams,
                                          @Nullable ISoundSpreader soundSpreader) {
        return isCurrentClientLevel(level)
                ? FModSoundPlayer.tryPlay(bankId, eventPath, initialParams, category, soundSpreader) : null;
    }

    /** {@inheritDoc} */
    @Override
    public @Nullable UUID tryPlayFmodSound(Level level, ResourceLocation bankId, String eventPath,
                                          SoundSource category, Map<String, Float> initialParams,
                                          Vec3 position, Vec3 velocity) {
        return isCurrentClientLevel(level)
                ? FModSoundPlayer.tryPlay(bankId, eventPath, initialParams, category, position, velocity) : null;
    }

    /** {@inheritDoc} */
    @Override
    public boolean setFmodParameter(Level level, @Nullable UUID uuid, String name, float value) {
        return uuid != null && isCurrentClientLevel(level) && FModSoundPlayer.setParameter(uuid, name, value);
    }

    /** {@inheritDoc} */
    @Override
    public boolean fadeFmodSound(Level level, @Nullable UUID uuid) {
        return uuid != null && isCurrentClientLevel(level) && FModSoundPlayer.fadeOut(uuid);
    }

    /** {@inheritDoc} */
    @Override
    public boolean stopFmodSound(Level level, @Nullable UUID uuid) {
        return uuid != null && isCurrentClientLevel(level) && FModSoundPlayer.stop(uuid);
    }

    /** FMOD 属于当前客户端世界。物理客户端里的集成服务端也会走到此分派入口。 */
    private static boolean isCurrentClientLevel(Level level) {
        // 先检查逻辑侧，集成服务端线程不会访问客户端世界。
        return level.isClientSide() && Minecraft.getInstance().level == level;
    }

    @Override
    public @Nullable SoundBuffer getSoundBuffer(ResourceLocation location) {
        ISoundManagerMixin soundManager = (ISoundManagerMixin) Minecraft.getInstance().getSoundManager();
        WeighedSoundEvents weighedSoundEvents = ((SoundManager)soundManager).getSoundEvent(location);
        if (weighedSoundEvents == null) {
            return null;
        }else {
            Sound sound = weighedSoundEvents.getSound(RANDOM);
            return soundManager.spark_core$getSoundBuffer(sound.getPath());
        }
    }

    /**
     * 移除已停止的实例
     * <p>
     * 清理条件：实例已停止（stop()已调用），且满足以下任一条件：
     * <ul>
     *   <li>实例已不再生成新波面（shouldGenerateNewPoints == false），通常是淡出流程</li>
     *   <li>实例为静态声源（ISoundSpreader == null），波面耗尽后自动停止</li>
     * </ul>
     * 此条件排除仍处于活跃状态但尚未进入淡出流程的动态声源实例。
     */
    public static void cleanupStoppedInstances() {
        activeInstances.entrySet().removeIf(entry -> {
            SpreadingSoundInstance instance = entry.getValue();
            return instance.isStopped() &&
                    (!instance.shouldGenerateNewPoints() || instance.ISoundSpreader == null);
        });
    }

    /**
     * 开始淡出指定声源
     */
    public static void fadeSound(UUID soundSource) {
        SpreadingSoundInstance instance = activeInstances.get(soundSource);
        if (instance != null) {
            instance.startFadeOut();
        }
        activeInstances.remove(soundSource);
    }

    /**
     * 停止指定声源的播放
     */
    public static void stopSound(UUID soundSource) {
        SpreadingSoundInstance instance = activeInstances.get(soundSource);
        if (instance != null) {
            instance.stopImmediately();
        }
        activeInstances.remove(soundSource);
    }

    /**
     * 获取当前活跃实例
     */
    public static SpreadingSoundInstance getActiveInstance(UUID soundSource) {
        return activeInstances.get(soundSource);
    }
}
