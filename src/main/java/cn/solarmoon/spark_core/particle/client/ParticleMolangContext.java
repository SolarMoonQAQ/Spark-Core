package cn.solarmoon.spark_core.particle.client;

import cn.solarmoon.spark_core.animation.IAnimatable;
import cn.solarmoon.spark_core.molang.SparkMolangContext;
import cn.solarmoon.spark_core.molang.runtime.binding.QueryBinding;
import cn.solarmoon.spark_core.molang.runtime.value.Value;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * 粒子专用的 MoLang 求值上下文。
 * <p>
 * 所有 emitter_* / particle_* 内置变量通过 {@link #bindEmitter} /
 * {@link #bindParticle} 写入父类的 {@code variableStorage}（{@code MutableObjectBinding}），
 * 在 Molang 表达式中通过 {@code variable.xxx} / {@code v.xxx} 语法访问。
 * <p>
 * 重要约定: particle_age 始终映射到 tick 时累加的 age，
 * 而非插值时间。渲染线程不参与 Molang 求值。
 */
public class ParticleMolangContext extends SparkMolangContext<IAnimatable<?>> {

    private @Nullable Vec3 camera;
    private Matrix4fc emitterTransform;
    private @Nullable ParticleArray particles;
    private int index;
    private @Nullable Matrix4fc localToWorld;
    private final Vector3f worldPosition = new Vector3f();

    public ParticleMolangContext() {
        super(null);
    }

    /**
     * 客户端主线程在锚点更新后绑定本轮相机快照。查询时才计算距离。
     *
     * @param camera 当前相机世界坐标，缺少客户端世界时为 null
     * @param transform 当前发射器的局部到世界变换
     */
    public void bindCamera(@Nullable Vec3 camera, Matrix4fc transform) {
        this.camera = camera;
        this.emitterTransform = transform;
        clearParticlePosition();
    }

    /**
     * 主线程绑定当前粒子槽位。形状和运动组件会在求值之间写入位置，因此按需读取。
     *
     * @param particles 当前 tick 的写缓冲区
     * @param index 当前粒子在缓冲区中的索引
     * @param localToWorld 出生偏移或局部粒子使用的变换，位置已在世界空间时为 null
     */
    public void bindParticlePosition(ParticleArray particles, int index, @Nullable Matrix4fc localToWorld) {
        this.particles = particles;
        this.index = index;
        this.localToWorld = localToWorld;
    }

    /** 主线程结束逐粒求值，发射器的时间线和到期表达式没有当前粒子。 */
    public void clearParticlePosition() {
        particles = null;
        localToWorld = null;
    }

    /**
     * 主线程读取当前发射器根节点与相机的距离。
     *
     * @return 世界空间距离（格），相机不可用时为 0
     */
    @Override
    @QueryBinding("distance_from_camera")
    public double queryDistanceFromCamera() {
        if (camera == null) return 0;
        return Math.sqrt(camera.distanceToSqr(emitterTransform.m30(), emitterTransform.m31(), emitterTransform.m32()));
    }

    /**
     * 主线程在粒子组件、曲线和事件内读取当前粒子与相机的距离。
     *
     * @return 世界空间距离（格），无相机或无当前粒子时为 0
     */
    @QueryBinding("particle_distance_from_camera")
    public double queryParticleDistanceFromCamera() {
        if (camera == null || particles == null) return 0;
        float x = particles.getPosX(index), y = particles.getPosY(index), z = particles.getPosZ(index);
        if (localToWorld == null) return Math.sqrt(camera.distanceToSqr(x, y, z));
        localToWorld.transformPosition(x, y, z, worldPosition);
        return Math.sqrt(camera.distanceToSqr(worldPosition.x, worldPosition.y, worldPosition.z));
    }

    /**
     * 绑定发射器级变量。写入 variableStorage 使 Molang 的
     * {@code v.emitter_age}、{@code v.emitter_random_1} 等可正确求值。
     *
     * @param age      发射器当前存活时间（秒）
     * @param lifetime 发射器最大生命周期（秒）
     * @param randoms  4 个发射器随机数（范围为 [0, 1)）
     */
    public void bindEmitter(double age, double lifetime, double[] randoms) {
        getVariableStorage().set("emitter_age", Value.of(age));
        getVariableStorage().set("emitter_lifetime", Value.of(lifetime));
        getVariableStorage().set("emitter_random_1", Value.of(randoms[0]));
        getVariableStorage().set("emitter_random_2", Value.of(randoms[1]));
        getVariableStorage().set("emitter_random_3", Value.of(randoms[2]));
        getVariableStorage().set("emitter_random_4", Value.of(randoms[3]));
    }

    /**
     * 绑定粒子级变量。写入 variableStorage 使 Molang 的
     * {@code v.particle_age}、{@code v.particle_random_1} 等可正确求值。
     *
     * @param age      粒子当前存活时间（秒）
     * @param lifetime 粒子最大生命周期（秒）
     * @param randoms  4 个粒子随机数（范围为 [0, 1)）
     */
    public void bindParticle(double age, double lifetime, double[] randoms) {
        getVariableStorage().set("particle_age", Value.of(age));
        getVariableStorage().set("particle_lifetime", Value.of(lifetime));
        getVariableStorage().set("particle_random_1", Value.of(randoms[0]));
        getVariableStorage().set("particle_random_2", Value.of(randoms[1]));
        getVariableStorage().set("particle_random_3", Value.of(randoms[2]));
        getVariableStorage().set("particle_random_4", Value.of(randoms[3]));
    }
}
