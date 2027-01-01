package cn.solarmoon.spark_core.physics.level

import cn.solarmoon.spark_core.physics.platform.MovingPlatforms
import cn.solarmoon.spark_core.physics.platform.PlatformContacts
import cn.solarmoon.spark_core.physics.platform.PlatformReactions
import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.event.NeedsCollisionEvent
import cn.solarmoon.spark_core.event.PhysicsContactEvent
import cn.solarmoon.spark_core.physics.body.ManifoldPoint
import cn.solarmoon.spark_core.physics.body.PhysicsBodyEvent
import cn.solarmoon.spark_core.physics.body.hasSolvedListeners
import cn.solarmoon.spark_core.physics.body.RigidBodyEntity
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.platform.PlatformSection
import cn.solarmoon.spark_core.physics.platform.PlatformTerrain
import cn.solarmoon.spark_core.util.triggerEvent
import com.jme3.bullet.CollisionConfiguration
import com.jme3.bullet.PhysicsSpace
import com.jme3.bullet.SolverMode
import com.jme3.bullet.collision.PersistentManifolds
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.bullet.collision.shapes.CompoundCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.bullet.util.NativeLibrary
import com.jme3.math.Vector3f
import net.minecraftforge.common.MinecraftForge

class PhysicsWorld(val level: PhysicsLevel) : PhysicsSpace(
    PhysicsSpaceBounds.min(),
    PhysicsSpaceBounds.max(),
    BroadphaseType.DBVT, NativeLibrary.countThreads(), CollisionConfiguration(8192, 1)
) {

    /** 使用所属维度主线程创建的快照；读取属性不会初始化空间。 */
    val worldSnapshot: WorldSnapshot
        get() = level.worldSnapshot

    // 三个 getter 返回各自 Map 的只读 values 视图，随对象挂入和摘除实时更新。车辆已包含在刚体中。
    private val collisionObjectViews = arrayOf<Collection<PhysicsCollisionObject>>(
        rigidBodyList, ghostObjectList, characterList
    )

    /** 直接遍历空间成员，不按 nativeId 排序。回调中需要增删对象时应提交到物理任务队列。 */
    internal inline fun forEachCollisionObject(action: (PhysicsCollisionObject) -> Unit) {
        for (view in collisionObjectViews) {
            for (body in view) action(body)
        }
    }

    init {
        setGravity(Vector3f(0f, -9.81f, 0f))
        addTickListener(level)
        // 需要强制更新AABB，否则地形变化时碰撞箱无法正确生效
//        isForceUpdateAllAabbs = false
        this.solverInfo.setMode(
            SolverMode.SIMD
                    or SolverMode.WarmStart
                    or SolverMode.CacheFriendly
                    or SolverMode.CacheDirection
                    or SolverMode.ArticulatedWarmStart
                    or SolverMode.Interleave
        )
    }

    /**
     * 物理线程按动态刚体的地形掩码过滤平台接触。
     * @param pcoA 碰撞对的 A 侧
     * @param pcoB 碰撞对的 B 侧
     * @return 通过预检测和下游事件过滤时为 true
     */
    override fun needsCollision(pcoA: PhysicsCollisionObject, pcoB: PhysicsCollisionObject): Boolean {
        if (pcoA.isStatic && pcoB.isStatic) return false
        val ownerA = pcoA.owner
        val ownerB = pcoB.owner
        if (ownerA is PlatformSection && !PlatformTerrain.accepts(pcoB)) return false
        if (ownerB is PlatformSection && !PlatformTerrain.accepts(pcoA)) return false
        val r = ownerA == null || ownerA != ownerB || pcoA.collideWithOwnerGroups and pcoB.collideWithOwnerGroups != 0
        val event = NeedsCollisionEvent(pcoA, pcoB, r)
        MinecraftForge.EVENT_BUS.post(event)
        return event.shouldCollide
    }

    var pointCount = 0
    var pointProcessed = 0
    var pointConceived = 0

    /** 物理线程每步随 PRE 成员遍历重算，步内入世或订阅可以立即开启。 */
    internal var needsSolvedEvents = false

    /**
     * 物理线程在刚体 POST 前遍历一次流形。平台统计和刚体监听各自筛选同一个接触点。
     * @param platforms 已挂入的移动接触面及其支撑记录，没有平台时为 null
     * @param reactions 接受接触反馈的平台累加器，关闭或暂停时为 null
     */
    internal fun readSolvedContacts(platforms: PlatformContacts?, reactions: PlatformReactions?) {
        val notify = needsSolvedEvents
        if (!notify && platforms == null) return
        platforms?.beginStep()
        for (index in 0 until countManifolds()) {
            val manifold = manifoldIdAt(index)
            val count = PersistentManifolds.countPoints(manifold)
            if (count == 0) continue
            val aId = PersistentManifolds.getBodyAId(manifold)
            val bId = PersistentManifolds.getBodyBId(manifold)
            val onA = platforms?.surface(aId)
            val surface = onA ?: platforms?.surface(bId)
            if (!notify && surface == null) continue
            val a = PhysicsCollisionObject.findInstance(aId) ?: continue
            val b = PhysicsCollisionObject.findInstance(bId) ?: continue
            val sendA = notify && a.hasSolvedListeners
            val sendB = notify && b.hasSolvedListeners
            // 双方休眠时持久流形保留了上次求解的冲量，不能当成本步事件发送。
            val dispatch = (sendA || sendB) && (a.isActive || b.isActive)
            if (surface == null && !dispatch) continue
            if (!a.isContactResponse || !b.isContactResponse) continue
            for (i in 0 until count) {
                val id = PersistentManifolds.getPointId(manifold, i)
                if (surface != null) platforms?.read(surface, if (onA != null) b else a, onA != null, id, reactions)
                if (!dispatch) continue
                val pointA = ManifoldPoint(id, 0, readOnly = true)
                val pointB = ManifoldPoint(id, 1, readOnly = true)
                if (sendA) a.triggerEvent(PhysicsBodyEvent.Collide.Solved(a, b, pointA, pointB))
                if (sendB) b.triggerEvent(PhysicsBodyEvent.Collide.Solved(b, a, pointB, pointA))
            }
        }
    }

    override fun onContactProcessed(
        pcoA: PhysicsCollisionObject,
        pcoB: PhysicsCollisionObject,
        manifoldPointId: Long
    ) {
        pointProcessed++
        val o1Point = ManifoldPoint(manifoldPointId, 0)
        val o2Point = ManifoldPoint(manifoldPointId, 1)

        pcoA.isColliding = true
        pcoA.triggerEvent(PhysicsBodyEvent.Collide.Processed(pcoA, pcoB, o1Point, o2Point))

        pcoB.isColliding = true
        pcoB.triggerEvent(PhysicsBodyEvent.Collide.Processed(pcoB, pcoA, o2Point, o1Point))

        MinecraftForge.EVENT_BUS.post(PhysicsContactEvent.Process(pcoA, pcoB, o1Point, o2Point, manifoldPointId))
    }

    override fun onContactConceived(
        manifoldPointId: Long,
        manifoldId: Long,
        pcoA: PhysicsCollisionObject,
        pcoB: PhysicsCollisionObject
    ): Boolean {
        pointConceived++
//        if (true) return false
        val o1Point = ManifoldPoint(manifoldPointId, 0)
        val o2Point = ManifoldPoint(manifoldPointId, 1)

        pcoA.isColliding = true
        val event1 = PhysicsBodyEvent.Collide.Pre(pcoA, pcoB, o1Point, o2Point, false)
        pcoA.triggerEvent(event1)

        pcoB.isColliding = true
        val event2 = PhysicsBodyEvent.Collide.Pre(pcoB, pcoA, o2Point, o1Point, false)
        pcoB.triggerEvent(event2)
        return !event1.canceled && !event2.canceled
    }

    override fun update(timeInterval: Float, maxSteps: Int, stepFlags: Int) {
        pointConceived = 0
        pointProcessed = 0
        pointCount = 0
        super.update(timeInterval, maxSteps, stepFlags)
//        val manifoldsAfterUpdate = listManifoldIds().iterator()
//        pointCount = 0
//        while (manifoldsAfterUpdate.hasNext()) {
//            pointCount += PersistentManifolds.countPoints(manifoldsAfterUpdate.next())
//        }
//        if (!level.mcLevel.isClientSide && countRigidBodies() > 0 && (pointConceived > 0 || pointCount > 0 || pointProcessed > 0)) {
//            SparkCore.LOGGER.debug("tick: ${level.tickCount} Point Conceived: $pointConceived")
//            SparkCore.LOGGER.debug("tick: ${level.tickCount} Point Processed: $pointProcessed")
//            SparkCore.LOGGER.debug("tick: ${level.tickCount} Point Post     : $pointCount")
//            SparkCore.LOGGER.debug("-------------------------------------------------------")
//        }
    }

    /**
     * 将已有物理对象挂入本空间，保留 owner 与宿主索引。
     * 只在所属物理线程直接执行，不排队、不迁移空间，也不处理约束。
     * 对已挂入本空间的对象重复调用不触发挂入事件。
     *
     * @param body 待挂入的物理对象，不得已属于其他物理空间。
     */
    fun attachBody(body: PhysicsCollisionObject) {
        if (contains(body)) return
        require(!body.isInWorld) { "物理对象已挂入其他空间" }
        addCollisionObject(body)
    }

    /**
     * 将物理对象从本空间摘除，保留 owner 与宿主索引，以便后续重新挂入。
     * 只在所属物理线程直接执行；调用方须先摘除关联约束。
     * 已摘除的对象重复调用无副作用。
     *
     * @param body 待摘除的物理对象，不得属于其他物理空间。
     */
    fun detachBody(body: PhysicsCollisionObject) {
        if (!contains(body)) {
            require(!body.isInWorld) { "物理对象已挂入其他空间" }
            return
        }
        removeCollisionObject(body)
    }

    /**
     * 物理线程在预步刷新装置的 Bullet 碰撞代理，清空按子形状编号缓存的碰撞对。
     * Spark 的宿主、接触面、快照登记和入场事件只参与刚体生命周期。
     * @param body 已挂入本空间的无约束运动学装置
     * @param shape 非空的装置复合形状
     */
    internal fun replaceContraptionShape(body: PhysicsRigidBody, shape: CompoundCollisionShape) {
        MovingPlatforms.surfaceOf(body)?.let { level.platformContacts?.wakeSupported(it) }
        super.removeCollisionObject(body)
        body.collisionShape = shape
        super.addCollisionObject(body)
    }

    /** 物理线程挂入碰撞体并登记其移动接触面。 */
    override fun addCollisionObject(pco: PhysicsCollisionObject) {
        super.addCollisionObject(pco)
        MovingPlatforms.surfaceOf(pco)?.let { surface ->
            val contacts = level.platformContacts ?: PlatformContacts().also { level.platformContacts = it }
            contacts.attach(pco, surface)
        }
        if (pco is PhysicsRigidBody)
            worldSnapshot.markAdd(pco) // 通知 snapshot
        pco.triggerEvent(PhysicsBodyEvent.AddToWorld())
        if (pco.hasSolvedListeners) needsSolvedEvents = true
    }

    /** 物理线程摘除碰撞体并唤醒由该接触面支撑的物体。 */
    override fun removeCollisionObject(pco: PhysicsCollisionObject) {
        super.removeCollisionObject(pco)
        val entity = pco.owner as? RigidBodyEntity
        if (entity != null && entity.body === pco) entity.movingTerrainControlled = false
        if (level.platformContacts?.detach(pco) == true) level.platformContacts = null
        if (pco is PhysicsRigidBody)
            worldSnapshot.markRemove(pco) // 通知 snapshot
    }

}
