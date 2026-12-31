package cn.solarmoon.spark_core.physics.platform

import cn.solarmoon.spark_core.physics.level.PhysicsWorld
import com.jme3.bullet.collision.ManifoldPoints
import com.jme3.bullet.collision.PersistentManifolds
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import net.minecraft.world.phys.Vec3

/** 每个有移动接触面的物理空间独占。物理线程根据求解后的流形选取支撑。 */
internal class PlatformContacts {
    val wetness = PlatformWetness()
    private val direction = Vector3f()
    private val point = Vec3d()
    /** 保存求解时的位姿，保证下一预步移动地形后仍可读取上一子步的结果。 */
    private class Support(val surface: PlatformSurface, val weight: Double) {
        val frame = surface.frame
    }
    private val byBody = HashMap<Long, PlatformSurface>()
    private val supports = java.util.IdentityHashMap<PhysicsCollisionObject, Support>()

    /** 物理线程按本空间的原生刚体编号登记接触面。 */
    fun attach(body: PhysicsCollisionObject, surface: PlatformSurface) {
        byBody[body.nativeId()] = surface
    }

    /** 物理线程摘除时清理双向索引，返回是否已无移动接触面。 */
    fun detach(body: PhysicsCollisionObject): Boolean {
        supports.remove(body)
        byBody.remove(body.nativeId())?.let(::wakeSupported)
        return byBody.isEmpty()
    }

    /**
     * 物理线程在下游 POST 回调前发布支撑面。
     * @param world 本轮物理空间
     * @param reactions 可选的平台反作用力累加器，关闭时跳过切向与力臂计算
     */
    fun afterStep(world: PhysicsWorld, reactions: PlatformReactions?) {
        supports.clear()
        for (manifold in world.listManifoldIds()) read(manifold, reactions)
    }

    /**
     * 物理线程在接触面失效时唤醒由该面承托的刚体，防止休眠物体悬空。
     * @param surface 将要离开物理空间的接触面
     */
    fun wakeSupported(surface: PlatformSurface) {
        supports.entries.removeIf { (body, floor) ->
            if (floor.surface !== surface) return@removeIf false
            if (body.isInWorld) body.activate(true)
            true
        }
    }

    /** 物理线程按对象身份查找支撑，未接触平台时返回 null。 */
    fun support(body: PhysicsCollisionObject): PlatformFrame? = supports[body]?.frame

    /**
     * 物理线程读取已求解的法向及横向冲量。Bullet 报告施加于 A 的冲量，B 侧取反。
     * @param manifold 当前求解步的接触流形
     * @param reactions 可选的平台反作用力累加器
     */
    private fun read(manifold: Long, reactions: PlatformReactions?) {
        val a = PersistentManifolds.getBodyAId(manifold)
        val b = PersistentManifolds.getBodyBId(manifold)
        val onA = byBody[a]
        val platform = onA ?: byBody[b] ?: return
        val other = PhysicsCollisionObject.findInstance(if (onA != null) b else a) ?: return
        if (!other.isContactResponse) return
        val target = (platform as? PlatformSection)?.target?.takeIf { it.acceptsReactions }
        for (i in 0 until PersistentManifolds.countPoints(manifold)) {
            val id = PersistentManifolds.getPointId(manifold, i)
            val normal = ManifoldPoints.getAppliedImpulse(id).toDouble()
            if (normal <= 0.0 || !normal.isFinite() || ManifoldPoints.getDistance1(id) > 0.01f) continue
            ManifoldPoints.getNormalWorldOnB(id, direction)
            val up = if (onA == null) direction.y else -direction.y
            val weight = up * normal
            if (up >= 0.5f && weight > (supports[other]?.weight ?: 0.0)) {
                supports[other] = Support(platform, weight)
            }
            if (reactions == null || target == null) continue
            var impulse = component(normal)
            val first = ManifoldPoints.getAppliedImpulseLateral1(id)
            if (first != 0f) {
                ManifoldPoints.getLateralFrictionDir1(id, direction)
                impulse = impulse.add(component(first.toDouble()))
            }
            val second = ManifoldPoints.getAppliedImpulseLateral2(id)
            if (second != 0f) {
                ManifoldPoints.getLateralFrictionDir2(id, direction)
                impulse = impulse.add(component(second.toDouble()))
            }
            if (onA != null) ManifoldPoints.getPositionWorldOnADp(id, point)
            else ManifoldPoints.getPositionWorldOnBDp(id, point)
            val arm = Vec3(point.x, point.y, point.z).subtract(platform.frame.worldPivot)
            reactions.add(target, arm, if (onA != null) impulse else impulse.scale(-1.0))
        }
    }

    /** 物理线程将当前方向乘以有符号冲量（N·s），返回世界向量。 */
    private fun component(value: Double) = Vec3(direction.x * value, direction.y * value, direction.z * value)
}
