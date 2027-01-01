package cn.solarmoon.spark_core.physics.platform

import com.jme3.bullet.collision.ManifoldPoints
import com.jme3.bullet.collision.PhysicsCollisionObject
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Vector3d

/** 每个有移动接触面的物理空间独占。物理线程根据求解后的流形选取支撑。 */
internal class PlatformContacts {
    val wetness = PlatformWetness()
    private val direction = Vector3f()
    private val point = Vec3d()
    /** 保存求解时的位姿，保证下一预步移动地形后仍可读取上一子步的结果。 */
    private class Support(val surface: PlatformSurface, val weight: Double) {
        val frame = surface.frame
    }
    private val byBody = Long2ObjectOpenHashMap<PlatformSurface>()
    private val transform = Matrix4d()
    private val min = Vector3d()
    private val max = Vector3d()
    private val supports = java.util.IdentityHashMap<PhysicsCollisionObject, Support>()

    /** 物理线程按本空间的原生刚体编号登记接触面。 */
    fun attach(body: PhysicsCollisionObject, surface: PlatformSurface) {
        byBody.put(body.nativeId(), surface)
    }

    /** 物理线程摘除时清理双向索引，返回是否已无移动接触面。 */
    fun detach(body: PhysicsCollisionObject): Boolean {
        supports.remove(body)
        byBody.remove(body.nativeId())?.let(::wakeSupported)
        return byBody.isEmpty()
    }

    /** 物理线程在读取本步接触前清空上一子步的支撑。 */
    fun beginStep() = supports.clear()

    /** 物理线程按原生刚体编号查找已登记的移动接触面，普通刚体返回 null。 */
    fun surface(bodyId: Long): PlatformSurface? = byBody[bodyId]

    /** 物理线程仅检查已挂载的平台刚体，结果中同一平台只保留一个可跨节查询的接触面。 */
    fun intersecting(bounds: AABB, result: MutableList<PlatformSurface>) {
        for (surface in byBody.values) {
            val frame = surface.frame
            // 同一艘船的全部节共享子步快照，命中后跳过相同快照的重复投影。
            if (result.isNotEmpty() && result.last().frame === frame) continue
            frame.worldBounds(surface.bodyBounds, transform, min, max)
            if (!bounds.intersects(min.x, min.y, min.z, max.x, max.y, max.z)) continue
            var i = 0
            while (i < result.size && !result[i].frame.samePlatform(frame)) i++
            if (i == result.size) result.add(surface)
        }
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
     * @param platform 接触的平台表面
     * @param other 对侧碰撞体
     * @param onA 平台是否为流形的 A 侧
     * @param id 本步接触点的原生编号
     * @param reactions 可选的平台反作用力累加器
     */
    fun read(platform: PlatformSurface, other: PhysicsCollisionObject, onA: Boolean, id: Long, reactions: PlatformReactions?) {
        val normal = ManifoldPoints.getAppliedImpulse(id).toDouble()
        if (normal <= 0.0 || !normal.isFinite() || ManifoldPoints.getDistance1(id) > 0.01f) return
        ManifoldPoints.getNormalWorldOnB(id, direction)
        val up = if (onA) -direction.y else direction.y
        val weight = up * normal
        if (up >= 0.5f && weight > (supports[other]?.weight ?: 0.0)) {
            supports[other] = Support(platform, weight)
        }
        if (reactions == null || platform !is PlatformSection || !platform.target.acceptsReactions) return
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
        if (onA) ManifoldPoints.getPositionWorldOnADp(id, point)
        else ManifoldPoints.getPositionWorldOnBDp(id, point)
        val arm = Vec3(point.x, point.y, point.z).subtract(platform.frame.worldPivot)
        reactions.add(platform.target, arm, if (onA) impulse else impulse.scale(-1.0))
    }

    /** 物理线程将当前方向乘以有符号冲量（N·s），返回世界向量。 */
    private fun component(value: Double) = Vec3(direction.x * value, direction.y * value, direction.z * value)
}
