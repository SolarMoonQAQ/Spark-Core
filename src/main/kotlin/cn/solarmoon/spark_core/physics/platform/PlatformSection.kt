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
import io.github.sweetzonzi.voxel_carve.api.VoxelMath
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import java.util.IdentityHashMap
import kotlin.math.floor

/** 主线程冻结的碰撞几何。完整方块与半格形状复用地形合并器，复杂形状按实际存储位置求值。 */
internal class PlatformGeometry(
    val id: String, val pos: SectionPos, level: ServerLevel, section: LevelChunkSection, merger: BlockMerger
) {
    private val states = arrayOfNulls<BlockState>(4096)
    private var complex: Int2ObjectOpenHashMap<List<AABB>>? = null
    private var columns: IntArray? = null
    private val merged: List<BlockMerger.MergedBox>
    val center = Vec3(pos.minBlockX() + 8.0, pos.minBlockY() + 8.0, pos.minBlockZ() + 8.0)
    val empty get() = merged.isEmpty() && complex == null

    /** 主线程同步下来的 16³ 微体素空洞掩码（仅在空闲窗口替换）。 */
    @Volatile
    private var syncedMainHoles: Int2ObjectOpenHashMap<LongArray>? =
        VoxelCarveCollector.copySectionHoleMasks(level, pos)

    /** 物理线程独占的本步预测性挖掘空洞掩码，下轮空闲窗口排空后清零。 */
    private var pendingPhysicsHoles: Int2ObjectOpenHashMap<LongArray>? = null

    /** 物理线程独占的本步预测性崩塌方块索引，供同步后续射线立即可见。 */
    private var removedBlocks: IntOpenHashSet? = null

    init {
        val cursor = BlockPos.MutableBlockPos()
        var pieces: IdentityHashMap<VoxelShape, List<AABB>>? = null
        /** 主线程按存储位置冻结依赖邻块或方块实体的形状，建形和顶高查询共用。 */
        fun capture(x: Int, y: Int, z: Int, state: BlockState) {
            cursor.set(pos.minBlockX() + x, pos.minBlockY() + y, pos.minBlockZ() + z)
            val shape = state.getCollisionShape(level, cursor)
            if (shape.isEmpty) return
            val cache = pieces ?: IdentityHashMap<VoxelShape, List<AABB>>().also { pieces = it }
            val boxes = cache.getOrPut(shape) { shape.collisionBoxes() }
            if (boxes.isEmpty()) return
            val shapes = complex ?: Int2ObjectOpenHashMap<List<AABB>>().also { complex = it }
            shapes.put(x + (y shl 4) + (z shl 8), boxes)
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

    /** 物理线程挂载本版几何后发布，主线程预约只读取此标记。 */
    @Volatile var installed = false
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

    /** 物理线程按已定位的节读取方块快照，空气或已预测崩塌返回 null。 */
    fun stateAt(block: BlockPos): BlockState? {
        val idx = (block.x and 15) + ((block.y and 15) shl 4) + ((block.z and 15) shl 8)
        if (isRemovedAtIndex(idx)) return null
        return states[idx]
    }

    internal fun stateAtIndex(blockLocalIndex: Int): BlockState? {
        if (isRemovedAtIndex(blockLocalIndex)) return null
        return states[blockLocalIndex]
    }

    internal fun hasVoxelDamageAtIndex(blockLocalIndex: Int): Boolean {
        val main = syncedMainHoles
        if (main != null && main.containsKey(blockLocalIndex)) return true
        val pending = pendingPhysicsHoles
        return pending != null && pending.containsKey(blockLocalIndex)
    }

    internal fun isVoxelHoleBitSet(blockLocalIndex: Int, voxelIndex: Int): Boolean {
        val word = voxelIndex ushr 6
        val bit = 1L shl (voxelIndex and 63)
        val mainMask = syncedMainHoles?.get(blockLocalIndex)
        if (mainMask != null && (mainMask[word] and bit) != 0L) return true
        val pendingMask = pendingPhysicsHoles?.get(blockLocalIndex)
        return pendingMask != null && (pendingMask[word] and bit) != 0L
    }

    internal fun getSyncedMainMask(blockLocalIndex: Int): LongArray? = syncedMainHoles?.get(blockLocalIndex)

    internal fun getPendingPhysicsMask(blockLocalIndex: Int): LongArray? = pendingPhysicsHoles?.get(blockLocalIndex)

    internal fun mergePendingPhysicsCarve(
        blockLocalIndex: Int,
        deltaMask: LongArray,
        originalSolid: LongArray
    ): Int {
        val mainMask = syncedMainHoles?.get(blockLocalIndex)
        var pendingMap = pendingPhysicsHoles
        var pendingMask = pendingMap?.get(blockLocalIndex)
        var newlyCarved = 0
        for (w in 0 until VoxelMath.WORD_COUNT) {
            val effective = deltaMask[w] and originalSolid[w]
            if (effective == 0L) continue
            val existing = (mainMask?.get(w) ?: 0L) or (pendingMask?.get(w) ?: 0L)
            val added = effective and existing.inv()
            if (added != 0L) {
                if (pendingMap == null) {
                    pendingMap = Int2ObjectOpenHashMap()
                    pendingPhysicsHoles = pendingMap
                }
                if (pendingMask == null) {
                    pendingMask = LongArray(VoxelMath.WORD_COUNT)
                    pendingMap.put(blockLocalIndex, pendingMask)
                }
                pendingMask[w] = pendingMask[w] or added
                newlyCarved += java.lang.Long.bitCount(added)
            }
        }
        return newlyCarved
    }

    internal fun markRemovedAtIndex(blockLocalIndex: Int) {
        val removed = removedBlocks ?: IntOpenHashSet(4).also { removedBlocks = it }
        removed.add(blockLocalIndex)
    }

    internal fun isRemovedAtIndex(blockLocalIndex: Int): Boolean {
        val removed = removedBlocks
        return removed != null && removed.contains(blockLocalIndex)
    }

    internal fun hasPendingPhysicsEdits(): Boolean {
        val pending = pendingPhysicsHoles
        if (pending != null && !pending.isEmpty()) return true
        val removed = removedBlocks
        return removed != null && !removed.isEmpty()
    }

    /** 主线程空闲窗口：替换权威空洞快照并清空上一帧物理预测累积。 */
    internal fun replaceSyncedMainHoles(newMainHoles: Int2ObjectOpenHashMap<LongArray>?) {
        syncedMainHoles = newMainHoles
        pendingPhysicsHoles?.clear()
        removedBlocks?.clear()
    }

    /**
     * 物理线程首次查询时将半格合并盒投影到 32×32 列，每列一个整数，低位对应节底。
     * 只取目标方块的两层，避免竖向合并把上方方块的顶高算到当前方块。
     */
    fun collisionTop(x: Int, y: Int, z: Int, dx: Double, dz: Double): Double {
        val lx = x and 15
        val ly = y and 15
        val lz = z and 15
        val index = lx + (ly shl 4) + (lz shl 8)
        if (states[index] == null) return Double.NaN
        complex?.get(index)?.let { return it.collisionTop(dx, y, dz) }
        if (merged.isEmpty()) return Double.NaN
        val grid = columns ?: IntArray(32 * 32).also { data ->
            for (box in merged) {
                val bits = (-1 shl box.minHy) and (-1 ushr (32 - box.maxHy))
                for (hz in box.minHz until box.maxHz) for (hx in box.minHx until box.maxHx) {
                    val column = hx + (hz shl 5)
                    data[column] = data[column] or bits
                }
            }
            columns = data
        }
        val hx = (lx shl 1) + if (dx >= 0.5) 1 else 0
        val hz = (lz shl 1) + if (dz >= 0.5) 1 else 0
        return when ((grid[hx + (hz shl 5)] ushr (ly shl 1)) and 3) {
            0 -> Double.NaN
            1 -> y + 0.5
            else -> y + 1.0
        }
    }

    /** 物理线程按节中心组装非空碰撞形状，子盒共享所属维度的形状池。 */
    fun shape(manager: BlockShapeManager): CompoundCollisionShape {
        val result = CompoundCollisionShape(merged.size + (complex?.size ?: 0))
        for (box in merged) {
            result.addChildShape(box.toCollisionShape(manager), box.centerX, box.centerY, box.centerZ)
        }
        val shapes = complex ?: return result
        for (entry in shapes.int2ObjectEntrySet()) {
            val key = entry.intKey
            val x = (key and 15) - 8
            val y = ((key shr 4) and 15) - 8
            val z = (key shr 8) - 8
            val pieces = entry.value
            for (i in pieces.indices) {
                val box = pieces[i]
                val child = manager.getOrCreateBoxShape(box.xsize.toFloat() / 2, box.ysize.toFloat() / 2, box.zsize.toFloat() / 2)
                result.addChildShape(child, (x + (box.minX + box.maxX) / 2).toFloat(),
                    (y + (box.minY + box.maxY) / 2).toFloat(), (z + (box.minZ + box.maxZ) / 2).toFloat())
            }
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
) : PlatformSurface() {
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

    init {
        bodyBounds = body.collisionShape.localBounds(geometry.center)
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

    /** 物理线程优先复用当前节，跨节时按存储坐标定位并核对平台身份。 */
    @JvmSynthetic
    internal fun geometryAt(x: Int, y: Int, z: Int): PlatformGeometry? {
        val sx = x shr 4
        val sy = y shr 4
        val sz = z shr 4
        if (sx == sectionPos.x() && sy == sectionPos.y() && sz == sectionPos.z()) return geometry
        return physicsLevel.platformTerrain?.geometryAt(frame, sx, sy, sz)
    }

    override fun stateAt(block: BlockPos): BlockState? =
        geometryAt(block.x, block.y, block.z)?.stateAt(block)

    override fun collisionTop(x: Double, y: Int, z: Double): Double {
        if (!x.isFinite() || !z.isFinite()) return Double.NaN
        val bx = floor(x).toInt()
        val bz = floor(z).toInt()
        val target = geometryAt(bx, y, bz) ?: return Double.NaN
        return target.collisionTop(bx, y, bz, x - bx, z - bz)
    }
}
