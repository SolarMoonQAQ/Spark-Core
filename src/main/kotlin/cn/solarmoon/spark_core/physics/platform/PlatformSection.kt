package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.BlockMerger
import cn.solarmoon.spark_core.physics.terrain.BlockShapeManager
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.toBQuaternion
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

/** 主线程冻结的碰撞几何。完整方块与半格形状复用地形合并器，复杂形状按实际存储位置求值。 */
internal class PlatformGeometry(
    val id: String, val pos: SectionPos, level: ServerLevel, section: LevelChunkSection, merger: BlockMerger
) {
    private val states = arrayOfNulls<BlockState>(4096)
    private val pieces = ArrayList<AABB>()
    private val merged: List<BlockMerger.MergedBox>
    val center = Vec3(pos.minBlockX() + 8.0, pos.minBlockY() + 8.0, pos.minBlockZ() + 8.0)
    val empty get() = merged.isEmpty() && pieces.isEmpty()

    init {
        val cursor = BlockPos.MutableBlockPos()
        /** 主线程将依赖邻块或方块实体的形状冻结为相对节中心的子盒。 */
        fun capture(x: Int, y: Int, z: Int, state: BlockState) {
            cursor.set(pos.minBlockX() + x, pos.minBlockY() + y, pos.minBlockZ() + z)
            state.getCollisionShape(level, cursor).forAllBoxes { a, b, c, d, e, f ->
                if (d > a && e > b && f > c) {
                    pieces.add(AABB(x + a - 8, y + b - 8, z + c - 8, x + d - 8, y + e - 8, z + f - 8))
                }
            }
        }
        val masks = VoxelCarveCollector.copySectionCollisionHalfMasks(level, pos)
        val result = merger.mergeSection(masks) { x, y, z ->
            val state = section.getBlockState(x, y, z)
            if (state.isAir) return@mergeSection null
            states[x + (y shl 4) + (z shl 8)] = state
            if (state.block.hasDynamicShape()) {
                capture(x, y, z, state)
                null
            } else state
        }
        merged = result.mergedBoxes
        for (entry in result.complexBlocks) capture(entry.x, entry.y, entry.z, entry.state)
    }

    private var scanStart = 0

    /**
     * 主线程每轮校验两层方块，覆盖跳过世界通知的直接写节操作。
     * @param section 身份一致且处于加载状态的存储节
     * @return 本轮的 512 个方块均与快照一致时返回 true，连续激活八刻覆盖全节
     */
    fun matchesSlice(section: LevelChunkSection): Boolean {
        val begin = scanStart
        scanStart = (begin + 512) and 4095
        for (i in begin until begin + 512) {
            val state = section.getBlockState(i and 15, (i shr 4) and 15, i shr 8)
            if (states[i] !== (if (state.isAir) null else state)) return false
        }
        return true
    }

    /** 物理线程按存储坐标查快照。超出本节或空气返回 null。 */
    fun stateAt(block: BlockPos): BlockState? {
        if (SectionPos.of(block) != pos) return null
        return states[(block.x and 15) + ((block.y and 15) shl 4) + ((block.z and 15) shl 8)]
    }

    /** 物理线程按节中心组装非空碰撞形状，子盒共享所属维度的形状池。 */
    fun shape(manager: BlockShapeManager): CompoundCollisionShape {
        val result = CompoundCollisionShape(merged.size + pieces.size)
        for (box in merged) {
            result.addChildShape(box.toCollisionShape(manager), box.centerX, box.centerY, box.centerZ)
        }
        for (box in pieces) {
            val child = manager.getOrCreateBoxShape(box.xsize.toFloat() / 2, box.ysize.toFloat() / 2, box.zsize.toFloat() / 2)
            val p = box.center
            result.addChildShape(child, p.x.toFloat(), p.y.toFloat(), p.z.toFloat())
        }
        return result
    }
}

/**
 * 移动地形接触的宿主。物理线程独占刚体，代理只参与接触求解，禁止接关节。
 * [frame] 是当前子步位姿。可复制引用交给主线程，方块读写须在主线程重新核实归属。
 */
class PlatformSection internal constructor(
    override val physicsLevel: PhysicsLevel,
    @get:JvmSynthetic internal val geometry: PlatformGeometry,
    initial: PlatformFrame
) : PlatformSurface {
    override val allPhysicsBodies = mutableMapOf<String, PhysicsCollisionObject>()
    override var frame = initial
        private set
    @get:JvmSynthetic
    internal var target = initial
        private set
    val sectionPos get() = geometry.pos
    @get:JvmSynthetic
    internal val body = PhysicsRigidBody(geometry.shape(physicsLevel.blockShapeManager), 0f).apply {
        name = "moving_terrain"
        owner = this@PlatformSection
        isKinematic = true
        collisionGroup = CollisionGroups.TERRAIN
        collideWithGroups = CollisionGroups.NONE
        friction = 1f
        restitution = 0f
        setEnableSleep(false)
    }

    /**
     * 物理线程在 Bullet 保存运动学状态后先写位姿，再写节中心的线速度和世界角速度。
     * @param pose 当前子步插值快照
     * @param sample 本轮主线程快照，用于合并同平台各节的反作用力
     */
    @JvmSynthetic
    internal fun move(pose: PlatformFrame, sample: PlatformFrame) {
        frame = pose
        target = sample
        val center = pose.toWorld(geometry.center)
        body.setPhysicsLocationDp(center.toVec3d())
        body.setPhysicsRotationDp(pose.rotation().toBQuaternion())
        body.setLinearVelocityDp(pose.velocityAt(center).toVec3d())
        body.setAngularVelocityDp(pose.angularVelocity.toVec3d())
    }

    /** 物理线程查询本节的方块快照，空气或跨节返回 null。 */
    override fun stateAt(block: BlockPos): BlockState? = geometry.stateAt(block)
}
