package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.util.toRadians
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.world.phys.Vec3
import org.joml.Quaternionf
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 跨线程传输的同步快照（不可变，用于 @Volatile 原子发布）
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

/**
 * Create 装置物理同步状态缓存。
 *
 * 作用：
 * 1) 缓存"碰撞形状是否需要重建"的脏标记；
 * 2) 缓存最近一次参与同步的装置引用与位姿；
 * 3) 提供跨线程速度外推所需的同步快照。
 */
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
     * 最近一次参与同步的装置对象引用。
     *
     * 当该引用发生变化时，说明实体绑定的装置发生切换，
     * 需要在下一次物理同步中重建碰撞形状与索引映射。
     */
    private var lastContraption: Contraption? = null

    /**
     * 是否已经记录过首帧位姿；首帧只建立基准并发布零速度快照，避免从 (0,0,0) 算出巨幅速度尖峰。
     */
    private var initialized: Boolean = false

    /**
     * 碰撞形状脏标记。
     *
     * `true` 表示需要在物理线程中进行一次形状重建。
     */
    @Volatile
    private var shapeDirty: Boolean = true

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

    private var lastRotation: Quaternionf = Quaternionf()

    /**
     * 上次同步的时间戳（System.nanoTime），用于计算实际时间间隔。
     */
    var lastSyncNanoTime: Long = System.nanoTime()
        private set

    /**
     * 当前发布的同步快照。
     *
     * 由主线程 onSyncTick 写入，物理线程 onPhysicsTick 读取。
     * 使用 @Volatile 保证可见性，利用不可变 data class 保证原子性。
     */
    @Volatile
    var latestSnapshot: ContraptionSyncSnapshot? = null

    /**
     * 绑定当前装置引用。
     *
     * @return 当装置引用发生变化时返回 `true`，并自动标记形状脏。
     */
    fun bindContraption(contraption: Contraption): Boolean {
        if (lastContraption !== contraption) {
            lastContraption = contraption
            shapeDirty = true
            return true
        }
        return false
    }

    /**
     * 将碰撞形状标记为"待重建"。
     */
    fun markShapeDirty() {
        shapeDirty = true
    }

    /**
     * 读取并清除脏标记。
     *
     * @return 若本次需要执行重建则返回 `true`。
     */
    fun consumeShapeDirty(): Boolean {
        if (!shapeDirty) return false
        shapeDirty = false
        return true
    }

    /**
     * 更新最近一次同步位姿缓存。
     *
     * 同时基于位姿变化计算速度，并发布 [latestSnapshot]。
     *
     * @param position 本次同步的权威位置
     * @param xRotation 本次同步的X旋转（度）
     * @param yRotation 本次同步的Y旋转（度）
     * @param zRotation 本次同步的Z旋转（度）
     * @param secondYRotation 本次同步的第二Y旋转（度）
     */
    fun updateLastTransform(
        position: Vec3,
        xRotation: Float,
        yRotation: Float,
        zRotation: Float,
        secondYRotation: Float
    ) {
        val now = System.nanoTime()

        val currentRotation = composeRotation(xRotation, yRotation, zRotation, secondYRotation)

        val velocity: Vec3
        val angularVelocityRad: Vec3
        val angVelX: Float
        val angVelY: Float
        val angVelZ: Float
        if (!initialized) {
            initialized = true
            velocity = Vec3.ZERO
            angularVelocityRad = Vec3.ZERO
            angVelX = 0f
            angVelY = 0f
            angVelZ = 0f
        } else {
            velocity = position.subtract(lastPosition).scale(1.0 / MC_TICK_SECONDS)
            angularVelocityRad = computeAngularVelocityRad(lastRotation, currentRotation, MC_TICK_SECONDS)
            angVelX = Math.toDegrees(angularVelocityRad.x).toFloat()
            angVelY = Math.toDegrees(angularVelocityRad.y).toFloat()
            angVelZ = Math.toDegrees(angularVelocityRad.z).toFloat()
        }

        lastPosition = position
        lastXRotation = xRotation
        lastYRotation = yRotation
        lastZRotation = zRotation
        lastSecondYRotation = secondYRotation
        lastRotation = currentRotation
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
        initialized = false
        lastPosition = Vec3.ZERO
        lastXRotation = 0f
        lastYRotation = 0f
        lastZRotation = 0f
        lastSecondYRotation = 0f
        lastRotation = Quaternionf()
        lastSyncNanoTime = System.nanoTime()
        latestSnapshot = null
    }
}
