package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.util.toRadians
import net.minecraft.world.phys.Vec3
import org.joml.Quaternionf
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 主线程采样的装置姿态与速度，发布后供物理线程只读。
 *
 * @property position 权威位置（世界坐标）
 * @property xRot 绕X轴旋转（度，pitch）
 * @property yRot 绕Y轴旋转（度，yaw）
 * @property zRot 绕Z轴旋转（度，roll）
 * @property secondYRot 第二Y轴旋转（度，某些装置需要）
 * @property linearVelocity 线速度（方块/秒，世界坐标）
 * @property angularVelX X轴角速度（度/秒，世界坐标）
 * @property angularVelY Y轴角速度（度/秒，世界坐标）
 * @property angularVelZ Z轴角速度（度/秒，世界坐标）
 * @property nanoTime 快照时间戳（System.nanoTime）
 * @property rotation 权威姿态四元数（世界坐标）
 * @property angularVelocityRad 角速度向量（弧度/秒，世界坐标）
 */
data class ContraptionSyncSnapshot(
    val position: Vec3,
    val xRot: Float,
    val yRot: Float,
    val zRot: Float,
    val secondYRot: Float,
    val linearVelocity: Vec3,
    val angularVelX: Float,
    val angularVelY: Float,
    val angularVelZ: Float,
    val nanoTime: Long,
    val rotation: Quaternionf = CreateContraptionSyncState.composeRotation(xRot, yRot, zRot, secondYRot),
    val angularVelocityRad: Vec3 = Vec3(
        Math.toRadians(angularVelX.toDouble()),
        Math.toRadians(angularVelY.toDouble()),
        Math.toRadians(angularVelZ.toDouble())
    )
)

/** 主线程记录相邻游戏刻的位姿，计算物理子步外推所需的速度。 */
class CreateContraptionSyncState {

    companion object {
        /** Fixed Minecraft tick interval (20 Hz), matching Bullet simulation time instead of wall-clock jitter. */
        const val MC_TICK_SECONDS: Double = 0.05
        private const val MC_TICK_SECONDS_F: Float = 0.05f

        /** Wrap an Euler angle delta (degrees) into [-180, 180) so 360° crossings never spike angular velocity. */
        internal fun wrapAngleDelta(deltaDeg: Float): Float {
            var wrapped = (deltaDeg + 180f) % 360f
            if (wrapped < 0f) wrapped += 360f
            return wrapped - 180f
        }

        /**
         * 按 Create 的局部到世界旋转顺序合成权威四元数：
         * `R_Y(secondYRotation) * R_Z(zRotation) * R_Y(yRotation) * R_X(xRotation)`。
         */
        fun composeRotation(
            xRotDeg: Float,
            yRotDeg: Float,
            zRotDeg: Float,
            secondYRotDeg: Float
        ): Quaternionf = Quaternionf()
            .rotateY(secondYRotDeg.toRadians())
            .rotateZ(zRotDeg.toRadians())
            .rotateY(yRotDeg.toRadians())
            .rotateX(xRotDeg.toRadians())
            .normalize()

        /**
         * 通过最短弧四元数差分计算世界空间角速度（弧度/秒）。
         */
        fun computeAngularVelocityRad(prev: Quaternionf, curr: Quaternionf, dtSeconds: Double): Vec3 {
            if (dtSeconds <= 0.0) return Vec3.ZERO
            val dq = Quaternionf(curr).mul(Quaternionf(prev).conjugate()).normalize()
            if (dq.w < 0f) {
                dq.set(-dq.x, -dq.y, -dq.z, -dq.w)
            }
            val sinHalf = sqrt((dq.x * dq.x + dq.y * dq.y + dq.z * dq.z).toDouble())
            if (sinHalf <= 1.0e-6) return Vec3.ZERO
            val angle = 2.0 * atan2(sinHalf, dq.w.toDouble())
            val scale = angle / (sinHalf * dtSeconds)
            return Vec3(dq.x * scale, dq.y * scale, dq.z * scale)
        }

        /**
         * 在世界空间角速度作用下对姿态四元数进行积分（左乘）。
         */
        fun integrateWorldRotation(origin: Quaternionf, angularVelocityRad: Vec3, dtSeconds: Float): Quaternionf {
            val speed = angularVelocityRad.length()
            val angle = speed * dtSeconds.toDouble()
            if (angle <= 1.0e-7) return Quaternionf(origin)
            val dq = Quaternionf().fromAxisAngleRad(
                (angularVelocityRad.x / speed).toFloat(),
                (angularVelocityRad.y / speed).toFloat(),
                (angularVelocityRad.z / speed).toFloat(),
                angle.toFloat()
            )
            return dq.mul(origin).normalize()
        }
    }

    /**
     * 是否已经记录过首帧位姿；首帧只建立基准并发布零速度快照，避免从 (0,0,0) 算出巨幅速度尖峰。
     */
    private var lastTick = Long.MIN_VALUE
    private var baseline: ContraptionSyncSnapshot? = null
    private var elapsed = 0.0

    /**
     * 最近一次同步时记录的位置（世界坐标）。
     *
     * 用于在下一次 onSyncTick 时计算速度。
     */
    var lastPosition: Vec3 = Vec3.ZERO
        private set

    /**
     * 最近一次同步时记录的欧拉角（单位：度）。
     *
     * 用于在下一次 onSyncTick 时计算角速度。
     */
    var lastXRotation: Float = 0f
        private set
    var lastYRotation: Float = 0f
        private set
    var lastZRotation: Float = 0f
        private set
    var lastSecondYRotation: Float = 0f
        private set

    /**
     * 上次采样的单调时钟读数（纳秒）。运动差分使用固定的游戏刻时长。
     */
    var lastSyncNanoTime: Long = System.nanoTime()
        private set

    /** 主线程记录最新样本，装置创建或重置后首次采样前为 null。 */
    var latestSnapshot: ContraptionSyncSnapshot? = null
        private set

    /**
     * 主线程更新最近一次同步位姿缓存。
     *
     * 同时基于位姿变化计算速度，并发布 [latestSnapshot]。
     *
     * @param position 本次同步的权威位置
     * @param xRotation 本次同步的X旋转（度）
     * @param yRotation 本次同步的Y旋转（度）
     * @param zRotation 本次同步的Z旋转（度）
     * @param secondYRotation 本次同步的第二Y旋转（度）
     * @param tick 游戏刻序号，同刻入场和更新共用上一刻的差分基准
     */
    fun updateLastTransform(
        position: Vec3,
        xRotation: Float,
        yRotation: Float,
        zRotation: Float,
        secondYRotation: Float,
        tick: Long = lastTick + 1
    ) {
        val now = System.nanoTime()

        val currentRotation = composeRotation(xRotation, yRotation, zRotation, secondYRotation)

        val velocity: Vec3
        val angularVelocityRad: Vec3
        val angVelX: Float
        val angVelY: Float
        val angVelZ: Float
        if (tick != lastTick) {
            baseline = latestSnapshot?.takeIf { tick > lastTick }
            elapsed = if (baseline == null) 0.0 else (tick - lastTick) * MC_TICK_SECONDS
            lastTick = tick
        }
        val from = baseline
        if (from == null) {
            velocity = Vec3.ZERO
            angularVelocityRad = Vec3.ZERO
            angVelX = 0f
            angVelY = 0f
            angVelZ = 0f
        } else {
            velocity = position.subtract(from.position).scale(1.0 / elapsed)
            angularVelocityRad = computeAngularVelocityRad(from.rotation, currentRotation, elapsed)
            angVelX = Math.toDegrees(angularVelocityRad.x).toFloat()
            angVelY = Math.toDegrees(angularVelocityRad.y).toFloat()
            angVelZ = Math.toDegrees(angularVelocityRad.z).toFloat()
        }

        lastPosition = position
        lastXRotation = xRotation
        lastYRotation = yRotation
        lastZRotation = zRotation
        lastSecondYRotation = secondYRotation
        lastSyncNanoTime = now

        latestSnapshot = ContraptionSyncSnapshot(
            position = position,
            xRot = xRotation,
            yRot = yRotation,
            zRot = zRotation,
            secondYRot = secondYRotation,
            linearVelocity = velocity,
            angularVelX = angVelX,
            angularVelY = angVelY,
            angularVelZ = angVelZ,
            nanoTime = now,
            rotation = Quaternionf(currentRotation),
            angularVelocityRad = angularVelocityRad
        )
    }

    /**
     * 重置同步状态（首次创建或重建时调用）。
     */
    fun reset() {
        lastTick = Long.MIN_VALUE
        baseline = null
        elapsed = 0.0
        lastPosition = Vec3.ZERO
        lastXRotation = 0f
        lastYRotation = 0f
        lastZRotation = 0f
        lastSecondYRotation = 0f
        lastSyncNanoTime = System.nanoTime()
        latestSnapshot = null
    }
}
