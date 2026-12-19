package cn.solarmoon.spark_core.animation.skeleton

import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Quaternionf
import org.joml.Quaternionfc
import org.joml.Vector3f
import org.joml.Vector3fc
import java.util.Collections
import kotlin.math.abs

/** 单位轴及连续区间。旋转量用弧度，平移量用骨架长度单位。无界旋转轴允许跨越 ±π。 */
class JointAxis @JvmOverloads constructor(
    axis: Vector3fc,
    val rotation: Boolean = true,
    val lower: Float = Float.NEGATIVE_INFINITY,
    val upper: Float = Float.POSITIVE_INFINITY,
    writable: Boolean = true,
    val reference: Float = 0f.coerceIn(lower, upper)
) {
    val axis: Vector3fc
    val writable = writable && lower < upper

    init {
        val length = axis.lengthSquared()
        require(length.isFinite() && length > 0f) { "Invalid joint axis $axis" }
        require(reference.isFinite() && reference in lower..upper) { "Invalid joint range [$lower, $upper] or reference $reference" }
        this.axis = Vector3f(axis).normalize()
    }
}

/** 显式轴按声明次序右乘旋转，平移轴在父侧安装坐标系内相加。 */
class JointDefinition private constructor(val ball: Boolean, axes: List<JointAxis>) {
    val axes: List<JointAxis> = java.util.List.copyOf(axes)
    val writable = ball || axes.any { it.writable }

    companion object {
        @JvmField val FIXED = JointDefinition(false, emptyList())
        @JvmField val BALL = JointDefinition(true, emptyList())

        @JvmStatic
        fun of(vararg axes: JointAxis) = if (axes.isEmpty()) FIXED else JointDefinition(false, axes.asList())
    }
}

/** 入关节两侧的安装帧分别相对父、子节点。显式轴控制的通道初值由 [JointAxis.reference] 给出。 */
class SkeletonNode @JvmOverloads constructor(
    val name: String,
    val parent: Int = -1,
    val joint: JointDefinition = JointDefinition.BALL,
    parentFrame: Matrix4fc = Matrix4f(),
    childFrame: Matrix4fc = Matrix4f(),
    val ikWeight: Float = 1f,
    referencePosition: Vector3fc = Vector3f(),
    referenceRotation: Quaternionfc = Quaternionf(),
    referenceScale: Vector3fc = Vector3f(1f)
) {
    val parentFrame: Matrix4fc = Matrix4f(parentFrame)
    val childFrame: Matrix4fc = Matrix4f(childFrame)
    val referencePosition: Vector3fc = Vector3f(referencePosition)
    val referenceRotation: Quaternionfc = Quaternionf(referenceRotation).normalize()
    val referenceScale: Vector3fc = Vector3f(referenceScale)
    internal val inverseChild: Matrix4fc

    init {
        require(name.isNotBlank()) { "Empty node name" }
        require(ikWeight in 0f..1f) { "Invalid IK weight $ikWeight at $name" }
        require(parentFrame.isRigid() && childFrame.isRigid()) { "Invalid attachment frame at $name" }
        require(referencePosition.isFinite && referenceScale.isFinite && this.referenceRotation.isFinite &&
            this.referenceRotation.lengthSquared() > 0f) { "Invalid reference pose at $name" }
        inverseChild = childFrame.invertAffine(Matrix4f())
    }
}

/** 节点内局部参考点。单位变换表示该节点自己的枢轴。 */
class SkeletonAnchor @JvmOverloads constructor(val node: Int, local: Matrix4fc = Matrix4f()) {
    val local: Matrix4fc = Matrix4f(local)

    init {
        require(local.isRigid()) { "Invalid anchor frame at node $node" }
    }
}

private fun Matrix4fc.isRigid(): Boolean {
    if (!isFinite || m03() != 0f || m13() != 0f || m23() != 0f || m33() != 1f) return false
    val x = Vector3f(m00(), m01(), m02())
    val y = Vector3f(m10(), m11(), m12())
    val z = Vector3f(m20(), m21(), m22())
    return abs(x.lengthSquared() - 1f) < 1e-4f && abs(y.lengthSquared() - 1f) < 1e-4f &&
        abs(z.lengthSquared() - 1f) < 1e-4f && abs(x.dot(y)) < 1e-4f && abs(x.dot(z)) < 1e-4f &&
        abs(y.dot(z)) < 1e-4f && determinant3x3() > 0f
}

/**
 * 共享的只读骨架定义。外部索引保持调用方的输入顺序，FK 单独按父先子后遍历。
 * 一个骨架可含多棵树。节点名与挂点名分别查找，允许两者同名。
 */
class Skeleton @JvmOverloads constructor(nodes: List<SkeletonNode>, anchors: Map<String, SkeletonAnchor> = emptyMap()) {
    val nodes: List<SkeletonNode> = java.util.List.copyOf(nodes)
    val anchors: Map<String, SkeletonAnchor> = Collections.unmodifiableMap(LinkedHashMap(anchors))
    val size get() = nodes.size
    private val indices = HashMap<String, Int>(size)
    internal val order = IntArray(size)

    init {
        val children = Array(size) { mutableListOf<Int>() }
        var count = 0
        nodes.forEachIndexed { i, node ->
            require(indices.put(node.name, i) == null) { "Duplicate node ${node.name}" }
            require(node.parent in -1 until size) { "Unknown parent ${node.parent} at ${node.name}" }
            if (node.parent == -1) order[count++] = i else children[node.parent].add(i)
        }
        var next = 0
        while (next < count) {
            for (child in children[order[next++]]) order[count++] = child
        }
        require(count == size) {
            val visited = order.take(count).toHashSet()
            "Cycle in parent chain of ${nodes[nodes.indices.first { it !in visited }].name}"
        }
        for ((name, anchor) in anchors) {
            require(name.isNotBlank() && anchor.node in nodes.indices) { "Invalid anchor '$name' at node ${anchor.node}" }
        }
    }

    fun index(name: String): Int = requireNotNull(indices[name]) { "Unknown node $name" }
    fun anchor(name: String): SkeletonAnchor = requireNotNull(anchors[name]) { "Unknown anchor $name" }
    fun pivot(name: String) = SkeletonAnchor(index(name))
}
