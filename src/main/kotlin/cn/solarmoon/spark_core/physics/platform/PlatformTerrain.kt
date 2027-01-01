package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.BlockMerger
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.objects.PhysicsRigidBody
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.AABB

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
    private var lastTick = Long.MIN_VALUE

    private val sections = HashMap<SectionPos, PlatformSection>()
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
        if (bounds.isEmpty() && frames.isEmpty()) return
        previous.clear()
        val next = HashMap<String, PlatformFrame>()
        val wanted = HashMap<SectionPos, LevelChunkSection>()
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
            for (box in sweeps.values) {
                val views = MovingPlatforms.guarded { source.intersecting(level, box.inflate(12.0)) } ?: continue
                for (view in views) {
                    val frame = view.frame
                    val id = frame.id
                    if (next.putIfAbsent(id, frame) == null) {
                        val old = frames[id]
                        if (instances.put(id, view.instance) !== view.instance) replaced.add(id)
                        else if (continuous && old != null && frame.continuousFrom(old)) previous[id] = old
                    }
                    val nearby = frame.localBounds(box.inflate(1.0))
                    val motion = frame.velocityAt(box.center).scale(-0.15)
                    val area = frame.localBounds(box.inflate(3.0).expandTowards(motion))
                    if (maxOf(area.xsize, area.ysize, area.zsize) > 256.0 || !area.size.isFinite()) continue
                    val lo = SectionPos.of(net.minecraft.core.BlockPos.containing(area.minX, area.minY, area.minZ))
                    val hi = SectionPos.of(net.minecraft.core.BlockPos.containing(area.maxX, area.maxY, area.maxZ))
                    for (x in lo.x()..hi.x()) for (z in lo.z()..hi.z()) {
                        val chunk = MovingPlatforms.guarded { view.chunk(x, z) } ?: continue
                        for (y in maxOf(lo.y(), level.minSection)..minOf(hi.y(), level.maxSection - 1)) {
                            val section = chunk.getSection(level.getSectionIndexFromSectionY(y))
                            if (section.hasOnlyAir()) continue
                            val pos = SectionPos.of(x, y, z)
                            wanted[pos] = section
                            ids[pos] = id
                            if (nearby.intersects(x * 16.0, y * 16.0, z * 16.0, x * 16.0 + 16, y * 16.0 + 16, z * 16.0 + 16)) {
                                urgent.add(pos)
                            }
                        }
                    }
                }
            }
        }
        blocks.keys.retainAll(wanted.keys)
        geometry.keys.retainAll(wanted.keys)
        var prefetched = 0
        for ((pos, section) in wanted) {
            val id = ids.getValue(pos)
            val shape = geometry[pos]
            val reusable = shape != null && blocks[pos] === section && shape.id == id && id !in replaced
            if (!reusable) geometry.remove(pos)
            if (!reusable && pos !in urgent && prefetched++ >= 6) continue
            try {
                if (reusable && shape.matchesSlice(section)) continue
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
            sections.entries.removeIf { (pos, section) ->
                val stale = geometry[pos] !== section.geometry
                if (stale) {
                    physics.world.detachBody(section.body)
                }
                stale
            }
        }
        if (geometry.isEmpty()) return
        val fraction = (index + 1.0) / count
        val poses = frames.mapValues { (id, frame) -> previous[id]?.let { frame.interpolate(it, fraction) } ?: frame }
        for ((pos, shape) in geometry) {
            if (shape.empty) continue
            val target = frames.getValue(shape.id)
            val pose = poses.getValue(shape.id)
            val section = sections.getOrPut(pos) { PlatformSection(physics, shape, pose) }
            section.move(pose, target)
            if (!section.body.isInWorld) {
                physics.world.attachBody(section.body)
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
        instances.clear()
        blocks.clear()
        geometry.clear()
        previous.clear()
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
