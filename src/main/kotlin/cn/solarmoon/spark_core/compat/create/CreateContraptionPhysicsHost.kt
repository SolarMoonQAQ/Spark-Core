package cn.solarmoon.spark_core.compat.create

import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.ReadOnlyManifoldPoint
import cn.solarmoon.spark_core.physics.body.onPrePhysicsTick
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.level.PhysicsWorld
import cn.solarmoon.spark_core.physics.platform.ContraptionView
import cn.solarmoon.spark_core.physics.platform.PlatformFrame
import cn.solarmoon.spark_core.physics.platform.PlatformSurface
import cn.solarmoon.spark_core.physics.platform.collisionTop
import cn.solarmoon.spark_core.physics.platform.localBounds
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.PPhase
import cn.solarmoon.spark_core.util.Subscription
import cn.solarmoon.spark_core.util.toBQuaternion
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.objects.PhysicsRigidBody
import com.simibubi.create.content.contraptions.AbstractContraptionEntity
import com.simibubi.create.content.contraptions.Contraption
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.joml.Quaternionf
import java.util.UUID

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
    private var position = Vec3.ZERO
    private var rotation = Quaternionf()
    private var linear = Vec3.ZERO
    private var angular = Vec3.ZERO

    /** 物理线程冻结本子步实际写入 Bullet 的位置和速度，含外推限幅。 */
    fun frame(dimension: String, id: UUID): PlatformFrame =
        PlatformFrame.contraption(dimension, id, position, rotation, linear, angular)

    /**
     * 物理线程在挂入碰撞体前应用完整样本，首刻差分速度为零。
     * @param body 装置运动学刚体
     * @param snapshot 第一份主线程姿态样本
     */
    fun applyInitial(body: PhysicsRigidBody, snapshot: ContraptionSyncSnapshot) {
        if (lastProcessedSnapshot != null) return
        lastProcessedSnapshot = snapshot
        accumulatedTime = 0f
        lastClampedTime = 0f
        position = snapshot.position
        rotation = snapshot.rotation
        body.setPhysicsLocationDp(snapshot.position.toVec3d())
        body.setPhysicsRotation(snapshot.rotation.toBQuaternion())
        linear = snapshot.linearVelocity
        angular = snapshot.angularVelocityRad
        body.setLinearVelocityDp(linear.toVec3d())
        body.setAngularVelocityDp(angular.toVec3d())
    }

    /**
     * 物理线程将最近一次采样外推至本子步。
     * @param body 装置运动学刚体
     * @param snapshot 最近一次主线程姿态样本
     * @param fixedDt 子步时长，单位为秒
     */
    fun step(body: PhysicsRigidBody, snapshot: ContraptionSyncSnapshot, fixedDt: Float) {
        if (snapshot !== lastProcessedSnapshot) {
            lastProcessedSnapshot = snapshot
            accumulatedTime = 0f
            lastClampedTime = 0f
        }

        val prevClamped = lastClampedTime
        accumulatedTime += fixedDt
        val clampedTime = accumulatedTime.coerceAtMost(MAX_EXTRAPOLATION_SECONDS)
        lastClampedTime = clampedTime

        position = snapshot.position.add(
            snapshot.linearVelocity.scale(clampedTime.toDouble())
        )
        rotation = CreateContraptionSyncState.integrateWorldRotation(
            snapshot.rotation,
            snapshot.angularVelocityRad,
            clampedTime
        )

        // 达到外推上限时同步将表面速度归零，避免装置停住后仍把载具像传送带一样甩走。
        val effectiveScale = if (fixedDt > 0f) {
            ((clampedTime - prevClamped) / fixedDt).coerceIn(0f, 1f).toDouble()
        } else {
            0.0
        }
        linear = snapshot.linearVelocity.scale(effectiveScale)
        angular = snapshot.angularVelocityRad.scale(effectiveScale)

        body.setPhysicsLocationDp(position.toVec3d())
        body.setPhysicsRotation(rotation.toBQuaternion())
        body.setLinearVelocityDp(linear.toVec3d())
        body.setAngularVelocityDp(angular.toVec3d())
    }
}

/** 一个装置只占用一个运动学刚体。主线程采集方块和动画，物理线程独占刚体与接触索引。 */
internal class CreateContraptionPhysicsHost(
    override val physicsLevel: PhysicsLevel,
    entity: AbstractContraptionEntity,
    val contraption: Contraption
) : PlatformSurface() {
    val id: UUID = entity.uuid
    private val dimension = physicsLevel.mcLevel.dimension().location().toString()
    private val taskKey = "spark:create:$id"
    private val syncState = CreateContraptionSyncState()
    private var sampled: CreateContraptionShapeBuilder? = null
    @Volatile private var disposed = false

    override val allPhysicsBodies = mutableMapOf<String, PhysicsCollisionObject>()
    private var sample = samplePose(entity)
    override var frame = PlatformFrame.contraption(dimension, id, sample.position, sample.rotation,
        sample.linearVelocity, sample.angularVelocityRad)
        private set
    private var space: PhysicsWorld? = null
    private var body: PhysicsRigidBody? = null
    private var subscription: Subscription? = null
    private var geometry: CreateContraptionShapeBuilder? = null
    private var children: List<BlockPos> = emptyList()
    private val lookup = BlockPos.MutableBlockPos()

    /**
     * 主线程按游戏刻采样装置枢轴和旋转，构造时即提供有效的接触面位姿。
     * @param entity 当前装置实体
     * @return 首份样本的差分速度为零，同一刻内复用相同的差分基准
     */
    private fun samplePose(entity: AbstractContraptionEntity): ContraptionSyncSnapshot {
        val angles = entity.rotationState
        syncState.updateLastTransform(entity.anchorVec.add(0.5, 0.5, 0.5),
            angles.xRotation, angles.yRotation, angles.zRotation, angles.secondYRotation, entity.level().gameTime)
        return checkNotNull(syncState.latestSnapshot)
    }

    /** 主线程丢弃失效的形状样本，物理线程持有的结构在下一次预步整体切换。 */
    fun invalidateShape() {
        sampled = null
    }

    /**
     * 主线程采样装置并按实体合并排队任务，同一份结构用于本刻的射线与物理查询。
     * @param entity 当前装置实体
     * @return 主线程查询使用的逻辑姿态与局部方块快照
     */
    fun onSyncTick(entity: AbstractContraptionEntity): ContraptionView {
        val structure = sampled ?: CreateContraptionShapeBuilder(contraption).also { sampled = it }
        val snapshot = samplePose(entity)
        val pose = PlatformFrame.contraption(dimension, id, snapshot.position, snapshot.rotation,
            snapshot.linearVelocity, snapshot.angularVelocityRad)
        physicsLevel.submitDeduplicatedTask(taskKey, PPhase.PRE) {
            if (!disposed) {
                apply(structure, snapshot)
                if (!structure.installed.get()) structure.installed.set(true)
            }
        }
        return ContraptionView(pose, entity.boundingBox, structure.states, structure.shapes, structure.installed)
    }

    /**
     * 物理线程在预步应用成对的结构和位姿。材质更新保留流形，拓扑变化只清理受影响刚体的接触缓存。
     * @param structure 装置局部结构
     * @param snapshot 本刻位姿与速度
     */
    private fun apply(structure: CreateContraptionShapeBuilder, snapshot: ContraptionSyncSnapshot) {
        sample = snapshot
        val world = physicsLevel.world
        if (space !== world) {
            detach()
            geometry = null
            space = world
        }
        val old = geometry
        if (old === structure) return
        geometry = structure
        if (old?.shapes == structure.shapes) return
        if (structure.shapes.isEmpty()) {
            detach()
            return
        }
        val nextChildren = ArrayList<BlockPos>()
        val shape = structure.build(physicsLevel.blockShapeManager, nextChildren)
        if (nextChildren.isEmpty()) {
            detach()
            return
        }
        bodyBounds = shape.localBounds(frame.localPivot)
        val current = body
        if (current != null) {
            world.replaceContraptionShape(current, shape)
            children = nextChildren
            return
        }
        children = nextChildren
        val deck = PhysicsRigidBody(shape, 0f).apply {
            name = "create_contraption_body"
            isKinematic = true
            owner = this@CreateContraptionPhysicsHost
            collisionGroup = CollisionGroups.TERRAIN
            collideWithGroups = CollisionGroups.PHYSICS_BODY
            shouldShowDebugBoxWhenNonColldeWith = true
        }
        body = deck
        val stepper = ContraptionKinematicStepper()
        stepper.applyInitial(deck, snapshot)
        frame = stepper.frame(dimension, id)
        subscription = deck.onPrePhysicsTick {
            stepper.step(deck, sample, 1f / physicsLevel.tps)
            frame = stepper.frame(dimension, id)
        }
        physicsLevel.world.attachBody(deck)
    }

    /** 物理线程释放本实例的刚体与接触索引。物理世界重启后由已关闭的空间负责回收其成员。 */
    private fun detach() {
        subscription?.dispose()
        subscription = null
        body?.let {
            if (space === physicsLevel.world) physicsLevel.world.detachBody(it)
            it.owner = null
        }
        body = null
        children = emptyList()
    }

    /** 主线程撤销待执行的同步，物理线程在安全阶段摘除装置。 */
    fun dispose() {
        disposed = true
        if (!physicsLevel.isTaskOfficeClosed) physicsLevel.submitImmediateTask { detach() }
    }

    /** 物理线程优先按子形状定位，缺少子形状编号时用本子步姿态反算。 */
    override fun contactBlock(point: ReadOnlyManifoldPoint): BlockPos =
        children.getOrNull(point.triangleIndex) ?: super.contactBlock(point)

    /** 物理线程按装置局部坐标查询已挂载的结构，未命中返回 null。 */
    override fun stateAt(block: BlockPos): BlockState? = geometry?.states?.get(block)

    /** 物理线程只读已挂载装置的局部形状，复用定位坐标。 */
    override fun collisionTop(x: Double, y: Int, z: Double): Double {
        if (!x.isFinite() || !z.isFinite()) return Double.NaN
        lookup.set(x, y.toDouble(), z)
        val structure = geometry ?: return Double.NaN
        val shape = structure.shapes[lookup] ?: return Double.NaN
        return structure.boxes(shape).collisionTop(x - lookup.x, y, z - lookup.z)
    }
}
