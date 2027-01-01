package cn.solarmoon.spark_core.physics.body

import com.jme3.bullet.collision.ManifoldPoints
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d

/**
 * 物理线程在当前接触回调内借用的单侧流形点。法线指向该侧外部。
 * 两个切向基向量与冲量标量沿用 Bullet 的 A 侧约定，订阅方受力用 Solved.getImpulseOnSelf。
 */
open class ReadOnlyManifoldPoint internal constructor(
    @get:JvmSynthetic internal val nativeId: Long,
    index: Int
) {
    private val side = index.toByte()
    val index: Int get() = side.toInt()

    val appliedImpulse: Float
        get() = ManifoldPoints.getAppliedImpulse(nativeId)

    val appliedImpulseLateral1: Float
        get() = ManifoldPoints.getAppliedImpulseLateral1(nativeId)

    val appliedImpulseLateral2: Float
        get() = ManifoldPoints.getAppliedImpulseLateral2(nativeId)

    val combinedFriction: Float
        get() = ManifoldPoints.getCombinedFriction(nativeId)

    val combinedRestitution: Float
        get() = ManifoldPoints.getCombinedRestitution(nativeId)

    val combinedRollingFriction: Float
        get() = ManifoldPoints.getCombinedRollingFriction(nativeId)

    val combinedSpinningFriction: Float
        get() = ManifoldPoints.getCombinedSpinningFriction(nativeId)

    val contactMotion1: Float
        get() = ManifoldPoints.getContactMotion1(nativeId)

    val contactMotion2: Float
        get() = ManifoldPoints.getContactMotion2(nativeId)

    val distance: Float
        get() = ManifoldPoints.getDistance1(nativeId)

    val flags: Int
        get() = ManifoldPoints.getFlags(nativeId)

    val triangleIndex: Int
        get() = if (index == 0) ManifoldPoints.getIndex0(nativeId) else ManifoldPoints.getIndex1(nativeId)

    val partId: Int
        get() = if (index == 0) ManifoldPoints.getPartId0(nativeId) else ManifoldPoints.getPartId1(nativeId)

    val lifeTime: Int
        get() = ManifoldPoints.getLifeTime(nativeId)

    fun getLateralFrictionDir1(storeVector: Vector3f = Vector3f()): Vector3f {
        ManifoldPoints.getLateralFrictionDir1(nativeId, storeVector)
        return storeVector
    }

    fun getLateralFrictionDir2(storeVector: Vector3f = Vector3f()): Vector3f {
        ManifoldPoints.getLateralFrictionDir2(nativeId, storeVector)
        return storeVector
    }

    fun getLocalPoint(storeVector: Vector3f = Vector3f()): Vector3f {
        if (index == 0) {
            ManifoldPoints.getLocalPointA(nativeId, storeVector)
        } else {
            ManifoldPoints.getLocalPointB(nativeId, storeVector)
        }
        return storeVector
    }

    fun getNormalWorld(storeVector: Vector3f = Vector3f()): Vector3f {
        ManifoldPoints.getNormalWorldOnB(nativeId, storeVector)
        if (index == 0) { //转化为物体A的接触法线
            storeVector.multLocal(-1f)
        }
        return storeVector
    }

    fun getPositionWorld(storeVector: Vector3f = Vector3f()): Vector3f {
        if (index == 0) {
            ManifoldPoints.getPositionWorldOnA(nativeId, storeVector)
        } else {
            ManifoldPoints.getPositionWorldOnB(nativeId, storeVector)
        }
        return storeVector
    }

    fun getPositionWorldDp(storeVector: Vec3d = Vec3d()): Vec3d {
        if (index == 0) {
            ManifoldPoints.getPositionWorldOnADp(nativeId, storeVector)
        } else {
            ManifoldPoints.getPositionWorldOnBDp(nativeId, storeVector)
        }
        return storeVector
    }
}

/** 物理线程的求解前接触点。求解后即使强制转型也禁止写入。 */
class ManifoldPoint internal constructor(
    id: Long,
    index: Int,
    private val readOnly: Boolean
) : ReadOnlyManifoldPoint(id, index) {
    constructor(id: Long, index: Int) : this(id, index, false)

    val id: Long get() = nativeId

    /** 物理线程在求解前可写入流形。求解后写入会污染另一侧的读数和后续步的热启动。 */
    private val writableId: Long
        get() {
            check(!readOnly) { "求解后的接触点只读" }
            return id
        }

    fun setAppliedImpulse(impulse: Float) {
        ManifoldPoints.setAppliedImpulse(writableId, impulse)
    }

    fun setAppliedImpulseLateral1(impulse: Float) {
        ManifoldPoints.setAppliedImpulseLateral1(writableId, impulse)
    }

    fun setAppliedImpulseLateral2(impulse: Float) {
        ManifoldPoints.setAppliedImpulseLateral2(writableId, impulse)
    }

    fun setCombinedFriction(friction: Float) {
        ManifoldPoints.setCombinedFriction(writableId, friction)
    }

    fun setCombinedRestitution(restitution: Float) {
        ManifoldPoints.setCombinedRestitution(writableId, restitution)
    }

    fun setCombinedRollingFriction(friction: Float) {
        ManifoldPoints.setCombinedRollingFriction(writableId, friction)
    }

    fun setCombinedSpinningFriction(friction: Float) {
        ManifoldPoints.setCombinedSpinningFriction(writableId, friction)
    }

    fun setContactMotion1(motion: Float) {
        ManifoldPoints.setContactMotion1(writableId, motion)
    }

    fun setContactMotion2(motion: Float) {
        ManifoldPoints.setContactMotion2(writableId, motion)
    }

    fun setDistance(distance: Float) {
        ManifoldPoints.setDistance1(writableId, distance)
    }

    fun setFlags(bitmask: Int) {
        ManifoldPoints.setFlags(writableId, bitmask)
    }

    fun setLateralFrictionDir1(direction: Vector3f) {
        ManifoldPoints.setLateralFrictionDir1(writableId, direction)
    }

    fun setLateralFrictionDir2(direction: Vector3f) {
        ManifoldPoints.setLateralFrictionDir2(writableId, direction)
    }

    fun setLocalPoint(locationVector: Vector3f) {
        if (index == 0) {
            ManifoldPoints.setLocalPointA(writableId, locationVector)
        } else {
            ManifoldPoints.setLocalPointB(writableId, locationVector)
        }
    }

    fun setNormalWorldOnB(normalVector: Vector3f) {
        ManifoldPoints.setNormalWorldOnB(writableId, normalVector)
    }

    fun setPositionWorld(locationVector: Vector3f) {
        if (index == 0) {
            ManifoldPoints.setPositionWorldOnA(writableId, locationVector)
        } else {
            ManifoldPoints.setPositionWorldOnB(writableId, locationVector)
        }
    }

    fun createTestPoint(): ManifoldPoint {
        val id = ManifoldPoints.createTestPoint()
        return ManifoldPoint(id, 0) // 默认使用index 0
    }

    fun isContactCalcArea3Points(): Boolean {
        return ManifoldPoints.isContactCalcArea3Points()
    }

    fun setContactCalcArea3Points(setting: Boolean) {
        check(!readOnly) { "求解后的接触点只读" }
        ManifoldPoints.setContactCalcArea3Points(setting)
    }

}
