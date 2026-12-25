package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.physics.PhysicsHost
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.onPrePhysicsTick
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.Subscription
import cn.solarmoon.spark_core.util.toBQuaternion
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.BoxCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.simibubi.create.content.contraptions.AbstractContraptionEntity
import com.simibubi.create.content.contraptions.Contraption
import com.simibubi.create.content.contraptions.ContraptionCollider
import com.simsilica.mathd.Vec3d
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.joml.Quaternionf
import java.lang.ref.WeakReference

/**
 * 物理线程运动学刚体外推与速度写入器。
 *
 * 在 `prePhysicsTick`（位于 Bullet `saveKinematicState` 之后、`solveConstraints` 之前）
 * 显式写入位姿与世界空间线/角速度，避免连续调用 `setPhysicsLocationDp` 和 `setPhysicsRotation`
 * 覆写 `m_interpolationWorldTransform` 导致运动学线速度被 Bullet 差分清零。
 */
internal class ContraptionKinematicStepper {

    companion object {
        /** 限幅：最多外推 0.06s（略大于一个 MC tick），防止主线程卡顿导致过度偏离。 */
        const val MAX_EXTRAPOLATION_SECONDS: Float = 0.06f
    }

    private var lastProcessedSnapshot: ContraptionSyncSnapshot? = null
    private var accumulatedTime: Float = 0f
    private var lastClampedTime: Float = 0f
    private var extrapolationOrigin: Vec3 = Vec3.ZERO
    private var extrapolationOriginRot: Quaternionf = Quaternionf()

    fun applyInitial(body: PhysicsRigidBody, snapshot: ContraptionSyncSnapshot) {
        if (lastProcessedSnapshot != null) return
        lastProcessedSnapshot = snapshot
        accumulatedTime = 0f
        lastClampedTime = 0f
        extrapolationOrigin = snapshot.position
        extrapolationOriginRot = Quaternionf(snapshot.rotation)
        body.setPhysicsLocationDp(snapshot.position.toVec3d())
        body.setPhysicsRotation(snapshot.rotation.toBQuaternion())
        body.setLinearVelocityDp(Vec3d(0.0, 0.0, 0.0))
        body.setAngularVelocityDp(Vec3d(0.0, 0.0, 0.0))
    }

    fun step(body: PhysicsRigidBody, snapshot: ContraptionSyncSnapshot, fixedDt: Float) {
        if (snapshot !== lastProcessedSnapshot) {
            lastProcessedSnapshot = snapshot
            accumulatedTime = 0f
            lastClampedTime = 0f
            extrapolationOrigin = snapshot.position
            extrapolationOriginRot = Quaternionf(snapshot.rotation)
        }

        val prevClamped = lastClampedTime
        accumulatedTime += fixedDt
        val clampedTime = accumulatedTime.coerceAtMost(MAX_EXTRAPOLATION_SECONDS)
        lastClampedTime = clampedTime

        val extrapolatedPos = extrapolationOrigin.add(
            snapshot.linearVelocity.scale(clampedTime.toDouble())
        )
        val extrapolatedRot = CreateContraptionSyncState.integrateWorldRotation(
            extrapolationOriginRot,
            snapshot.angularVelocityRad,
            clampedTime
        )

        // 达到外推上限时同步将表面速度归零，避免装置停住后仍把载具像传送带一样甩走。
        val effectiveScale = if (fixedDt > 0f) {
            ((clampedTime - prevClamped) / fixedDt).coerceIn(0f, 1f).toDouble()
        } else {
            0.0
        }
        val effectiveLinearVel = snapshot.linearVelocity.scale(effectiveScale)
        val effectiveAngularVel = snapshot.angularVelocityRad.scale(effectiveScale)

        body.setPhysicsLocationDp(extrapolatedPos.toVec3d())
        body.setPhysicsRotation(extrapolatedRot.toBQuaternion())
        body.setLinearVelocityDp(effectiveLinearVel.toVec3d())
        body.setAngularVelocityDp(effectiveAngularVel.toVec3d())
    }
}

/**
 * Create 装置在 Spark 物理系统中的宿主对象
 *
 * 职责：
 * 1) 持有并管理装置对应的运动学刚体；
 * 2) 管理"子形状索引 -> 本地方块坐标"映射；
 * 3) 提供碰撞命中查询方法（按子形状ID / 按碰撞点位置）；
 * 4) 通过速度外推消除主线程20Hz与物理线程100Hz之间的抖振。
 */
class CreateContraptionPhysicsHost(
    override val physicsLevel: PhysicsLevel
) : PhysicsHost {

    companion object {
        /**
         * 从接触法线方向回退的默认偏移量（世界坐标单位：方块）
         *
         * 该值用于边界点容错，避免因浮点误差落入空气块
         */
        private const val CONTACT_BACKOFF = 1.0e-3
    }

    /**
     * 物理宿主管理的所有碰撞体
     *
     * 当前实现仅使用一个主刚体：`contraption_body`
     */
    override val allPhysicsBodies: MutableMap<String, PhysicsCollisionObject> = mutableMapOf()

    /**
     * 装置主刚体（运动学刚体）
     */
    val body: PhysicsRigidBody = PhysicsRigidBody(BoxCollisionShape(1f), 0f).apply {
        name = "create_contraption_body"
        isKinematic = true
        owner = this@CreateContraptionPhysicsHost
        collisionGroup = CollisionGroups.TERRAIN
        collideWithGroups = CollisionGroups.PHYSICS_BODY
        shouldShowDebugBoxWhenNonColldeWith = true
    }

    /**
     * 同步状态缓存
     */
    val syncState = CreateContraptionSyncState()

    /**
     * 当前绑定的装置对象
     */
    var currentContraption: Contraption? = null
        private set

    /**
     * 当前绑定的装置实体弱引用。
     *
     * 设计原因：
     * - 避免 Host 强持有实体导致世界卸载后对象无法回收；
     * - 供世界点反算接口直接获取实体姿态，不再依赖全局 `entityId -> entity` 查询。
     */
    private var entityRef: WeakReference<AbstractContraptionEntity>? = null

    /**
     * 子形状索引到本地方块坐标映射
     */
    @Volatile
    private var childShapeToLocalBlock: Map<Int, BlockPos> = emptyMap()

    /**
     * 本地方块坐标到方块状态映射
     */
    @Volatile
    private var localBlockStates: Map<BlockPos, BlockState> = emptyMap()

    /**
     * 主线程构建完成、等待物理线程应用的最新碰撞形状结果。
     */
    @Volatile
    private var pendingShapeResult: CreateContraptionShapeBuilder.BuildResult? = null

    /**
     * 宿主是否已释放（实体离场或世界卸载）。
     */
    @Volatile
    var isDisposed: Boolean = false
        private set

    private val prePhysicsSub: Subscription = body.onPrePhysicsTick { onPhysicsTick() }

    // ========== 物理线程本地外推状态 ==========

    private val kinematicStepper = ContraptionKinematicStepper()

    fun markShapeDirty() {
        syncState.markShapeDirty()
    }

    fun bindEntity(entity: AbstractContraptionEntity) {
        entityRef = WeakReference(entity)
    }

    fun dispose() {
        isDisposed = true
        prePhysicsSub.dispose()
    }

    /**
     * 主线程调用（20Hz）：构建待替换的碰撞形状并发布不可变位姿/速度快照。
     *
     * 绝不从主线程直接修改 Bullet 刚体的 `collisionShape` 或位姿，
     * 所有原生写入统一在物理线程 [applyPendingStateOnPhysicsThread] 与 [onPhysicsTick] 中执行。
     */
    fun onSyncTick(entity: AbstractContraptionEntity) {
        if (isDisposed) return
        bindEntity(entity)
        val contraption = entity.contraption ?: return
        currentContraption = contraption

        if (syncState.bindContraption(contraption)) {
            // 装置实例切换时，更新“contraption -> host”注册关系并强制重建形状
            CreateContraptionPhysicsApplier.bindContraption(contraption, this)
        }

        if (syncState.consumeShapeDirty()) {
            // 在主线程安全读取 Contraption / BlockState，仅构造未挂载的复合形状供物理线程切换。
            pendingShapeResult = CreateContraptionShapeBuilder.build(contraption)
        }

        val anchor = entity.anchorVec
        val bodyOrigin = anchor.add(0.5, 0.5, 0.5)
        val rotationState = entity.rotationState

        syncState.updateLastTransform(
            bodyOrigin,
            rotationState.xRotation,
            rotationState.yRotation,
            rotationState.zRotation,
            rotationState.secondYRotation
        )
    }

    /**
     * 物理线程调用：在刚体入世前应用主线程准备好的初始形状与位姿，避免第 0 帧停在原点。
     */
    fun applyPendingStateOnPhysicsThread() {
        applyPendingShape()
        val snapshot = syncState.latestSnapshot ?: return
        kinematicStepper.applyInitial(body, snapshot)
    }

    /**
     * 物理线程每次 substep 前调用（100Hz）。
     *
     * 先应用待切换的碰撞形状，再从最新同步快照出发做速度外推并显式写入运动学速度。
     */
    fun onPhysicsTick() {
        if (isDisposed) return
        applyPendingShape()
        val snapshot = syncState.latestSnapshot ?: return
        val fixedDt = 1f / physicsLevel.tps
        kinematicStepper.step(body, snapshot, fixedDt)
    }

    fun onPhysicsTick(@Suppress("UNUSED_PARAMETER") entity: AbstractContraptionEntity) = onPhysicsTick()

    private fun applyPendingShape() {
        val pending = pendingShapeResult ?: return
        pendingShapeResult = null
        body.collisionShape = pending.shape
        childShapeToLocalBlock = pending.childShapeToLocalBlock
        localBlockStates = pending.localBlockStates
    }

    fun getContactBlockPosByChildShapeId(childShapeId: Int): BlockPos? {
        return childShapeToLocalBlock[childShapeId]
    }

    /**
     * 根据子形状 ID 查询命中的 BlockState
     */
    fun getContactBlockStateByChildShapeId(childShapeId: Int): BlockState? {
        val blockPos = getContactBlockPosByChildShapeId(childShapeId) ?: return null
        return localBlockStates[blockPos]
    }

    /**
     * 根据世界碰撞点查询命中的方块坐标（装置本地坐标）
     *
     * 回退策略：
     * - 先直接将世界点转换为 local 并取方块坐标；
     * - 若未命中且存在法线，则沿法线方向回退微小距离后再次转换
     */
    fun getContactBlockPosByWorldPoint(worldPoint: Vec3, contactNormal: Vec3?): BlockPos? {
        val contraptionEntity = entityRef?.get() ?: return null
        val localPos = ContraptionCollider.worldToLocalPos(worldPoint, contraptionEntity)
        val directBlockPos = BlockPos.containing(localPos.x, localPos.y, localPos.z)
        if (localBlockStates.containsKey(directBlockPos)) {
            return directBlockPos
        }
        val normal = contactNormal ?: return null
        if (normal.lengthSqr() <= 1.0e-8) return null

        // 使用接触法线回退，优先命中入射面的方块
        val adjusted = worldPoint.subtract(normal.normalize().scale(CONTACT_BACKOFF))
        val adjustedLocal = ContraptionCollider.worldToLocalPos(adjusted, contraptionEntity)
        val fallbackBlockPos = BlockPos.containing(adjustedLocal.x, adjustedLocal.y, adjustedLocal.z)
        return fallbackBlockPos.takeIf { localBlockStates.containsKey(it) }
    }

    /**
     * 根据世界碰撞点查询命中的 BlockState
     */
    fun getContactBlockStateByWorldPoint(worldPoint: Vec3, contactNormal: Vec3?): BlockState? {
        val blockPos = getContactBlockPosByWorldPoint(worldPoint, contactNormal) ?: return null
        return localBlockStates[blockPos]
    }

}
