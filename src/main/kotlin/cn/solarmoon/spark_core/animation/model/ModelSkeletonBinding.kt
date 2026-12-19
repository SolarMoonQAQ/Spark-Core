package cn.solarmoon.spark_core.animation.model

import cn.solarmoon.spark_core.animation.anim.KeyAnimData
import cn.solarmoon.spark_core.animation.model.origin.OBone
import cn.solarmoon.spark_core.animation.model.origin.OModel
import cn.solarmoon.spark_core.animation.skeleton.JointAxis
import cn.solarmoon.spark_core.animation.skeleton.JointDefinition
import cn.solarmoon.spark_core.animation.skeleton.Skeleton
import cn.solarmoon.spark_core.animation.skeleton.SkeletonAnchor
import cn.solarmoon.spark_core.animation.skeleton.SkeletonNode
import cn.solarmoon.spark_core.animation.skeleton.SkeletonPose
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.withSign

/**
 * 读取已完成模型坐标转换的骨骼。节点原点为枢轴，局部旋转使用初始角与动画增量的逐分量之和。
 * [overrides] 按骨名覆盖关节。模型旋转轴以 ZYX 为序，角度上下限以合成后的角为准。
 * 未声明的分量仍读取动画，求解时只读。任意安装轴与其他旋转顺序可直接构造 [Skeleton]。
 */
class ModelSkeletonBinding @JvmOverloads constructor(
    val origin: OModel,
    overrides: Map<String, JointDefinition> = emptyMap()
) {
    private val bones = origin.bones.values.toList()
    val skeleton: Skeleton

    init {
        val indices = bones.indices.associateBy { bones[it].name }
        for (name in overrides.keys) require(name in indices) { "Unknown joint override $name" }
        val anchors = linkedMapOf<String, SkeletonAnchor>()
        val nodes = bones.mapIndexed { i, bone ->
            val parent = bone.parentName?.let {
                requireNotNull(indices[it]) { "Unknown parent $it at ${bone.name}" }
            } ?: -1
            val p = bone.pivot
            val offset = if (parent < 0) p else p.subtract(bones[parent].pivot)
            for ((name, locator) in bone.locators) {
                val local = Matrix4f().translation(locator.offset.subtract(p).toVector3f())
                    .rotateZYX(locator.rotation.toVector3f())
                require(anchors.put(name, SkeletonAnchor(i, local)) == null) { "Duplicate locator $name at ${bone.name}" }
            }
            val r = bone.rotation
            SkeletonNode(
                bone.name, parent,
                joint = overrides[bone.name]?.let { modelJoint(bone, it) } ?: JointDefinition.BALL,
                parentFrame = Matrix4f().translation(offset.toVector3f()),
                ikWeight = bone.ikWeight,
                referenceRotation = Quaternionf().rotationZYX(r.z.toFloat(), r.y.toFloat(), r.x.toFloat())
            )
        }
        skeleton = Skeleton(nodes, anchors)
    }

    /** 读取一次当前步局部增量。写完后由调用方统一运行 FK。 */
    fun readBasePose(pose: SkeletonPose, read: (String) -> KeyAnimData?) {
        require(pose.skeleton === skeleton)
        for (i in bones.indices) {
            val bone = bones[i]
            val data = read(bone.name) ?: KeyAnimData.IDENTITY
            val x = (bone.rotation.x + data.rotation.x).toFloat()
            val y = (bone.rotation.y + data.rotation.y).toFloat()
            val z = (bone.rotation.z + data.rotation.z).toFloat()
            pose.rotation(i).rotationZYX(z, y, x)
            pose.position(i).set(data.position.x.toFloat(), data.position.y.toFloat(), data.position.z.toFloat())
            pose.scale(i).set(data.scale.x.toFloat(), data.scale.y.toFloat(), data.scale.z.toFloat())
            val axes = skeleton.nodes[i].joint.axes
            for (j in axes.indices) {
                val axis = axes[j]
                pose.coordinates(i)[j] = if (axis.rotation) axis.axis.dot(x, y, z) else axis.axis.dot(pose.position(i))
            }
        }
    }

    /**
     * 仅回写改动的通道。[read] 传入本步混合结果，避免再次采样动画表达式。
     * IK 保留原缩放。显式轴从连续坐标写回，以免重新分解时误改冻结轴。
     */
    fun writeChanges(
        base: SkeletonPose, solved: SkeletonPose,
        read: (String) -> KeyAnimData?, write: (String, KeyAnimData) -> Unit
    ) {
        require(base.skeleton === skeleton && solved.skeleton === skeleton)
        for (i in bones.indices) {
            val before = base.position(i)
            val after = solved.position(i)
            val moved = before != after
            val rotated = !base.rotation(i).sameRotation(solved.rotation(i))
            if (!moved && !rotated) continue
            val bone = bones[i]
            val data = read(bone.name) ?: KeyAnimData.IDENTITY
            val p = data.position
            val position = if (!moved) p else Vec3(
                if (before.x == after.x) p.x else after.x.toDouble(),
                if (before.y == after.y) p.y else after.y.toDouble(),
                if (before.z == after.z) p.z else after.z.toDouble()
            )
            val joint = skeleton.nodes[i].joint
            val rotation = when {
                !rotated -> data.rotation
                joint.ball -> rotationDelta(solved.rotation(i), bone.rotation, data.rotation)
                else -> {
                    var x = data.rotation.x
                    var y = data.rotation.y
                    var z = data.rotation.z
                    for (j in joint.axes.indices) {
                        val axis = joint.axes[j]
                        val q = solved.coordinates(i)[j]
                        if (!axis.rotation || q == base.coordinates(i)[j]) continue
                        val v = axis.axis
                        if (v.x() != 0f) x = q * v.x() - bone.rotation.x
                        if (v.y() != 0f) y = q * v.y() - bone.rotation.y
                        if (v.z() != 0f) z = q * v.z() - bone.rotation.z
                    }
                    Vec3(x, y, z)
                }
            }
            if (position != p || rotation != data.rotation) write(bone.name, data.copy(position = position, rotation = rotation))
        }
    }
}

private fun Quaternionfc.sameRotation(q: Quaternionfc): Boolean =
    this == q || (x() == -q.x() && y() == -q.y() && z() == -q.z() && w() == -q.w())

/** 在覆盖中补齐同一通道的只读轴，使 compose 重建的 TRS 保留动画中的全部分量。 */
private fun modelJoint(bone: OBone, joint: JointDefinition): JointDefinition {
    if (joint.axes.isEmpty()) return joint
    val axes = ArrayList<JointAxis>(6)
    for (rotation in listOf(false, true)) {
        val inputs = joint.axes.filter { it.rotation == rotation }
        if (inputs.isEmpty()) continue
        val byComponent = arrayOfNulls<JointAxis>(3)
        var previous = 3
        for (input in inputs) {
            val component = (0..2).singleOrNull { input.axis.get(it) != 0f }
            require(component != null && byComponent[component] == null && (!rotation || component < previous)) {
                "Expected distinct model axes, rotations in ZYX order at ${bone.name}"
            }
            byComponent[component] = input
            previous = component
        }
        for (k in 2 downTo 0) {
            val input = byComponent[k]
            val reference = if (rotation) bone.rotation.component(k) else 0f
            if (input != null) {
                val angle = reference * input.axis.get(k)
                axes.add(JointAxis(input.axis, rotation, input.lower, input.upper, input.writable, angle.coerceIn(input.lower, input.upper)))
            } else {
                axes.add(JointAxis(Vector3f().setComponent(k, 1f), rotation, writable = false, reference = reference))
            }
        }
    }
    return JointDefinition.of(*axes.toTypedArray())
}

private fun Vec3.component(i: Int) = when (i) {
    0 -> x.toFloat()
    1 -> y.toFloat()
    else -> z.toFloat()
}

/** ZYX 的两组等价角都移至输入附近，再选择偏移较小的一组。奇点处直接分配耦合的 X、Z 角。 */
private fun rotationDelta(q: Quaternionfc, bind: Vec3, input: Vec3): Vec3 {
    val x = q.x().toDouble()
    val y = q.y().toDouble()
    val z = q.z().toDouble()
    val w = q.w().toDouble()
    val m00 = w*w + x*x - y*y - z*z
    val m10 = 2 * (x*y + w*z)
    val sinY = 2 * (w*y - x*z)
    val cosY = hypot(m00, m10)
    val reference = bind.add(input)
    fun delta(angle: Double) = Math.IEEEremainder(angle, 2 * PI)
    if (cosY < 1e-6) {
        val sign = 1.0.withSign(sinY)
        val coupled = atan2(2 * (w*x - y*z), w*w - x*x + y*y - z*z)
        val dx = delta(coupled - reference.x + sign * reference.z) * 0.5
        return input.add(dx, delta(sign * PI / 2 - reference.y), -sign * dx)
    }
    val rx = atan2(2 * (w*x + y*z), w*w - x*x - y*y + z*z)
    val ry = atan2(sinY, cosY)
    val rz = atan2(m10, m00)
    val primary = Vec3(delta(rx - reference.x), delta(ry - reference.y), delta(rz - reference.z))
    val other = Vec3(delta(rx + PI - reference.x), delta(PI - ry - reference.y), delta(rz + PI - reference.z))
    return input.add(if (primary.lengthSqr() <= other.lengthSqr()) primary else other)
}
