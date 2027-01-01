package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.SparkCore
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3dc
import org.joml.Quaterniondc
import org.joml.Vector3d
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 每维度一个交接队列。Bullet 累加接触冲量，外部引擎按实际步长领取互不重叠的时间片。
 * @param contactScale 本物理世界启动时读取的接触倍率，范围 0..1
 */
internal class PlatformReactions(val contactScale: Double = 1.0) {
    /** 世界线冲量（N·s）、绕平台枢轴的角冲量（N·m·s）和本次分配的时长（秒）。 */
    class Impulse(val frame: PlatformFrame, val linear: Vec3, val angular: Vec3, val seconds: Double) {
        /**
         * 平台引擎线程用实际质量与局部惯量限制单向运动学代理产生的过大冲击。两项使用同一倍率。
         * @param mass 以平台引擎质量单位计的船体质量
         * @param inverseInertia 局部逆惯量张量，采用与 mass 相同的质量单位，长度单位为米
         * @param rotation 当前平台的局部到世界旋转
         * @param kgPerUnit 每个平台质量单位对应的千克数，使用千克时为 1
         * @param contactScale 接触冲量倍率，范围 0..1，在线加速度与角加速度限幅前生效
         * @return 从 Bullet 冲量到平台冲量的倍率，含单位换算和限幅，质量或惯量异常时为 0
         */
        fun scale(
            mass: Double, inverseInertia: Matrix3dc, rotation: Quaterniondc,
            kgPerUnit: Double = 1.0, contactScale: Double = 1.0
        ): Double {
            if (contactScale !in 0.0..1.0 || contactScale == 0.0) return 0.0
            if (mass <= 0.0 || !mass.isFinite() || !inverseInertia.isFinite || !rotation.isFinite) return 0.0
            val local = rotation.transformInverse(angular.vector())
            val spin = inverseInertia.transform(local, Vector3d()).length()
            if (!spin.isFinite()) return 0.0
            // 取含单位换算的接触倍率、30 m/s² 线加速度上限、8 rad/s² 角加速度上限允许的最小倍率。
            return 1.0 / maxOf(kgPerUnit / contactScale, linear.length() / mass / (30.0 * seconds), spin / (8.0 * seconds))
        }
    }

    private class Batch(val items: List<Impulse>, val remaining: Double)
    private val pending = AtomicReference<List<Batch>>(emptyList())
    private val round = HashMap<String, Impulse>()
    private val overflow = AtomicBoolean()

    /** 主线程在采样窗口切换暂停状态，进入暂停时撤销未消费的冲量。物理线程在本轮只读。 */
    var paused = false
        set(value) {
            if (value && !field) clear()
            field = value
        }

    /** 主线程或平台引擎线程隔离本次注册或单个目标回写的错误。 */
    fun applySafely(action: () -> Unit) {
        try {
            action()
        } catch (error: LinkageError) {
            MovingPlatforms.warn("反馈 API 链接", error.message, error)
        } catch (error: Exception) {
            MovingPlatforms.warn("反作用力操作", error.message, error)
        }
    }

    /**
     * 物理线程按维度内的平台 ID 累加全部节、全部子步的冲量。
     * @param frame 本轮平台目标样本
     * @param arm 求解接触点相对本子步枢轴的世界力臂，单位为格
     * @param impulse 平台侧世界冲量，单位为 N·s
     */
    fun add(frame: PlatformFrame, arm: Vec3, impulse: Vec3) {
        val total = round[frame.id]
        val linear = impulse.add(total?.linear ?: Vec3.ZERO)
        val angular = arm.cross(impulse).add(total?.angular ?: Vec3.ZERO)
        if (linear.lengthSqr().isFinite() && angular.lengthSqr().isFinite()) {
            round[frame.id] = Impulse(frame, linear, angular, PERIOD)
        }
    }

    /** 物理线程每游戏刻发布一轮。最多积压四轮，超出时丢弃最早一轮并记录一次警告。 */
    fun publish() {
        if (round.isEmpty()) return
        val batch = Batch(round.values.toList(), PERIOD)
        round.clear()
        val before = pending.getAndUpdate { it.takeLast(3) + batch }
        if (before.size >= 4 && overflow.compareAndSet(false, true)) {
            SparkCore.LOGGER.warn("平台反作用力积压超过四轮，已丢弃最早的未消费冲量")
        }
    }

    /**
     * 引擎线程按时间顺序领取，允许一步跨过多个批次，失败的 CAS 不产生外部副作用。
     * @param dimension 外部引擎的维度标识
     * @param seconds 本次引擎步长，单位为秒
     * @return 本步分摊的世界冲量，维度不符、无有效步长或队列为空时返回空列表
     */
    fun take(dimension: String, seconds: Double): List<Impulse> {
        if (!seconds.isFinite() || seconds <= 0.0) return emptyList()
        while (true) {
            val queue = pending.get()
            if (queue.firstOrNull()?.items?.first()?.frame?.dimension != dimension) return emptyList()
            val result = ArrayList<Impulse>()
            val rest = ArrayList<Batch>()
            var time = seconds
            for (batch in queue) {
                if (time <= 1e-9) {
                    rest.add(batch)
                    continue
                }
                val slice = minOf(time, batch.remaining)
                val fraction = slice / PERIOD
                for (item in batch.items) {
                    result.add(Impulse(item.frame, item.linear.scale(fraction), item.angular.scale(fraction), slice))
                }
                if (batch.remaining - slice > 1e-9) rest.add(Batch(batch.items, batch.remaining - slice))
                time -= slice
            }
            if (pending.compareAndSet(queue, rest)) return result
        }
    }

    /** 主线程在采样窗口撤销已卸载、换绑或跳变的平台，其他船的待处理冲量保持有效。 */
    fun retain(ids: Set<String>) {
        pending.updateAndGet { queue ->
            queue.mapNotNull { batch ->
                val kept = batch.items.filter { it.frame.id in ids }
                if (kept.isEmpty()) null else Batch(kept, batch.remaining)
            }
        }
    }

    /** 主线程在物理线程空闲时清理积压与未发布数据。 */
    fun clear() {
        pending.set(emptyList())
        round.clear()
    }

    companion object {
        /** 每个游戏刻提供的反馈时长，单位为秒。 */
        private const val PERIOD = 1.0 / 20.0
    }
}
