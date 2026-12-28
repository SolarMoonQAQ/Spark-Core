package cn.solarmoon.spark_core.api;

import cn.solarmoon.spark_core.sound.ClientSpreadingSoundPlayer;
import cn.solarmoon.spark_core.sound.ISoundSpreader;
import cn.solarmoon.spark_core.sound.ISpreadingSoundPlayer;
import cn.solarmoon.spark_core.sound.ServerSpreadingSoundPlayer;
import com.mojang.blaze3d.audio.SoundBuffer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

public class SpreadingSoundHelper {

    public static final ISpreadingSoundPlayer INSTANCE = init();

    private static ISpreadingSoundPlayer init() {
        //利用工厂方法隔离客户端和服务端的实现
        Supplier<ISpreadingSoundPlayer> spreadingSoundManager;
        if (FMLEnvironment.dist.isClient()) {
            spreadingSoundManager = ClientSpreadingSoundPlayer::new;
        } else {
            spreadingSoundManager = ServerSpreadingSoundPlayer::new;
        }
        return spreadingSoundManager.get();
    }

    /**
     * 通过网络包播放声音，不应被手动调用
     */
    public static void playSpreadingSoundFromPacket(Level level, UUID uuid, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop){
        INSTANCE.playSpreadingSoundFromPacket(level, uuid, soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop);
    }

    /** 网络包指定发声时的音速（格/秒）。 */
    public static void playSpreadingSoundFromPacket(Level level, UUID uuid, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop, float soundSpeed) {
        INSTANCE.playSpreadingSoundFromPacket(level, uuid, soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop, soundSpeed);
    }

    /**
     * 播放带音速延迟和多普勒效果的扩散音效，适用于定点播放的声音，双端可用
     *
     * @param level      播放声音的维度
     * @param soundEvent 音效事件，包含音效注册名
     * @param soundType  声音类型，方块，环境等
     * @param position   声音位置
     * @param speed      声音发出时的速度
     * @param pitch      声音的音高
     * @param volume     声音的音量
     * @param fadeIn     声音的淡入时间
     * @param fadeOut    声音的淡出时间
     * @param loop       是否循环播放
     * @return UUID 用于标识该声音的唯一ID
     */
    public static UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop) {
        return INSTANCE.playSpreadingSound(level, soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop);
    }

    /** 双端定点播放。末尾参数为当地音速（格/秒），无效值按默认音速处理。 */
    public static UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, int fadeIn, int fadeOut, boolean loop, float soundSpeed) {
        return INSTANCE.playSpreadingSound(level, soundEvent, soundType, position, speed, pitch, volume, fadeIn, fadeOut, loop, soundSpeed);
    }

    /**
     * 播放带音速延迟和多普勒效果的扩散音效，适用于定点播放的声音，双端可用
     *
     * @param level      播放声音的维度
     * @param soundEvent 音效事件，包含音效注册名
     * @param soundType  声音类型，方块，环境等
     * @param position   声音位置
     * @param speed      声音发出时的速度
     * @param pitch      声音的音高
     * @param volume     声音的音量
     * @return UUID 用于标识该声音的唯一ID
     */
    public static UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume) {
        return INSTANCE.playSpreadingSound(level, soundEvent, soundType, position, speed, pitch, volume, 0, 0, false);
    }

    /** 播放一次定点音效。速度向量描述声源运动，末尾标量为当地音速（格/秒）。 */
    public static UUID playSpreadingSound(Level level, SoundEvent soundEvent, SoundSource soundType, Vec3 position, Vec3 speed, float pitch, float volume, float soundSpeed) {
        return playSpreadingSound(level, soundEvent, soundType, position, speed, pitch, volume, 0, 0, false, soundSpeed);
    }

    /**
     * 播放带音速延迟和多普勒效果的扩散音效，适用于持续播放且移动的声音，仅在客户端调用时有效
     *
     * @param soundEvent    声音事件，随用随建时可用于分辨来自同一源的不同声音
     * @param soundType     声音类型，方块，环境等
     * @param soundSpreader 声源，音效会通过接口提供的方法更新其位置
     * @param fadeIn        声音的淡入时间
     * @param fadeOut       声音的淡出时间
     * @return UUID 用于标识该声音的唯一ID
     */
    @Nullable
    public static UUID playSpreadingSound(SoundEvent soundEvent, SoundSource soundType, ISoundSpreader soundSpreader, int fadeIn, int fadeOut, boolean loop) {
        Level level = soundSpreader.getLevel();
        return level.isClientSide() ? INSTANCE.playSpreadingSound(level, soundEvent, soundType, soundSpreader, fadeIn, fadeOut, loop) : null;
    }

    /**
     * 播放带音速延迟和多普勒效果的扩散音效，适用于持续播放且移动的声音，仅在客户端调用时有效
     *
     * @param soundEvent    声音事件，随用随建时可用于分辨来自同一源的不同声音
     * @param soundType     声音类型，方块，环境等
     * @param soundSpreader 声源，音效会通过接口提供的方法更新其位置
     * @return UUID 用于标识该声音的唯一ID
     */
    @Nullable
    public static UUID playSpreadingSound(SoundEvent soundEvent, SoundSource soundType, ISoundSpreader soundSpreader) {
        return playSpreadingSound(soundEvent, soundType, soundSpreader, 0, 0, false);
    }

    /**
     * 播放带音速延迟和多普勒效果的扩散音效并将其与现有的音效交叉淡入淡出(CrossFadeIn/Out)，适用引擎等音效会发生变化的音源，仅在客户端调用时有效
     *
     * @param oldSoundSource 旧声源标识（UUID）
     * @param newSoundEvent  新音效事件
     * @param soundType      声音类型
     * @param soundSpreader  动态声源
     * @param fadeIn         淡入时长
     * @param fadeOut        淡出时长
     * @return 新实例的UUID
     */
    @Nullable
    public static UUID transitionSound(UUID oldSoundSource, SoundEvent newSoundEvent, SoundSource soundType,
                                       ISoundSpreader soundSpreader, int fadeIn, int fadeOut, boolean loop) {
        Level level = soundSpreader.getLevel();
        return level.isClientSide() ? INSTANCE.transitionSound(level, oldSoundSource, newSoundEvent, soundType,
                soundSpreader, fadeIn, fadeOut, loop) : null;
    }

    /**
     * 开始淡出指定声源
     */
    public static void fadeSound(Level level, UUID soundSource) {
        INSTANCE.fadeSound(level, soundSource);
    }

    /**
     * 立即停止指定声源
     */
    public static void stopSound(Level level, UUID soundSource) {
        INSTANCE.stopSound(level, soundSource);
    }

    /** 查询当前客户端世界是否已加载指定 FMOD bank，服务端调用返回 false。 */
    public static boolean isFmodBankLoaded(Level level, ResourceLocation bankId) {
        return INSTANCE.isFmodBankLoaded(level, bankId);
    }

    /**
     * 在当前客户端世界的听者原位播放 FMOD 事件，并在启动前设置局部参数。
     * 调用方可以在返回 null 时选择原版音效。服务端调用也返回 null。
     */
    @Nullable
    public static UUID tryPlayFmodSound(Level level, ResourceLocation bankId, String eventPath,
                                       SoundSource category, Map<String, Float> initialParams) {
        return INSTANCE.tryPlayFmodSound(level, bankId, eventPath, category, initialParams, null);
    }

    /** 播放绑定到声源的 FMOD 事件。3D 事件跟随声源，车内混音由听者判定维护。 */
    @Nullable
    public static UUID tryPlayFmodSound(ISoundSpreader soundSpreader, ResourceLocation bankId, String eventPath,
                                       SoundSource category, Map<String, Float> initialParams) {
        return INSTANCE.tryPlayFmodSound(soundSpreader.getLevel(), bankId, eventPath, category, initialParams, soundSpreader);
    }

    /**
     * 在世界的定点播放一次性 FMOD 事件，位置与速度只在启动时取一次。
     * 3D 事件按该点的世界坐标衰减；听者移动不需重复提交定点，音频坐标原点迁移时才重写位置。
     * 服务端或实例起不来时返回 null。
     */
    @Nullable
    public static UUID tryPlayFmodSound(Level level, ResourceLocation bankId, String eventPath,
                                       SoundSource category, Map<String, Float> initialParams,
                                       Vec3 position, Vec3 velocity) {
        return INSTANCE.tryPlayFmodSound(level, bankId, eventPath, category, initialParams, position, velocity);
    }

    /** 按 UUID 更新 FMOD 局部参数。服务端或实例不可用时返回 false。 */
    public static boolean setFmodParameter(Level level, @Nullable UUID uuid, String name, float value) {
        return INSTANCE.setFmodParameter(level, uuid, name, value);
    }

    /** 按 Studio 事件的停止过渡淡出，服务端调用返回 false。 */
    public static boolean fadeFmodSound(Level level, @Nullable UUID uuid) {
        return INSTANCE.fadeFmodSound(level, uuid);
    }

    /** 立即停止并释放 FMOD 实例，服务端调用返回 false。 */
    public static boolean stopFmodSound(Level level, @Nullable UUID uuid) {
        return INSTANCE.stopFmodSound(level, uuid);
    }

    public static SoundBuffer getSoundBuffer(ResourceLocation location) {
        return INSTANCE.getSoundBuffer(location);
    }
}
