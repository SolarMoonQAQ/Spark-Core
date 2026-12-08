package cn.solarmoon.spark_core.physics.level

import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.query.QueryBroadphase
import cn.solarmoon.spark_core.physics.query.QueryIndexMode
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.PhysicsRayTestResult
import com.jme3.bullet.collision.PhysicsSweepTestResult
import com.jme3.bullet.collision.shapes.ConvexShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Transform
import com.jme3.math.Vector3f
import com.simsilica.mathd.Quatd
import com.simsilica.mathd.Vec3d
import net.minecraft.world.phys.AABB
import java.util.concurrent.ConcurrentHashMap

/**
 * 只读物理快照世界。
 *
 * 由维度主线程创建、更新、销毁并执行 rayTest / sweepTest / contactTest。
 * 成员仅由 [syncStructure] 同步；调用方不得使用继承的增删接口直接改动快照。
 * `contactTest` 的查询对象无需加入快照。
 *
 * 特性：
 * - 不参与物理积分
 * - 不触发任何 PhysicsBodyEvent
 * - 不触发 owner setter
 * - 不复制 shape；参与索引的形状（含复合子形状）一旦发布就不再原地修改
 * - 结构稳定，增量同步
 */
class WorldSnapshot internal constructor() : PhysicsSpace(
    PhysicsSpaceBounds.min(),
    PhysicsSpaceBounds.max(),
    BroadphaseType.DBVT, 1
) {
    constructor(@Suppress("UNUSED_PARAMETER") world: PhysicsWorld) : this()

    private val queryBroadphase = QueryBroadphase().apply {
        setIndexMode(CollisionGroups.PHYSICS_BODY, QueryIndexMode.ARRAY)
    }

    /**
     * 设置单个碰撞组的索引模式，仅在首次同步位姿前配置，不影响 Bullet 中的可见性。
     * 需要原地修改形状、缩放或边距的碰撞组必须用 NONE；索引组运行时换形应替换整个形状，
     * 新形状会随下一次快照同步生效。
     *
     * @param group 单比特碰撞组，不接受多组掩码
     * @param mode 该组的索引模式；默认仅 PHYSICS_BODY 使用 ARRAY，其他组为 NONE
     */
    fun setQueryIndexMode(group: Int, mode: QueryIndexMode) {
        queryBroadphase.setIndexMode(group, mode)
    }

    /**
     * 判断是否能跳过给定范围内的物理查询。仅在所选各组都可判空时返回 true；
     * false 表示可能有候选或索引不完整，不代表已经命中。
     * 批量使用时，范围必须包含所有射线或扫掠形状沿途占据的空间及其必要余量。
     *
     * @param bounds 查询范围（物理空间坐标，闭区间）
     * @param includeGroups 对象所属碰撞组的位掩码；0 始终可跳过
     * @return 能确认范围内没有所选组的候选时为 true
     */
    fun canSkip(bounds: AABB, includeGroups: Int): Boolean = queryBroadphase.canSkip(bounds, includeGroups)

    override fun destroy() {
        reset()
    }

    /** 实时世界停止后由主线程清空代理和索引数据，保留空间及已配置的碰撞组。 */
    internal fun reset() {
        queryBroadphase.clear()
        snapshotMap.clear()
        trackedBodies.clear()
        structureDirty = false
        super.destroy()
    }

    override fun rayTest(from: Vector3f, to: Vector3f, includeGroups: Int,
                         results: MutableList<PhysicsRayTestResult>): MutableList<PhysicsRayTestResult> {
        if (!queryBroadphase.canSkipRay(from, to, includeGroups))
            return super.rayTest(from, to, includeGroups, results)
        results.clear()
        return results
    }

    override fun sweepTest(shape: ConvexShape, start: Transform, end: Transform, includeGroups: Int,
                           results: MutableList<PhysicsSweepTestResult>, allowedCcdPenetration: Float): MutableList<PhysicsSweepTestResult> {
        if (!queryBroadphase.canSkipSweep(shape, start, end, includeGroups, allowedCcdPenetration))
            return super.sweepTest(shape, start, end, includeGroups, results, allowedCcdPenetration)
        results.clear()
        return results
    }

    // 仅在原有 native 更新也完成后，查询才可消费刚生成的数组。
    override fun update(timeInterval: Float, maxSteps: Int, stepFlags: Int) {
        queryBroadphase.publishAfter { super.update(timeInterval, maxSteps, stepFlags) }
    }

    /**
     * 主世界 PCO -> 快照 PCO 映射
     */
    private val snapshotMap =
        ConcurrentHashMap<PhysicsRigidBody, PhysicsRigidBody>()

    /**
     * 当前已注册的主世界刚体集合
     */
    private val trackedBodies =
        HashSet<PhysicsRigidBody>()

    /**
     * 标记结构是否变更
     */
    @Volatile
    var structureDirty = false
        private set

    /**
     * 标记需要新增一个刚体
     */
    fun markAdd(pco: PhysicsRigidBody) {
        if (pco.collisionGroup in CollisionGroups.SNAPSHOT_TRACKED) {
            trackedBodies.add(pco)
            structureDirty = true
        }
    }

    /**
     * 标记需要移除一个刚体
     */
    fun markRemove(pco: PhysicsRigidBody) {
        trackedBodies.remove(pco)
        structureDirty = true
    }

    /**
     * 收集包围盒与给定查询盒相交的快照刚体（主线程）。
     *
     * 等价于 `contactTest` 的宽相候选集（AABB 相交），但**不跑窄相**，
     * 供爆炸等主线程订阅者做粗筛：先用纯 Java 算术排除够不到任何刚体的射线，
     * 只有通过粗筛的射线才进入 `rayTest`。
     *
     * @param min    查询盒最小角（物理空间坐标，闭区间）
     * @param max    查询盒最大角（物理空间坐标，闭区间）
     * @param out    结果列表，调用时会被清空并填充相交的快照刚体
     */
    fun collectBodiesInAabb(min: Vector3f, max: Vector3f, out: MutableList<PhysicsRigidBody>) {
        out.clear()
        val tmpMin = Vector3f()
        val tmpMax = Vector3f()
        for (snap in snapshotMap.values) {
            val bb = snap.boundingBox(null)
            bb.getMin(tmpMin)
            bb.getMax(tmpMax)
            if (tmpMax.x >= min.x && tmpMin.x <= max.x &&
                tmpMax.y >= min.y && tmpMin.y <= max.y &&
                tmpMax.z >= min.z && tmpMin.z <= max.z
            ) {
                out.add(snap)
            }
        }
    }

    /**
     * 同步结构（只在 dirty 时执行）
     *
     * 必须在物理线程停止期间调用
     */
    fun syncStructure() {
        if (!structureDirty) return
        queryBroadphase.invalidate()

        // 1️⃣ 删除已经不存在的
        val iterator = snapshotMap.entries.iterator()
        while (iterator.hasNext()) {
            val (main, snap) = iterator.next()
            if (!trackedBodies.contains(main)) {
                removeCollisionObject(snap)
                iterator.remove()
            }
        }

        // 2️⃣ 添加新增的
        for (main in trackedBodies) {
            if (!snapshotMap.containsKey(main)) {
                val snap = createSnapshotObject(main)
                snapshotMap[main] = snap
                addCollisionObject(snap)
            }
        }

        structureDirty = false
    }

    /**
     * 同步 transform（每 tick 调用）
     */
    fun syncTransform() = queryBroadphase.prepare {
        for ((main, snap) in snapshotMap) {
            // 换形与位姿在同次快照生效，旧快照仍引用原形状。
            if (snap.collisionShape !== main.collisionShape) {
                snap.collisionShape = main.collisionShape
            }
            val syncedOrigin = if (main.isStatic) null else syncPose(main, snap)
            queryBroadphase.add(snap, syncedOrigin)
        }
    }

    // 复用的临时对象，避免每 tick 每刚体额外产生垃圾
    private val poseLocationScratch = Vec3d()
    private val poseRotationScratch = Quatd()
    private val poseScaleScratch = Vector3f()

    /**
     * 把一个主世界刚体的位姿同步到它的快照刚体。
     *
     * 位置与姿态走**双精度**入口（决策 D4）：快照自身也是刚体，装在 Dp native 上时其 DBVT 里的
     * AABB 由 double 计算，写入时若走 float 会把这份精度白白丢掉。
     * 注意查询链路的 Java 侧入参仍然是 float（决策 D10），这里只是不额外损失。
     *
     * 缩放没有 Dp 写入入口，且快照与主刚体**共享同一个 shape**，保持 float 与原逻辑一致。
     */
    private fun syncPose(main: PhysicsRigidBody, snap: PhysicsRigidBody): Vec3d {
        main.getPhysicsLocationDp(poseLocationScratch)
        main.getPhysicsRotationDp(poseRotationScratch)
        main.getScale(poseScaleScratch)
        snap.setPhysicsLocationDp(poseLocationScratch)
        snap.setPhysicsRotationDp(poseRotationScratch)
        snap.setPhysicsScale(poseScaleScratch)
        return poseLocationScratch
    }

    /**
     * 创建快照刚体
     *
     * ⚠ 不调用 owner setter
     * ⚠ 不触发事件
     * ⚠ 共享 shape
     */
    private fun createSnapshotObject(main: PhysicsRigidBody): PhysicsRigidBody {
        // 共享 shape（不 clone）
        val snap = PhysicsRigidBody(main.collisionShape)
        snap.isKinematic = true
        // 直接写 userObject，用于查找owner
        snap.userObject = main.userObject
        // 同步碰撞组
        snap.collisionGroup = main.collisionGroup
        snap.collideWithGroups = main.collideWithGroups

        // 初始 transform
        syncPose(main, snap)
        return snap
    }

    override fun needsCollision(pcoA: PhysicsCollisionObject?, pcoB: PhysicsCollisionObject?): Boolean {
        return false // 不需要碰撞处理
    }
}
