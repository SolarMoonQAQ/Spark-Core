package cn.solarmoon.spark_core.animation.model.origin

import cn.solarmoon.spark_core.compat.accelerated_rendering.ARCompat
import cn.solarmoon.spark_core.compat.sodium.SodiumCompat
import cn.solarmoon.spark_core.util.SerializeHelper
import cn.solarmoon.spark_core.util.div
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import net.neoforged.api.distmarker.Dist
import net.neoforged.api.distmarker.OnlyIn
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f

data class OCube(
    var originPos: Vec3,
    val size: Vec3,
    val pivot: Vec3,
    val rotation: Vec3,
    var inflate: Double,
    val uvUnion: OUVUnion,
    val mirror: Boolean,
    val textureWidth: Int,
    val textureHeight: Int,
) {

    /**
     * 所属骨骼，会在读取模型数据时放入，因此不必担心为null
     */
    var rootBone: OBone? = null

    val vertices = OVertexSet(originPos, size, inflate)

    val polygonSet = listOf(
        OPolygon.of(vertices, this, Direction.WEST),
        OPolygon.of(vertices, this, Direction.EAST),
        OPolygon.of(vertices, this, Direction.NORTH),
        OPolygon.of(vertices, this, Direction.SOUTH),
        OPolygon.of(vertices, this, Direction.UP),
        OPolygon.of(vertices, this, Direction.DOWN)
    )

    /**
     * 缓存的局部变换矩阵，因为 pivot 和 rotation 都是 val，所以可以在初始化时计算
     */
    private val cachedLocalTransformMatrix: Matrix4f

    /**
     * 缓存的局部法线矩阵，因为 pivot 和 rotation 都是 val，所以可以在初始化时计算
     */
    private val cachedLocalNormalMatrix: Matrix3f

    init {
        val tmpM4 = Matrix4f()
        tmpM4.identity()
            .translate(pivot.toVector3f())
            .rotateZYX(rotation.toVector3f())
            .translate(pivot.toVector3f().negate())
        cachedLocalTransformMatrix = Matrix4f(tmpM4)
        cachedLocalNormalMatrix = Matrix3f(tmpM4).invert().transpose()
    }

    /**
     * 获取转换到给定域的所有顶点坐标数据
     */
    fun getTransformedVertices(matrix4f: Matrix4f): List<Vector3f> {
        matrix4f.translate(pivot.toVector3f())
        matrix4f.rotateZYX(rotation.toVector3f())
        matrix4f.translate(pivot.div(-1.0).toVector3f())
        val list = arrayListOf<Vector3f>()
        for (polygon in polygonSet) {
            for (vertex in polygon.vertexes) {
                val vector3f2 = matrix4f.transformPosition(vertex.x, vertex.y, vertex.z, Vector3f())
                if (list.any { it == vector3f2 }) continue
                list.add(vector3f2)
            }
        }
        return list.toList()
    }

    fun getTransformedRotation(matrix4f: Matrix4f): Quaternionf {
        val correctedMatrix = Matrix4f(matrix4f)
        correctedMatrix.translate(pivot.toVector3f())
        correctedMatrix.rotateZYX(rotation.toVector3f())
        correctedMatrix.translate(pivot.toVector3f().negate())
        return correctedMatrix.getUnnormalizedRotation(Quaternionf())
    }

    fun getTransformedCenter(matrix4f: Matrix4f): Vector3f {
        val matrix4f = Matrix4f(matrix4f)
        matrix4f.translate(pivot.toVector3f())
        matrix4f.rotateZYX(rotation.toVector3f())
        matrix4f.translate(pivot.div(-1.0).toVector3f())
        val oCenter = originPos.toVector3f().add(size.toVector3f().mul(0.5f))
        val center = matrix4f.transformPosition(oCenter, Vector3f())
        return center
    }

    /** 临时变量，避免大量新建对象 */
    private val tmpNormalM3 = Matrix3f()
    fun buildLocalNormalMatrix(): Matrix3f {
        return tmpNormalM3.set(cachedLocalNormalMatrix)
    }

    /**
     * 获取缓存的局部变换矩阵
     */
    fun buildLocalTransformMatrix(): Matrix4f {
        return Matrix4f(cachedLocalTransformMatrix)
    }

    /** 将源顶点换到骨骼输入空间，结果写入调用者的临时量。 */
    internal fun transformLocalPosition(vertex: OVertex, dest: Vector3f): Vector3f =
        cachedLocalTransformMatrix.transformPosition(vertex.x, vertex.y, vertex.z, dest)

    /** 将面定义的光照法线换到骨骼输入空间，不执行面向修正或渲染剔除。 */
    internal fun transformLocalNormal(polygon: OPolygon, dest: Vector3f): Vector3f =
        cachedLocalNormalMatrix.transform(polygon.geometricNormal, dest)

    /** 用于渲染顶点的临时变量，避免大量新建对象 */
    private val tmpFinalNormalM3 = Matrix3f()
    private val tmpNormal = Vector3f()
    private val tmpBoneM4 = Matrix4f()

    /**
     * 在客户端渲染各个顶点
     * @param force 是否跳过面剔除强制渲染无UV的面（如HitBox调试方块）
     * @param skipAcceleration 是否跳过 AR/Sodium 加速管线（用于FBO等需要立即提交顶点的场景）
     */
    @OnlyIn(Dist.CLIENT)
    @JvmOverloads
    fun renderVertexes(
        poseStack: PoseStack,
        buffer: VertexConsumer,
        packedLight: Int,
        packedOverlay: Int,
        color: Int,
        force: Boolean = false,
        skipAcceleration: Boolean = false
    ) {
        if (!force && !skipAcceleration && ARCompat.IS_LOADED && ARCompat.renderCubeWithAR(
                this, poseStack, buffer, packedLight, packedOverlay, color
            )
        ) return // 优先使用加速渲染管线绘制
        if (!force && !skipAcceleration && !ARCompat.IS_LOADED && SodiumCompat.IS_LOADED &&
            SodiumCompat.renderCube(this, poseStack, buffer, packedLight, packedOverlay, color)
        ) return
        val pose = poseStack.last()
        val culling = if (force) null else FaceCulling.current(buffer)
        emit(pose.pose(), pose.normal(), buffer, packedLight, packedOverlay, color, force, culling)
    }

    @OnlyIn(Dist.CLIENT)
    internal fun emit(
        position: Matrix4f, normal: Matrix3f, buffer: VertexConsumer,
        packedLight: Int, packedOverlay: Int, color: Int, force: Boolean, culling: FaceCulling?
    ) {
        val m = position.mul(cachedLocalTransformMatrix, tmpBoneM4)
        if (m.m00() == 0f && m.m01() == 0f && m.m02() == 0f &&
            m.m10() == 0f && m.m11() == 0f && m.m12() == 0f &&
            m.m20() == 0f && m.m21() == 0f && m.m22() == 0f) return
        val corners = transformedCorners.get()
        for (i in corners.indices) {
            val v = vertices.corners[i]
            m.transformPosition(v.x, v.y, v.z, corners[i])
        }
        val projected = culling != null && culling.projectCube(corners)
        normal.mul(cachedLocalNormalMatrix, tmpFinalNormalM3)
        for (i in polygonSet.indices) {
            val polygon = polygonSet[i]
            if (!force && (!polygon.hasUv || (projected && culling.rejectQuad(polygon)))) continue

            tmpFinalNormalM3.transform(polygon.geometricNormal, tmpNormal)
            val lengthSq = tmpNormal.lengthSquared()
            if (lengthSq > 0f && lengthSq.isFinite()) tmpNormal.normalize() else tmpNormal.set(polygon.geometricNormal)
            for (j in polygon.vertexes.indices) {
                val vertex = polygon.vertexes[j]
                val tmpPos = corners[polygon.corners[j]]
                buffer.addVertex(
                    tmpPos.x, tmpPos.y, tmpPos.z, color, vertex.u, vertex.v,
                    packedOverlay, packedLight, tmpNormal.x, tmpNormal.y, tmpNormal.z
                )
            }
        }
    }

    companion object {
        private val transformedCorners = ThreadLocal.withInitial { Array(8) { Vector3f() } }

        @JvmStatic
        val CODEC: Codec<OCube> = RecordCodecBuilder.create {
            it.group(
                Vec3.CODEC.optionalFieldOf("origin", Vec3.ZERO).forGetter { it.originPos },
                Vec3.CODEC.optionalFieldOf("size", Vec3.ZERO).forGetter { it.size },
                Vec3.CODEC.optionalFieldOf("pivot", Vec3.ZERO).forGetter { it.pivot },
                Vec3.CODEC.optionalFieldOf("rotation", Vec3.ZERO).forGetter { it.rotation },
                Codec.DOUBLE.optionalFieldOf("inflate", 0.0).forGetter { it.inflate },
                OUVUnion.CODEC.optionalFieldOf("uv", OUVUnion(Vec2.ZERO, null)).forGetter { it.uvUnion },
                Codec.BOOL.optionalFieldOf("mirror", false).forGetter { it.mirror },
                Codec.INT.optionalFieldOf("textureWidth", 16).forGetter { it.textureWidth },
                Codec.INT.optionalFieldOf("textureHeight", 16).forGetter { it.textureHeight }
            ).apply(it, ::OCube)
        }

        @JvmStatic
        val LIST_CODEC = CODEC.listOf()

        @JvmStatic
        val STREAM_CODEC = object : StreamCodec<FriendlyByteBuf, OCube> {
            override fun decode(buffer: FriendlyByteBuf): OCube {
                val origin = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                val size = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                val pivot = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                val rotation = SerializeHelper.VEC3_STREAM_CODEC.decode(buffer)
                val inflate = buffer.readDouble()
                val uv = OUVUnion.STREAM_CODEC.decode(buffer)
                val mirror = buffer.readBoolean()
                val tw = buffer.readInt()
                val th = buffer.readInt()
                return OCube(origin, size, pivot, rotation, inflate, uv, mirror, tw, th)
            }

            override fun encode(buffer: FriendlyByteBuf, value: OCube) {
                SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, value.originPos)
                SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, value.size)
                SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, value.pivot)
                SerializeHelper.VEC3_STREAM_CODEC.encode(buffer, value.rotation)
                buffer.writeDouble(value.inflate)
                OUVUnion.STREAM_CODEC.encode(buffer, value.uvUnion)
                buffer.writeBoolean(value.mirror)
                buffer.writeInt(value.textureWidth)
                buffer.writeInt(value.textureHeight)
            }
        }

        @JvmStatic
        val LIST_STREAM_CODEC = STREAM_CODEC.apply(ByteBufCodecs.collection { mutableListOf() })
            .map({ it.toList() }, { it.toMutableList() })
    }

}
