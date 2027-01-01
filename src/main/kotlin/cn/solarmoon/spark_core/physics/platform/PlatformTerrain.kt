package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.api.physicsLevelOrNull
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.BlockMerger
import cn.solarmoon.spark_core.util.TaskSubmitOffice
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.objects.PhysicsRigidBody
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.AABB

/**
 * 服务端主线程一次入场使用一张预约。范围固定，续期和查询均直接使用本对象。
 * 到期或释放后不可复用，不持有平台实例、区块或物理刚体。
 */
class PlatformTerrainTicket internal constructor(
    level: ServerLevel,
    @get:JvmSynthetic internal val bounds: AABB,
    holdGameTicks: Int
) {
    private var deadline = level.gameTime + holdGameTicks
    private var owner: ServerLevel? = level
    @get:JvmSynthetic internal val required = ArrayList<SectionPos>()
    @get:JvmSynthetic @set:JvmSynthetic internal var sampled = false

    /** 主线程确认预约有效，到期或卸载时切断对维度的引用。 */
    private fun currentLevel(): ServerLevel? {
        val level = owner ?: return null
        check(level.server.isSameThread) { "地形预约须在服务端主线程使用" }
        if (level.gameTime <= deadline && !(level as TaskSubmitOffice).isTaskOfficeClosed) return level
        release()
        return null
    }

    /** 主线程检查期限。预约覆盖登记时刻和随后的指定数量游戏刻，释放后立即失效。 */
    fun isExpired(): Boolean = currentLevel() == null

    /**
     * 主线程检查最近一次采样的甲板以及相交的 Create 装置，不延长期限。
     * @return 已挂载或无须挂载时为 true，过期、释放、采样失败或等待安装时为 false
     */
    fun isReady(): Boolean {
        val level = currentLevel() ?: return false
        val physics = level.physicsLevelOrNull ?: return !MovingPlatforms.isAvailable()
        if (physics.platformTerrain?.ready(this) == false) return false
        val views = MovingPlatforms.contraptions?.get(level) ?: return true
        for (view in views.values) {
            if (view.bounds.intersects(bounds) && (view.frame == null || !view.installed.get())) return false
        }
        return true
    }

    /**
     * 主线程将有效期延长至两个期限中较晚者，保留已完成的采样。
     * @param holdGameTicks 从当前时刻起保留的游戏刻数，必须为正
     * @return 预约仍有效时为 true，已失效时为 false
     */
    fun renew(holdGameTicks: Int): Boolean {
        require(holdGameTicks > 0) { "预约游戏刻数必须为正" }
        val level = currentLevel() ?: return false
        deadline = maxOf(deadline, level.gameTime + holdGameTicks)
        return true
    }

    /** 主线程释放本次预约。重复释放安全，其他预约及刚体的需求独立保留。 */
    fun release() {
        val level = owner ?: return
        check(level.server.isSameThread) { "地形预约须在服务端主线程使用" }
        owner = null
        required.clear()
    }
}

/**
 * 每个服务端物理世界持有一份。主线程仅在 requestStep 空闲窗口采样，物理线程只读本轮快照。
 * 引擎实例与区块引用留在主线程，刚体表由物理线程独占。重启时与物理世界一起释放。
 */
internal class PlatformTerrain(
    private val physics: PhysicsLevel,
    private val level: ServerLevel,
    private val source: PlatformSource,
    contactScale: Double
) {
    private val merger = BlockMerger(physics)
    private val instances = HashMap<String, Any>()
    private val blocks = HashMap<SectionPos, LevelChunkSection>()
    private val geometry = HashMap<SectionPos, PlatformGeometry>()
    private var frames = emptyMap<String, PlatformFrame>()
    private val previous = HashMap<String, PlatformFrame>()
    private val poses = HashMap<String, PlatformFrame>()
    private var lastTick = Long.MIN_VALUE

    private val sections = Long2ObjectOpenHashMap<PlatformSection>()

    private val reservations = ArrayList<PlatformTerrainTicket>()
    private val dirtyVoxelSections = java.util.concurrent.ConcurrentHashMap.newKeySet<SectionPos>()

    /** 主线程登记一次入场需求。各预约独立到期，重叠节共用采样与建形。 */
    fun schedule(ticket: PlatformTerrainTicket) {
        reservations.add(ticket)
    }

    /** 主线程核对采样范围、失效通知及每节的物理挂载状态。 */
    fun ready(request: PlatformTerrainTicket): Boolean {
        if (!request.sampled) return false
        for (i in request.required.indices) {
            val pos = request.required[i]
            if (!blocks.containsKey(pos) || geometry[pos]?.installed != true) return false
        }
        return true
    }

    /** 物理线程用打包的节坐标查询在场节，拒绝相邻船厂或地块的碰撞体。 */
    fun geometryAt(frame: PlatformFrame, x: Int, y: Int, z: Int): PlatformGeometry? {
        val section = sections.get(SectionPos.asLong(x, y, z)) ?: return null
        val pos = section.sectionPos
        if (x != pos.x() || y != pos.y() || z != pos.z() || !section.frame.samePlatform(frame)) return null
        return section.geometry
    }

    val reactions = if (contactScale > 0.0) PlatformReactions(contactScale) else null
    private var unregister: (() -> Unit)? = null

    init {
        reactions?.applySafely { unregister = source.listen(level, reactions) }
    }

    /**
     * 主线程按地形变更通知失效本节及邻接节，覆盖跨边界的动态形状。
     * @param pos 发生变化的方块存储节
     */
    fun invalidate(pos: SectionPos) {
        if (blocks.isEmpty()) return
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
            blocks.remove(SectionPos.of(pos.x() + dx, pos.y() + dy, pos.z() + dz))
        }
    }

    /**
     * 主线程登记仅发生微体素空洞变化（未改变 2×2×2 碰撞体）的平台存储节，下轮空闲窗口刷新空洞快照。
     * @param pos 发生微体素损伤或恢复的存储节
     */
    fun invalidateVoxelDamage(pos: SectionPos) {
        if (geometry.isEmpty()) return
        if (geometry.containsKey(pos)) {
            dirtyVoxelSections.add(pos)
        }
    }

    /**
     * 主线程核对反馈目标，阻止同一标识的替代实例收到上一实例的冲量。
     * @param id 平台在本维度的标识
     * @param instance 回调取得的平台实例
     * @return 仅本轮采样过的相同实例返回 true
     */
    fun owns(id: String, instance: Any) = instances[id] === instance

    /**
     * 主线程在每轮物理调度前收集刚体附近已加载的平台节。只对预取区限流，接触区立即构建。
     * @param bounds 地形激活世界包围盒，单位为格
     */
    fun collect(bounds: List<AABB>) {
        if (reservations.isNotEmpty()) {
            reservations.removeIf { it.isExpired() }
            for (request in reservations) {
                request.required.clear()
                request.sampled = false
            }
        }
        if (bounds.isEmpty() && frames.isEmpty() && reservations.isEmpty()) return
        previous.clear()
        val next = HashMap<String, PlatformFrame>()
        // 有预约时按登记顺序分配预取预算。实际接触区始终豁免，重叠节只构建一次。
        val wanted = if (reservations.isEmpty()) HashMap<SectionPos, LevelChunkSection>() else LinkedHashMap()
        val ids = HashMap<SectionPos, String>()
        val urgent = HashSet<SectionPos>()
        val replaced = HashSet<String>()
        val continuous = level.gameTime == lastTick + 1L
        lastTick = level.gameTime
        if (MovingPlatforms.source === source && physics.world.isOverlapFilterEnabled) {
            val sweeps = HashMap<SectionPos, AABB>()
            for (box in bounds) {
                if (!box.size.isFinite()) continue
                val center = box.center
                val bucket = SectionPos.of(net.minecraft.core.BlockPos.containing(center))
                sweeps.merge(bucket, box, AABB::minmax)
            }
            // 车辆入场前的预约与刚体扫掠共享候选节、缓存及构建预算。
            fun gather(box: AABB, request: PlatformTerrainTicket?) {
                val query = if (request == null) box.inflate(12.0) else box
                val views = MovingPlatforms.guarded { source.intersecting(level, query, strict = request != null) } ?: return
                request?.sampled = true
                for (view in views) {
                    val frame = view.frame
                    val id = frame.id
                    if (next.putIfAbsent(id, frame) == null) {
                        val old = frames[id]
                        if (instances.put(id, view.instance) !== view.instance) replaced.add(id)
                        else if (continuous && old != null && frame.continuousFrom(old)) previous[id] = old
                    }
                    val nearby = if (request == null) frame.localBounds(box.inflate(1.0)) else null
                    val area = if (request != null) frame.localBounds(box) else {
                        val motion = frame.velocityAt(box.center).scale(-0.15)
                        frame.localBounds(box.inflate(3.0).expandTowards(motion))
                    }
                    // 预约的世界尺寸已受限。单位旋转后的局部投影上界为世界盒对角线。
                    if (!area.size.isFinite() || (request == null && maxOf(area.xsize, area.ysize, area.zsize) > 256.0)) {
                        request?.sampled = false
                        continue
                    }
                    val lo = SectionPos.of(net.minecraft.core.BlockPos.containing(area.minX, area.minY, area.minZ))
                    val hi = SectionPos.of(net.minecraft.core.BlockPos.containing(area.maxX, area.maxY, area.maxZ))
                    for (x in lo.x()..hi.x()) for (z in lo.z()..hi.z()) {
                        var resolved = false
                        val chunk = MovingPlatforms.guarded {
                            val loaded = view.chunk(x, z)
                            resolved = true // Sable 的空槽可以是地块内的空洞。
                            loaded
                        }
                        if (!resolved) request?.sampled = false
                        if (chunk == null) continue
                        for (y in maxOf(lo.y(), level.minSection)..minOf(hi.y(), level.maxSection - 1)) {
                            val section = chunk.getSection(level.getSectionIndexFromSectionY(y))
                            if (section.hasOnlyAir()) continue
                            val pos = SectionPos.of(x, y, z)
                            wanted[pos] = section
                            ids[pos] = id
                            request?.required?.add(pos)
                            if (nearby != null && nearby.intersects(x * 16.0, y * 16.0, z * 16.0, x * 16.0 + 16, y * 16.0 + 16, z * 16.0 + 16)) {
                                urgent.add(pos)
                            }
                        }
                    }
                }
            }
            for (request in reservations) gather(request.bounds, request)
            for (box in sweeps.values) gather(box, null)
        }
        blocks.keys.retainAll(wanted.keys)
        geometry.keys.retainAll(wanted.keys)
        dirtyVoxelSections.retainAll(geometry.keys)
        var prefetched = 0
        for ((pos, section) in wanted) {
            val id = ids.getValue(pos)
            val shape = geometry[pos]
            val reusable = shape != null && blocks[pos] === section && shape.id == id && id !in replaced
            if (!reusable) geometry.remove(pos)
            if (!reusable && pos !in urgent && prefetched++ >= 6) continue
            try {
                if (reusable && shape.matchesSlice(section)) {
                    if (dirtyVoxelSections.remove(pos) || shape.hasPendingPhysicsEdits()) {
                        shape.replaceSyncedMainHoles(VoxelCarveCollector.copySectionHoleMasks(level, pos))
                    }
                    continue
                }
                dirtyVoxelSections.remove(pos)
                geometry[pos] = PlatformGeometry(id, pos, level, section, merger)
                blocks[pos] = section
            } catch (error: Exception) {
                retry(pos, id, error)
            } catch (error: LinkageError) {
                retry(pos, id, error)
            }
        }
        if (previous.size != frames.size) reactions?.retain(previous.keys)
        instances.keys.retainAll(next.keys)
        poses.keys.retainAll(next.keys)
        frames = next
    }

    /** 主线程对局部采样故障限频，后续游戏刻继续采样。 */
    private fun retry(pos: SectionPos, id: String, error: Throwable) {
        geometry.remove(pos)
        blocks.remove(pos)
        val reason = if (error is LinkageError) "地形采集接口链接" else "地形采集"
        MovingPlatforms.warn(reason, "平台 $id 节 $pos 将在下轮重试", error)
    }

    /**
     * 物理线程在 Bullet 预步回调中同步代理。首步处理几何和实例变化，各子步都显式写入速度。
     * @param index 从零计的当前子步
     * @param count 本轮实际子步总数，至少为 1
     */
    fun beforeStep(index: Int, count: Int) {
        if (index == 0) {
            sections.values.removeIf { section ->
                val stale = geometry[section.sectionPos] !== section.geometry
                if (stale) {
                    physics.world.detachBody(section.body)
                }
                stale
            }
        }
        if (geometry.isEmpty()) return
        val fraction = (index + 1.0) / count
        // 同一平台的各节共用一份子步位姿，末步直接复用目标快照。
        val current = if (index + 1 == count || previous.isEmpty()) frames else {
            for ((id, frame) in frames) poses[id] = previous[id]?.let { frame.interpolate(it, fraction) } ?: frame
            poses
        }
        for ((pos, shape) in geometry) {
            if (shape.empty) {
                if (index == 0) shape.installed = true
                continue
            }
            val target = frames.getValue(shape.id)
            val pose = current.getValue(shape.id)
            val key = pos.asLong()
            val section = sections.get(key) ?: PlatformSection(physics, shape, pose).also { sections.put(key, it) }
            section.move(pose, target)
            if (!section.body.isInWorld) {
                physics.world.attachBody(section.body)
                shape.installed = section.body.isInWorld
            }
        }
    }

    /** 主线程在物理线程空闲或退出后解除监听。刚体由下一预步或物理空间销毁流程回收。 */
    fun stop() {
        unregister?.let { release ->
            try {
                release()
            } catch (error: LinkageError) {
                MovingPlatforms.warn("反馈 API 链接", error.message, error)
            } catch (error: Exception) {
                MovingPlatforms.warn("反馈监听解绑", error.message, error)
            }
        }
        unregister = null
        reactions?.clear()
        for (request in reservations) request.release()
        reservations.clear()
        instances.clear()
        blocks.clear()
        geometry.clear()
        dirtyVoxelSections.clear()
        previous.clear()
        poses.clear()
        frames = emptyMap()
    }

    companion object {
        /**
         * 主线程空闲窗口筛选采样范围，物理线程过滤碰撞对。仅允许请求地形响应的动态刚体。
         * @param other 另一侧碰撞对象
         * @return 地形掩码与宿主均允许时返回 true
         */
        fun accepts(other: PhysicsCollisionObject): Boolean {
            if (other !is PhysicsRigidBody || !other.isDynamic || !other.isContactResponse) return false
            val mask = other.collideWithGroups
            if (mask and CollisionGroups.TERRAIN == 0) return false
            return other.owner?.acceptsMovingTerrain(other) != false
        }
    }
}
