package cn.solarmoon.spark_core.animation.skeleton

import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 单个实例拥有的可写姿态。局部 TRS 以两侧安装帧为基准。
 * 修改连续轴坐标后调用 [compose]，修改 TRS 后调用 [fk] 再查询全局矩阵。
 * 所有按索引返回的对象均属于当前姿态，复制到其他实例请用 [copyFrom]。
 */
class SkeletonPose(val skeleton: Skeleton) {
    /** 所有根节点的虚拟父变换。 */
    val root = Matrix4f()
    private val positions = Array(skeleton.size) { Vector3f() }
    private val rotations = Array(skeleton.size) { Quaternionf() }
    private val scales = Array(skeleton.size) { Vector3f() }
    private val coordinates = Array(skeleton.size) { FloatArray(skeleton.nodes[it].joint.axes.size) }
    private val mounts = Array(skeleton.size) { Matrix4f() }
    private val globals = Array(skeleton.size) { Matrix4f() }

    init { reset() }

    fun position(i: Int) = positions[i]
    fun rotation(i: Int) = rotations[i]
    fun scale(i: Int) = scales[i]
    fun coordinates(i: Int) = coordinates[i]

    /** 父节点全局变换乘以父侧安装帧，尚未施加本关节的局部运动。 */
    fun mount(i: Int) = mounts[i]

    /** 最近一次 [fk] 得到的节点全局变换。 */
    fun global(i: Int) = globals[i]

    @JvmOverloads
    fun anchor(anchor: SkeletonAnchor, dest: Matrix4f = Matrix4f()): Matrix4f =
        globals[anchor.node].mul(anchor.local, dest)

    /** 恢复参考姿态并更新 FK。 */
    fun reset(): SkeletonPose {
        root.identity()
        for (i in positions.indices) {
            val node = skeleton.nodes[i]
            positions[i].set(node.referencePosition)
            rotations[i].set(node.referenceRotation)
            scales[i].set(node.referenceScale)
            val axes = node.joint.axes
            for (j in axes.indices) coordinates[i][j] = axes[j].reference
            compose(i)
        }
        return fk()
    }

    /** 连同派生矩阵一起复制。源姿态尚未执行的 FK 也需要调用方在目标上执行。 */
    fun copyFrom(other: SkeletonPose): SkeletonPose {
        require(other.skeleton === skeleton) { "Pose belongs to another skeleton" }
        root.set(other.root)
        for (i in positions.indices) {
            positions[i].set(other.positions[i])
            rotations[i].set(other.rotations[i])
            scales[i].set(other.scales[i])
            other.coordinates[i].copyInto(coordinates[i])
            mounts[i].set(other.mounts[i])
            globals[i].set(other.globals[i])
        }
        return this
    }

    /** 只重建有显式轴的通道。投影与硬限位由求解器处理，原始输入不在此处截断。 */
    fun compose(i: Int) {
        val axes = skeleton.nodes[i].joint.axes
        var rotated = false
        var translated = false
        for (j in axes.indices) {
            val axis = axes[j]
            val value = coordinates[i][j]
            if (axis.rotation) {
                if (!rotated) rotations[i].identity()
                rotations[i].rotateAxis(value, axis.axis)
                rotated = true
            } else {
                if (!translated) positions[i].zero()
                positions[i].fma(value, axis.axis)
                translated = true
            }
        }
        if (rotated) rotations[i].normalize()
    }

    /** 更新单个节点，要求父节点的全局变换有效。 */
    fun fk(i: Int) {
        val node = skeleton.nodes[i]
        val parent = if (node.parent < 0) root else globals[node.parent]
        parent.mul(node.parentFrame, mounts[i])
        globals[i].set(mounts[i])
            .translate(positions[i]).rotate(rotations[i]).scale(scales[i])
            .mul(node.inverseChild)
    }

    fun fk(): SkeletonPose {
        for (i in skeleton.order) fk(i)
        return this
    }
}
