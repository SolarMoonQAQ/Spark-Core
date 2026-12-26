package cn.solarmoon.spark_core.sound;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * 声源点，封装单个声音发出点的所有相关信息
 */
public class SoundSourcePoint {
    public static final float DEFAULT_SOUND_SPEED = 100f;
    private final float soundSpeed;
    private final Vec3 position;
    private final Vec3 speed;
    private final float pitch;
    private final float volume;
    private float spreadDistance;

    public SoundSourcePoint(Vec3 position, Vec3 speed, float pitch, float volume) {
        this(position, speed, pitch, volume, DEFAULT_SOUND_SPEED);
    }

    /** 声源运动速度和介质音速都在发射时冻结，单位为格每秒。 */
    public SoundSourcePoint(Vec3 position, Vec3 speed, float pitch, float volume, float soundSpeed) {
        this.soundSpeed = soundSpeed > 0 && Float.isFinite(soundSpeed) ? soundSpeed : DEFAULT_SOUND_SPEED;
        this.position = position;
        this.speed = speed;
        this.pitch = pitch;
        this.volume = volume;
        this.spreadDistance = 0F;
    }

    // Getter方法
    public Vec3 getPosition() { return position; }
    public Vec3 getSpeed() { return speed; }
    public float getSoundSpeed() { return soundSpeed; }

    /** 客户端在动态声源当前位置采样本次发射的属性。 */
    static SoundSourcePoint capture(ISoundSpreader source, UUID id) {
        return new SoundSourcePoint(source.getPosition(id), source.getSpeed(id), source.getPitch(id),
                source.getVolume(id), source.getSoundSpeed(id));
    }

    /** 客户端推进一个游戏 tick。 */
    public void tick() {
        spreadDistance += soundSpeed * 0.05f;
    }

    /** 交叉淡化的两个实例分别推进各自的传播距离。 */
    public SoundSourcePoint copy() {
        var copy = new SoundSourcePoint(position, speed, pitch, volume, soundSpeed);
        copy.spreadDistance = spreadDistance;
        return copy;
    }

    /** 按抵达波面的音速计算音高倍率，径向相对速度在接近时为正。 */
    public float dopplerFactor(float approachingSpeed) {
        return 1.0f + approachingSpeed / soundSpeed;
    }
    public float getPitch() { return pitch; }
    public float getVolume() { return volume; }
    public float getSpreadDistance() { return spreadDistance; }

    // Setter方法
    public void setSpreadDistance(float spreadDistance) { this.spreadDistance = spreadDistance; }

    /**
     * 计算该声音点与收听者的距离平方
     */
    public double distanceToSqr(Vec3 listenerPos) {
        return position.distanceToSqr(listenerPos);
    }

    /**
     * 检查声音是否已传播到收听者位置
     */
    public boolean hasReachedListener(Vec3 listenerPos) {
        return distanceToSqr(listenerPos) <= spreadDistance * spreadDistance;
    }

    @Override
    public String toString() {
        return String.format("SoundSourcePoint{pos=%s, dist=%.2f, pitch=%.2f, vol=%.2f}",
                position, spreadDistance, pitch, volume);
    }
}
