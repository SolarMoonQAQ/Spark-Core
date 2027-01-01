package cn.solarmoon.spark_core.physics.platform

import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Quaternionfc
import java.util.UUID
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.abs
import kotlin.math.atan2

/**
 * 主线程或物理线程捕获的刚性平台快照，可跨线程只读。位置单位为格，速度为格/秒，角速度为弧度/秒。
 * [id] 在所属 [dimension] 内标识平台。两个枢轴表示同一物理点。实体装置使用自身局部坐标，区块平台使用存储坐标。
 */
class PlatformFrame private constructor(
    val dimension: String,
    val id: String,
    val localPivot: Vec3,
    val worldPivot: Vec3,
    private val orientation: Quaterniond,
    val velocity: Vec3,
    val angularVelocity: Vec3,
    /** 实体装置的 UUID。区块平台返回 null，局部坐标可用于定位所属存储区块。 */
    val entityId: UUID? = null,
    /** 主线程采样的反馈资格。物理线程只读快照，支撑判定独立于反馈。 */
    @get:JvmSynthetic internal val acceptsReactions: Boolean = false
) {
    /** 主线程或物理线程读取，返回独立的局部到世界旋转副本。 */
    fun rotation() = Quaterniond(orientation)

    /**
     * 主线程或物理线程比较平台身份，适用于不同游戏刻或不同子步采集的快照。
     * @param other 待比较的快照
     * @return 维度和平台标识均相同时返回 true，位姿和速度不参与比较
     */
    fun samePlatform(other: PlatformFrame): Boolean = dimension == other.dimension && id == other.id && entityId == other.entityId

    /**
     * 主线程刷新跟随平台的挂点。使用平台身份查找，允许挂点位于平台外部或空气中。
     * @param level 目标维度
     * @return 该平台当前的逻辑姿态，跨维度、卸载或适配器不可用时返回 null
     */
    fun refresh(level: Level): PlatformFrame? = MovingPlatforms.guarded {
        val current = if (entityId == null) MovingPlatforms.source?.byId(level, id)?.frame
        else MovingPlatforms.contraptions?.get(level)?.get(entityId)?.frame
        current?.takeIf(::samePlatform)
    }

    /**
     * 主线程查询当前仍属于本平台的方块，无需区分装置和存储区块。
     * @param level 平台所在维度
     * @param local 平台局部方块坐标
     * @return 当前状态，空气、平台卸载、归属变化或区块未加载时返回 null
     */
    fun stateAt(level: Level, local: BlockPos): BlockState? = readBlock(level, local) { _, state -> state }

    /** 主线程在同一次归属检查内读取当前位姿和非空气方块，装置局部坐标只访问装置快照。 */
    @JvmSynthetic
    internal inline fun <T> readBlock(level: Level, local: BlockPos, read: (PlatformFrame, BlockState) -> T?): T? {
        if (entityId != null) {
            val current = MovingPlatforms.contraptions?.get(level)?.get(entityId) ?: return null
            val frame = current.frame ?: return null
            if (!samePlatform(frame)) return null
            return read(frame, current.states[local] ?: return null)
        }
        return MovingPlatforms.guarded {
            val x = local.x shr 4
            val z = local.z shr 4
            val current = MovingPlatforms.source?.at(level, x, z) ?: return@guarded null
            if (!samePlatform(current.frame)) return@guarded null
            val state = current.chunk(x, z)?.getBlockState(local) ?: return@guarded null
            if (state.isAir) null else read(current.frame, state)
        }
    }

    /**
     * 主线程或物理线程转换位置。
     * @param local 平台局部空间的点，单位为格
     * @return 世界坐标，单位为格
     */
    fun toWorld(local: Vec3): Vec3 = worldPivot.add(toWorldDirection(local.subtract(localPivot)))

    /**
     * 主线程或物理线程逆变换位置。
     * @param world 世界坐标，单位为格
     * @return 平台局部空间的点，单位为格
     */
    fun toLocal(world: Vec3): Vec3 = localPivot.add(toLocalDirection(world.subtract(worldPivot)))

    /**
     * 主线程或物理线程旋转向量。
     * @param local 平台局部向量
     * @return 等长世界向量
     */
    fun toWorldDirection(local: Vec3): Vec3 = orientation.transform(local.vector()).mc()

    /**
     * 主线程或物理线程逆旋转向量。
     * @param world 世界向量
     * @return 等长平台局部向量
     */
    fun toLocalDirection(world: Vec3): Vec3 = orientation.transformInverse(world.vector()).mc()

    /**
     * 主线程或物理线程查询刚体表面速度，含旋转贡献。
     * @param point 世界坐标，单位为格
     * @return 世界线速度，单位为格/秒
     */
    fun velocityAt(point: Vec3): Vec3 = velocity.add(angularVelocity.cross(point.subtract(worldPivot)))

    /** 主线程或物理线程读取局部 +Z 的 MC 偏航角，单位为度。方向竖直时返回 null。 */
    fun yaw(): Double? {
        val forward = toWorldDirection(Vec3(0.0, 0.0, 1.0))
        return if (forward.horizontalDistanceSqr() < 1e-12) null else Math.toDegrees(atan2(-forward.x, forward.z))
    }

    /** 物理线程将碰撞体局部包围盒投影到世界空间，输出向量由当前物理空间复用。 */
    @JvmSynthetic
    internal fun worldBounds(box: AABB, transform: Matrix4d, min: Vector3d, max: Vector3d) {
        transform.translation(worldPivot.x, worldPivot.y, worldPivot.z).rotate(orientation).transformAab(
            box.minX - localPivot.x, box.minY - localPivot.y, box.minZ - localPivot.z,
            box.maxX - localPivot.x, box.maxY - localPivot.y, box.maxZ - localPivot.z, min, max
        )
    }

    /**
     * 主线程或物理线程将世界包围盒的八个角映射到局部空间。
     * @param box 世界轴对齐包围盒，单位为格
     * @return 包住所有角的局部轴对齐包围盒
     */
    fun localBounds(box: AABB): AABB {
        val min = Vector3d(Double.POSITIVE_INFINITY)
        val max = Vector3d(Double.NEGATIVE_INFINITY)
        val corner = Vector3d()
        for (i in 0..7) {
            corner.set(
                (if (i and 1 == 0) box.minX else box.maxX) - worldPivot.x,
                (if (i and 2 == 0) box.minY else box.maxY) - worldPivot.y,
                (if (i and 4 == 0) box.minZ else box.maxZ) - worldPivot.z
            )
            orientation.transformInverse(corner)
            min.min(corner)
            max.max(corner)
        }
        return AABB(min.mc().add(localPivot), max.mc().add(localPivot))
    }

    /**
     * 主线程检查同一实例的相邻样本。枢轴随质量分布移动时，比较同一个局部点。
     * @param old 上一游戏刻的快照
     * @return 转动小于约 64 度且位置预测误差小于 4 格时允许插值
     */
    @JvmSynthetic
    internal fun continuousFrom(old: PlatformFrame): Boolean =
        samePlatform(old) && abs(orientation.dot(old.orientation)) > 0.85 &&
            old.matchesMotion(worldPivot, old.toWorld(localPivot))

    /**
     * 主线程或 VS 物理线程按采样速度预测。异步发布可能重复一帧或滞后两刻，
     * 将位移投影到这段有限轨迹，横向、逆向和超出窗口的位移均计入误差。
     * @param position 当前世界位置，单位为格
     * @param start 同一物质点在采样时的世界位置，默认取枢轴
     * @return 到预测轨迹的距离小于四格时为 true
     */
    @JvmSynthetic
    internal fun matchesMotion(position: Vec3, start: Vec3 = worldPivot): Boolean {
        val delta = position.subtract(start)
        val speed = velocityAt(start)
        val speedSq = speed.lengthSqr()
        val seconds = if (speedSq > 0.0) (delta.dot(speed) / speedSq).coerceIn(0.0, 0.1) else 0.0
        return delta.subtract(speed.scale(seconds)).lengthSqr() < 16.0
    }

    /**
     * 物理线程按本轮实际子步数插值，最后一步精确到达采样位姿。
     * @param old 同一连续运动段的前一帧
     * @param fraction 本轮进度，范围 0..1
     * @return 位置、姿态与同一枢轴上的速度样本
     */
    @JvmSynthetic
    internal fun interpolate(old: PlatformFrame, fraction: Double): PlatformFrame {
        if (fraction >= 1.0) return this
        val start = old.toWorld(localPivot)
        return PlatformFrame(dimension, id, localPivot, start.lerp(worldPivot, fraction),
            old.rotation().slerp(orientation, fraction), old.velocityAt(start).lerp(velocity, fraction),
            old.angularVelocity.lerp(angularVelocity, fraction), entityId, acceptsReactions)
    }

    companion object {
        private val blockCenter = Vec3(0.5, 0.5, 0.5)

        /**
         * 主线程或物理线程采集以局部零号方块中心为枢轴的装置。
         * @param dimension 实体所属维度
         * @param entityId 装置实体 UUID
         * @param world 世界枢轴位置，单位为格
         * @param rotation 从局部到世界的旋转
         * @param linear 枢轴速度，单位为格/秒
         * @param angular 世界角速度，单位为弧度/秒
         * @return 与输入姿态独立的只读快照
         */
        @JvmSynthetic
        internal fun contraption(
            dimension: String, entityId: UUID, world: Vec3, rotation: Quaternionfc, linear: Vec3, angular: Vec3
        ) = PlatformFrame(dimension, entityId.toString(), blockCenter, world,
            Quaterniond(rotation).normalize(), linear, angular, entityId)

        /**
         * 主线程校验外部姿态并复制可变数学对象。
         * @param dimension 平台引擎的维度标识
         * @param id 平台标识
         * @param local 存储空间枢轴，单位为格
         * @param world 世界空间枢轴，单位为格
         * @param rotation 局部到世界的单位四元数
         * @param scale 三轴缩放
         * @param linear 枢轴世界速度，单位为格/秒
         * @param angular 世界角速度，单位为弧度/秒
         * @param acceptsReactions 当前平台是否可接收物理接触冲量
         * @return 含非有限值、非单位旋转或缩放的输入返回 null
         */
        @JvmSynthetic
        internal fun capture(
            dimension: String, id: String, local: Vector3dc, world: Vector3dc,
            rotation: Quaterniondc, scale: Vector3dc, linear: Vector3dc, angular: Vector3dc,
            acceptsReactions: Boolean = true
        ): PlatformFrame? {
            if (!scale.isFinite || scale.distanceSquared(1.0, 1.0, 1.0) > 1e-12) {
                MovingPlatforms.warn("刚性缩放校验", "跳过非单位缩放平台 $dimension/$id，scale=$scale")
                return null
            }
            if (!local.isFinite || !world.isFinite || !rotation.isFinite ||
                abs(rotation.lengthSquared() - 1.0) > 1e-6 ||
                !linear.lengthSquared().isFinite() || !angular.lengthSquared().isFinite()) return null
            return PlatformFrame(dimension, id, local.mc(), world.mc(), Quaterniond(rotation).normalize(),
                linear.mc(), angular.mc(), acceptsReactions = acceptsReactions)
        }
    }
}

/** 主线程或物理线程复制三个双精度分量，返回独立的 JOML 向量。 */
internal fun Vec3.vector() = Vector3d(x, y, z)

/** 主线程或物理线程复制三个双精度分量，返回不可变的 MC 向量。 */
internal fun Vector3dc.mc() = Vec3(x(), y(), z())
