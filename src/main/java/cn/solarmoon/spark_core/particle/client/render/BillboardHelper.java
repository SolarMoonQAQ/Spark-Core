package cn.solarmoon.spark_core.particle.client.render;

import cn.solarmoon.spark_core.particle.common.data.ParticlePreset.BillboardMode;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Billboard 四边形几何构建辅助类。
 * <p>
 * 采用 PoseStack 管线方案：
 * <ol>
 *   <li>ParticleRenderer 已通过 pose.translate() 将局部原点移到粒子世界坐标</li>
 *   <li>此方法通过 {@code pose.mulPose()} 叠加朝向旋转和自旋</li>
 *   <li>在局部 XY 平面原点构建四边形，PoseStack 的视图变换自动处理世界→屏幕映射</li>
 * </ol>
 * <h3>朝向原理</h3>
 * AFTER_ENTITIES 阶段的 PoseStack 已包含视图矩阵 {@code M_view}。
 * XY 平面四边形（法线 (0,0,1)）直接提交会被 {@code M_view} 旋转，导致固定朝向世界 -Z。
 * 需要叠加摄像机旋转的"逆方向"旋转来抵消：
 * <ul>
 *   <li>{@code ROTATE_XYZ}：同时抵消 yaw 和 pitch，面片始终正对摄像机</li>
 *   <li>{@code ROTATE_Y}：仅抵消 yaw + pitch + roll，面片绕世界 Y 轴旋转</li>
 *   <li>{@code DIRECTION_*}：将指定局部轴对齐粒子方向，另一轴尽量朝上</li>
 *   <li>{@code LOOKAT_DIRECTION}：速度对齐的拉伸 billboard，面片宽度轴沿速度、法线尽量朝相机</li>
 * </ul>
 */
public final class BillboardHelper {

    // 可复用临时变量
    private static final Vector3f TEMP_DIR = new Vector3f();
    private static final Vector3f TEMP_AXIS = new Vector3f();
    private static final Vector3f TEMP_UP = new Vector3f();
    private static final Matrix3f TEMP_BASIS = new Matrix3f();
    private static final Quaternionf TEMP_QUAT = new Quaternionf();

    private BillboardHelper() {}

    /**
     * 在 PoseStack 上应用 Billboard 朝向旋转 + 粒子自旋，然后构建四边形。
     * <p>
     * 调用前 PoseStack 应已通过 translate() 偏移到粒子世界坐标。
     *
     * @param vc          顶点消费者
     * @param pose        PoseStack（已 translate 到粒子位置）
     * @param viewPose    视图矩阵快照（用于 DIRECTION_* / LOOKAT_DIRECTION 模式计算世界轴方向）
     * @param camera      摄像机（从中获取 yaw / pitch / roll）
     * @param width,height 粒子宽高
     * @param u0,v0,u1,v1 UV 坐标
     * @param r,g,b,a     颜色
     * @param rotation    粒子自旋角（度）
     * @param mode        Billboard 朝向模式
     * @param dirX,dirY,dirZ 粒子的自定义方向或速度方向
     * @param px,py,pz    粒子世界坐标（LOOKAT_DIRECTION 求「朝相机」的轴时需要）
     * @param light       光照值
     */
    public static void renderBillboard(VertexConsumer vc, PoseStack pose,
                                        Matrix4f viewPose, Camera camera,
                                        float width, float height,
                                        float u0, float v0, float u1, float v1,
                                        float r, float g, float b, float a,
                                        float rotation, BillboardMode mode,
                                        float dirX, float dirY, float dirZ,
                                        float px, float py, float pz,
                                        int light) {
        float hw = width / 2f;
        float hh = height / 2f;

        // 1. 应用 Billboard 朝向旋转（抵消/部分抵消摄像机旋转）
        if (mode == BillboardMode.LOOKAT_DIRECTION) {
            applyDirectionAligned(pose, viewPose, camera, dirX, dirY, dirZ, px, py, pz);
        } else {
            applyBillboardRotation(pose, viewPose, camera, mode, dirX, dirY, dirZ);
        }

        // 2. 应用粒子自旋（作用于 XY 平面）
        if (rotation != 0) {
            pose.mulPose(new Quaternionf().rotationZ((float) Math.toRadians(rotation)));
        }

        // 3. 在局部原点构建 XY 平面四边形
        var matrix = pose.last();

        vertex(vc, matrix, -hw, -hh, 0, u0, v1, r, g, b, a, light);
        vertex(vc, matrix, -hw, +hh, 0, u0, v0, r, g, b, a, light);
        vertex(vc, matrix, +hw, +hh, 0, u1, v0, r, g, b, a, light);
        vertex(vc, matrix, +hw, -hh, 0, u1, v1, r, g, b, a, light);
    }

    /**
     * 根据朝向模式，在 PoseStack 上叠加摄像机旋转的"逆抵消"。
     * <p>
     * 核心公式：PoseStack 累积矩阵 = {@code M_view * M_model}。
     * 四边形法线 (0,0,1) 经 {@code M_view} 旋转后固定指向世界 -Z。
     * 通过在 M_model 中叠加上摄像机旋转的逆方向，使 {@code M_view * M_model}
     * 对方向的净效果为所需的朝向。
     */
    private static void applyBillboardRotation(PoseStack pose, Matrix4f viewPose,
                                                Camera camera, BillboardMode mode,
                                                float dirX, float dirY, float dirZ) {
        switch (mode) {
            case ROTATE_XYZ, LOOKAT_XYZ -> {
                // 同时抵消 yaw 和 pitch，使面片始终正对摄像机
                // YN = 绕Y轴负方向 → 抵消摄像机的yaw
                // XP = 绕X轴正方向 → 抵消摄像机的pitch
                pose.mulPose(Axis.YN.rotationDegrees(camera.getYRot()));
                pose.mulPose(Axis.XP.rotationDegrees(camera.getXRot()));
            }
            case ROTATE_Y, LOOKAT_Y -> {
                // 仅抵消 yaw：无变换时面片固定朝向 world -Z，
                // 补 -yaw 后跟随摄像机水平旋转，面片仅在 Y 轴方向旋转
                pose.mulPose(Axis.YN.rotationDegrees(camera.getYRot()));
            }
            case DIRECTION_X, DIRECTION_Y, DIRECTION_Z -> {
                if (directionBasis(mode, dirX, dirY, dirZ, TEMP_BASIS)) {
                    pose.mulPose(TEMP_QUAT.setFromNormalized(TEMP_BASIS).normalize());
                } else {
                    applyBillboardRotation(pose, viewPose, camera, BillboardMode.ROTATE_XYZ, 0, 0, 0);
                }
            }
            default -> {
                // EMITTER_TRANSFORM_XY / XZ / YZ 暂未实现
            }
        }
    }

    /**
     * 速度对齐的拉伸 billboard（{@code lookat_direction}）。
     * <p>
     * 面片的宽度轴（局部 +X，即贴图 U 方向）对齐粒子的世界速度，因此一张横条贴图会被拉成沿飞行方向的
     * 拖尾；面片法线取「相机方向在垂直速度平面上的投影」，面片于是始终尽量正对相机，不会像
     * {@code rotateTo(法线 → 速度)} 那样在速度横穿视野时侧看成一条线而消失。
     * <p>
     * 速度为零、或粒子正沿视线飞行（此时法线无解）时退回 {@code rotate_xyz} 的正面朝向。
     * <p>
     * 偏移量在 {@link #renderBillboard} 里是相对粒子位置的<b>世界坐标</b>偏移，所以这里的基向量也取世界坐标；
     * {@code emitter_local_space.position = true} 的发射器把粒子存在发射器局部空间，这类发射器上本模式
     * 只会得到「局部空间里的世界朝向」，需要随发射器旋转的效果应改用 {@code rotate_xyz} 或
     * {@code direction_*}。
     */
    private static void applyDirectionAligned(PoseStack pose, Matrix4f viewPose, Camera camera,
                                              float dirX, float dirY, float dirZ,
                                              float px, float py, float pz) {
        float lenSq = dirX * dirX + dirY * dirY + dirZ * dirZ;
        if (!(lenSq > 1.0E-12f) || !Float.isFinite(lenSq)) {
            applyBillboardRotation(pose, viewPose, camera, BillboardMode.ROTATE_XYZ, dirX, dirY, dirZ);
            return;
        }
        float inv = 1f / (float) Math.sqrt(lenSq);
        float dx = dirX * inv, dy = dirY * inv, dz = dirZ * inv;

        // 相机方向减去它在速度上的分量 = 垂直于速度、且最接近「朝相机」的法线
        Vec3 cam = camera.getPosition();
        float tx = (float) cam.x - px;
        float ty = (float) cam.y - py;
        float tz = (float) cam.z - pz;
        float dot = tx * dx + ty * dy + tz * dz;
        tx -= dx * dot;
        ty -= dy * dot;
        tz -= dz * dot;
        float tLen = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (tLen < 1.0E-4f) {
            applyBillboardRotation(pose, viewPose, camera, BillboardMode.ROTATE_XYZ, dirX, dirY, dirZ);
            return;
        }
        tx /= tLen;
        ty /= tLen;
        tz /= tLen;

        // 局部 +Y = 法线 × 速度；(速度, 侧向, 法线) 右手正交，局部 +Z 即面片法线
        float yx = ty * dz - tz * dy;
        float yy = tz * dx - tx * dz;
        float yz = tx * dy - ty * dx;

        TEMP_BASIS.set(dx, dy, dz, yx, yy, yz, tx, ty, tz);
        pose.mulPose(TEMP_QUAT.setFromNormalized(TEMP_BASIS).normalize());
    }

    /** 在粒子的仿真空间内构造右手基，视图矩阵由 PoseStack 应用一次。 */
    static boolean directionBasis(BillboardMode mode, float x, float y, float z, Matrix3f out) {
        float lengthSq = x * x + y * y + z * z;
        if (!(lengthSq > 1e-12f) || !Float.isFinite(lengthSq)) return false;
        Vector3f dir = TEMP_DIR.set(x, y, z).normalize();
        Vector3f up = TEMP_UP.set(0, 1, 0);
        if (Math.abs(dir.y) > 0.9999f) up.set(0, 0, 1);
        up.fma(-up.dot(dir), dir).normalize();
        switch (mode) {
            case DIRECTION_X -> out.set(dir, up, dir.cross(up, TEMP_AXIS));
            case DIRECTION_Y -> out.set(up, dir, up.cross(dir, TEMP_AXIS));
            case DIRECTION_Z -> out.set(up.cross(dir, TEMP_AXIS), up, dir);
            default -> throw new IllegalArgumentException(mode.name());
        }
        return true;
    }

    private static void vertex(VertexConsumer vc, PoseStack.Pose matrix,
                                float x, float y, float z,
                                float u, float v,
                                float r, float g, float b, float a,
                                int light) {
        vc.addVertex(matrix, x, y, z)
                .setColor((int) (r * 255), (int) (g * 255), (int) (b * 255), (int) (a * 255))
                .setUv(u, v)
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(light)
                .setNormal(0, 0, 1);
    }
}
