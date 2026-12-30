package cn.solarmoon.spark_core.particle.common;

import cn.solarmoon.spark_core.particle.client.*;
import cn.solarmoon.spark_core.particle.common.data.ParticleEffectDefinition;
import cn.solarmoon.spark_core.particle.common.data.IEmitterComponent;
import cn.solarmoon.spark_core.particle.common.data.IParticleComponent;
import cn.solarmoon.spark_core.particle.common.data.EmitterPreset;
import cn.solarmoon.spark_core.particle.common.data.ParticlePreset;
import cn.solarmoon.spark_core.particle.common.data.component.lifetime.EmitterLifetimeEvents;
import cn.solarmoon.spark_core.particle.common.data.component.lifetime.ParticleLifetimeEvents;
import cn.solarmoon.spark_core.particle.common.data.component.motion.ParticleMotionCollision;
import cn.solarmoon.spark_core.particle.common.data.event.EventNode;
import cn.solarmoon.spark_core.animation.CameraHelper;
import cn.solarmoon.spark_core.util.SparkMathKt;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector4f;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 粒子发射器实例。管理单个粒子效果的完整生命周期。
 * <p>
 * tick 流程:
 * ① startTick() → ② snapshotPositions() → ③ Emitter 寿命/速率
 * → ④ 发射新粒子 (形状 + 组件初始化) → ⑤ 对每个粒子: Molang → 组件 tick → 时间线事件
 * → ⑥ CollisionResolver.move()（唯一的位移积分 + 方块扫掠点）
 * → ⑦ compact() → ⑧ swap()
 * <p>
 * 自然到期（{@code active_time} / {@code expiration_expression}）或调用 {@link #stopEmitting()}
 * 都会停止发射。现有粒子继续更新、渲染，全部消失后实例才会被回收。
 * 需要连同粒子强制移除时，调用 {@link ParticleEmitterManager#destroyEmitter(UUID)}。
 */
public class ParticleEmitterInstance {

    private static final AtomicInteger ID_COUNTER = new AtomicInteger(0);
    /** 由引擎在每 tick / 每粒子求值前重新绑定的内置变量，禁止外部注入覆盖。 */
    private static final Set<String> RESERVED_VARIABLES = Set.of(
            "emitter_age", "emitter_lifetime",
            "emitter_random_1", "emitter_random_2", "emitter_random_3", "emitter_random_4",
            "particle_age", "particle_lifetime",
            "particle_random_1", "particle_random_2", "particle_random_3", "particle_random_4");

    private final UUID instanceId = UUID.randomUUID();
    private final int localId = ID_COUNTER.incrementAndGet();

    private final ParticleEffectDefinition definition;
    private final ParticleDoubleBuffer doubleBuffer;
    private final ParticleMolangEnvironment molang;
    private final CurveEvaluator curveEvaluator;
    private final EventExecutor eventExecutor;

    // 发射器状态
    private float emitterAge = 0;
    private float emitterLifetime = 0;
    /** 是否继续出生新粒子；由 {@link #stopEmitting()} 置 false，与回收标志 {@link #expired} 相互独立 */
    private boolean emitting = true;
    private boolean expired = false;
    /** 当前帧位姿变换矩阵 */
    private Matrix4f transform = new Matrix4f();
    /** 上一帧位姿变换矩阵（null = 首帧或无历史，不插值） */
    private Matrix4f oldTransform = null;

    /** 绑定的定位器锚点（null = 无绑定，世界坐标模式） */
    @Nullable
    private IParticleAnchor anchor;

    /** 定位器名称（仅在 anchor != null 时有效） */
    @Nullable
    private String anchorLocatorName;

    /** 运行时贴图，构造时默认取 JSON 定义中的贴图，外部可随时修改实现动态换贴图 */
    private ResourceLocation texture;

    // 发射器发射速率累加器
    private float spawnAccumulator = 0;
    private boolean instantFired = false; // EmitterRateInstant 是否已触发
    private final Level level;

    // EmitterLifetimeLooping 相位追踪（用于睡眠/激活循环 + 周期重置）
    private final ParticleComponentRuntimes.Loop loop;
    private boolean initialized;

    // 运行时组件
    private final IEmitterComponent[] emitterComponents;
    private final IParticleComponent[] particleComponents;

    // 暂存待删除粒子索引（使用 IntArrayList 避免高粒子数下的 Integer 装箱 GC 压力）
    private final IntArrayList pendingDead = new IntArrayList();

    // ====== 碰撞（§4.2 时序重排 / §4.7 实例级门控）======
    /** 位移推进阶段复用的 impact 暂存器（只在发生碰撞时写入，紧随其后读取，零分配） */
    private final float[] impactScratch = new float[1];
    /** 实例级碰撞开关：FirstPersonEmitter 构造时置 false，使扫掠被跳过而只做积分 */
    private boolean collisionEnabled = true;
    /** 预取的碰撞事件列表，避免在每粒子每 tick 的热路径上反查组件 */
    private final List<ParticleMotionCollision.CollisionEvent> collisionEvents;
    /** §7.2 验证用统计（每实例一份，见 ParticleCollisionStats） */
    private final ParticleCollisionStats collisionStats = new ParticleCollisionStats();

    // 发射器随机数
    private final double[] emitterRandoms = new double[4];
    private final Random random = new Random();

    // 发射器速度（方块/秒），用于 emitter_local_space.velocity 继承
    private Vec3 velocity = Vec3.ZERO;

    // 粒子组件列表（含 onApply 组件）
    private final List<IParticleComponent> allParticleComponents;

    // ====== 事件系统追踪状态 ======
    /** 每个粒子的时间线触发索引，key=粒子在 buf 中的 index，value=已触发到的 timeline 条目索引 */
    private final Int2IntOpenHashMap particleTimelineTracker = new Int2IntOpenHashMap();
    /** 发射器时间线已触发到的条目索引 */
    private int emitterTimelineLastIndex = 0;

    public ParticleEmitterInstance(ParticleEffectDefinition definition) {
        this(definition, null);
    }

    public ParticleEmitterInstance(ParticleEffectDefinition definition, Level level) {
        this.definition = definition;
        this.level = level;
        this.doubleBuffer = new ParticleDoubleBuffer(256);
        this.molang = new ParticleMolangEnvironment();
        this.curveEvaluator = new CurveEvaluator(definition.getCurves(), molang);
        this.eventExecutor = new EventExecutor(molang, this, level);
        this.texture = definition.getDescription().getTexture(); // 默认取 JSON 定义的贴图

        // 创建运行时组件
        EmitterPreset emitterPreset = definition.getEmitterPreset();
        ParticlePreset particlePreset = definition.getParticlePreset();
        this.emitterComponents = emitterPreset.getAllComponents().clone();
        ParticleComponentRuntimes.Loop instanceLoop = null;
        for (int i = 0; i < emitterComponents.length; i++) {
            emitterComponents[i] = emitterComponents[i].forInstance();
            if (emitterComponents[i] instanceof ParticleComponentRuntimes.Loop cycle) instanceLoop = cycle;
        }
        this.loop = instanceLoop;
        this.particleComponents = particlePreset.getAllComponents();
        this.collisionEvents = particlePreset.getCollisionEvents();

        // 收集需要 onApply 的粒子组件
        this.allParticleComponents = Arrays.asList(particleComponents);

        resetEmitterRandoms();
    }

    private void resetEmitterRandoms() {
        for (int i = 0; i < 4; i++) {
            emitterRandoms[i] = random.nextDouble();
        }
    }

    /**
     * 主 tick 循环（由主线程调用）。
     */
    public void tick(Level level, float tickDt) {
        if (expired) return;

        // 0. 若绑定到锚点，轮询实时位姿（JME Transform → JOML Matrix4f）
        // 使用 updateTransform 保存旧位姿，供粒子发射时在 old→new 路径上插值
        if (anchor != null) {
            com.jme3.math.Transform t = anchor.getLocatorTransform(instanceId, anchorLocatorName);
            if (t != null) {
                updateTransform(SparkMathKt.toMatrix4f(t));
            }
            Vec3 vel = anchor.getAnchorVelocity(instanceId, anchorLocatorName);
            if (vel != null) this.velocity = vel;
        }

        ParticleArray buf = doubleBuffer.startTick();

        // 1. 保存上一 tick 位置和尺寸
        buf.snapshotPositions();
        buf.snapshotSizes();

        // 1b. 设置 Molang 环境的 Level 引用（供需要碰撞检测的组件使用）
        molang.setLevel(level);
        molang.getContext().bindCamera(level != null && level.isClientSide()
                ? CameraHelper.INSTANCE.getCameraPos() : null, transform);

        // 2. 绑定发射器 Molang 变量
        molang.bindEmitter(emitterAge, emitterLifetime, emitterRandoms);

        if (emitting && !initialized) {
            initialized = true;
            for (IEmitterComponent comp : emitterComponents) comp.onCreate(molang);
            var duration = definition.getEmitterPreset().getActiveTimeExpr();
            if (loop != null) {
                loop.beginCycle(molang);
                emitterLifetime = loop.activeTime();
            } else if (duration != null) {
                emitterLifetime = (float) molang.evaluate(duration);
            }
            molang.bindEmitter(emitterAge, emitterLifetime, emitterRandoms);
            eventExecutor.fireEmitterCreationEvents();
        }

        // 3. 曲线求值（发射器级）
        curveEvaluator.evaluateEmitter();

        // 4–5. 停喷后只更新在场粒子，不再推进发射器组件或生成新粒子
        if (emitting) {
            for (IEmitterComponent comp : emitterComponents) {
                comp.tick(buf, tickDt, molang);
            }
            if (loop != null && loop.restarted()) {
                instantFired = false;
                emitterLifetime = loop.activeTime();
                molang.bindEmitter(emitterAge, emitterLifetime, emitterRandoms);
            }
            if (isInActivePhase()) emitParticles(buf, tickDt);
        }

        // 6. 每个粒子更新 + 运动积分 + 过期检查
        updateParticles(buf, tickDt, level);
        molang.getContext().clearParticlePosition();

        // 7. 统一标记死亡
        for (int idx : pendingDead) {
            buf.markDead(idx);
        }
        pendingDead.clear();

        // 8. compact
        buf.compact();

        // 9. swap
        doubleBuffer.swap();

        // 10–12. 发射器时间线随停喷结束，粒子时间线仍由 updateParticles 推进。
        if (emitting) {
            fireEmitterTimeline();
            emitterAge += tickDt;
            checkEmitterLifetime();
        }
        // 在 swap 后判定，最后一颗粒子死亡的当帧即可回收（包括从未发射过的实例）。
        expired = !emitting && doubleBuffer.getActiveCount() == 0;
    }

    /**
     * 发射新粒子。
     * <p>
     * World 模式（默认）：粒子存世界坐标，onSpawn 计算的相对偏移上叠加 emitter 位置。
     * Local 模式（hasLocalPosition=true）：粒子存相对坐标，渲染时由 PoseStack 偏移。
     */
    private void emitParticles(ParticleArray buf, float tickDt) {
        int spawnCount = getSpawnCount(tickDt);
        // max_particles 限制的是同时存活的粒子数（不是累计）
        spawnCount = Math.min(spawnCount, getMaxParticles() - buf.getCount());

        boolean isLocal = definition.getEmitterPreset().hasLocalPosition();

        for (int s = 0; s < spawnCount; s++) {
            int idx = buf.allocate();

            // World 模式：先定出本次发射使用的位姿（含插值），
            // 使尺寸倍率与稍后的位置/速度烘焙同源，避免两者取自不同帧的位姿。
            Matrix4f useTransform = transform;
            float sizeScale;
            if (!isLocal) {
                // Instant 模式不插值（瞬间爆发，所有粒子在同一位置），
                // Steady 模式按时间比例分布粒子在 old→new 路径上
                boolean isSteady = definition.getEmitterPreset().getSpawnRateExpr() != null;
                if (oldTransform != null && isSteady && spawnCount > 1) {
                    float t = (float) s / (spawnCount - 1);
                    useTransform = SparkMathKt.lerp(oldTransform, transform, t);
                }
                sizeScale = averageScale(useTransform);
            } else {
                // 局部空间：缩放由渲染期父矩阵承载（见 ParticleRenderer），此处不重复施加
                sizeScale = 1f;
            }
            buf.setSizeScale(idx, sizeScale);
            // 形状组件先写局部偏移。连续发射时每颗粒子有自己的插值出生位姿。
            molang.getContext().bindParticlePosition(buf, idx, useTransform);

            // 立即绑定新粒子的 Molang 变量（age=0, lifetime=1.0 为默认占位值，
            // 后续 setMaxLifetime 和 onApply 会更新，此处主要是让随机数等变量可用）
            molang.bindParticle(0, 1.0f, new double[]{
                    buf.getRandom1(idx), buf.getRandom2(idx),
                    buf.getRandom3(idx), buf.getRandom4(idx)
            });

            // 调用所有发射器组件的 onSpawn（形状设置位置/速度+方向，初始化设置变量等）
            for (IEmitterComponent comp : emitterComponents) {
                comp.onSpawn(buf, idx, molang);
            }

            // 初始化粒子生命周期默认值
            buf.setAge(idx, 0);
            buf.setMaxLifetime(idx, 1.0f);

            // 粒子组件 onApply（尺寸/UV/颜色/初始速度/自旋等）。
            // 尺寸组件会乘上上面写入的 sizeScale，故位置与尺寸一起被发射器缩放。
            for (IParticleComponent comp : allParticleComponents) {
                comp.onApply(buf, idx, molang);
            }

            // World 模式：用插值变换矩阵将局部偏移转为世界坐标（含旋转和缩放）
            // Local 模式：粒子存相对坐标，不做偏移
            if (!isLocal) {
                float ox = buf.getPosX(idx);
                float oy = buf.getPosY(idx);
                float oz = buf.getPosZ(idx);
                Vector4f worldPos = useTransform.transform(new Vector4f(ox, oy, oz, 1.0f));
                buf.setPos(idx, worldPos.x, worldPos.y, worldPos.z);
                molang.getContext().bindParticlePosition(buf, idx, null);

                // 速度方向也需要旋转到世界空间（w=0 跳过平移，仅应用旋转和缩放）
                float vx = buf.getVelX(idx);
                float vy = buf.getVelY(idx);
                float vz = buf.getVelZ(idx);
                Vector4f worldVel = useTransform.transform(new Vector4f(vx, vy, vz, 0.0f));
                buf.setVel(idx, worldVel.x, worldVel.y, worldVel.z);
            }

            // emitter_local_space.velocity：将发射器速度叠加到粒子初始速度
            if (definition.getEmitterPreset().hasLocalVelocity() && !velocity.equals(Vec3.ZERO)) {
                buf.setVel(idx,
                        buf.getVelX(idx) + (float) velocity.x,
                        buf.getVelY(idx) + (float) velocity.y,
                        buf.getVelZ(idx) + (float) velocity.z);
            }

            // 新粒子立即同步 prevPos/prevSize = 当前值，避免渲染时从默认值 lerp 导致瞬移
            buf.initPrevPos(idx);
            buf.initPrevSize(idx);

            // 触发粒子创建事件
            ParticleLifetimeEvents particleEvents = definition.getParticlePreset().findLifetimeEvents();
            if (particleEvents != null && !particleEvents.getCreationEvent().isEmpty()) {
                // creationEvent 可以是单个事件名或逗号分隔的多个名称
                String[] names = particleEvents.getCreationEvent().split(",");
                for (String name : names) {
                    String trimmed = name.trim();
                    if (!trimmed.isEmpty()) {
                        // 查找 events map 中对应的事件列表并执行
                        List<EventNode> creationNodes = definition.getEvents() != null
                                ? definition.getEvents().get(trimmed) : null;
                        if (creationNodes != null) {
                            eventExecutor.execute(creationNodes, buf, idx);
                        }
                    }
                }
            }

        }
    }

    /**
     * 计算本 tick 应发射的粒子数。
     * <p>
     * 各速率组件的策略:
     * - EmitterRateInstant: 仅首次 tick 发射 numParticles 个
     * - EmitterRateSteady: 基于 spawnRate 累加累积，每次取整
     * - EmitterRateManual: 不自发发射（由外部 trigger 控制）
     */
    private int getSpawnCount(float tickDt) {
        EmitterPreset preset = definition.getEmitterPreset();

        // EmitterRateInstant：仅首次 tick 发射
        var numExpr = preset.getNumParticlesExpr();
        if (numExpr != null) {
            if (!instantFired) {
                instantFired = true;
                float num = (float) molang.evaluate(numExpr);
                return Math.max(1, Math.round(num));
            }
            return 0;
        }

        // EmitterRateSteady：基于速率累加
        var rateExpr = preset.getSpawnRateExpr();
        if (rateExpr != null) {
            float rate = (float) molang.evaluate(rateExpr);
            spawnAccumulator += rate * tickDt;
            int count = (int) spawnAccumulator;
            spawnAccumulator -= count;
            return Math.max(0, count);
        }

        return 0;
    }

    /**
     * 获取最大粒子数上限。
     */
    private int getMaxParticles() {
        EmitterPreset preset = definition.getEmitterPreset();

        var maxExpr = preset.getMaxParticlesExpr();
        if (maxExpr != null) {
            float val = (float) molang.evaluate(maxExpr);
            return Math.clamp(Math.round(val), 1, ParticleArray.MAX_CAPACITY);
        }

        // instant 的 num_particles 是每批数量。循环重启后，前几批可以同时存活。
        return ParticleArray.MAX_CAPACITY;
    }

    private void updateParticles(ParticleArray buf, float tickDt, Level level) {
        int n = buf.getCount();
        collisionStats.beginTick();
        Matrix4f localToWorld = definition.getEmitterPreset().hasLocalPosition() ? transform : null;

        for (int i = 0; i < n; i++) {
            if (!buf.isAlive(i)) continue;
            molang.getContext().bindParticlePosition(buf, i, localToWorld);

            // 过期检查
            if (buf.getAge(i) >= buf.getMaxLifetime(i)) {
                eventExecutor.fireExpirationEvents(i, buf);
                pendingDead.add(i);
                continue;
            }

            // 绑定粒子 Molang 变量
            float age = buf.getAge(i);
            float maxLife = buf.getMaxLifetime(i);
            double[] particleRandoms = new double[]{
                    buf.getRandom1(i), buf.getRandom2(i),
                    buf.getRandom3(i), buf.getRandom4(i)
            };
            molang.bindParticle(age, maxLife, particleRandoms);

            // 曲线求值（粒子级）
            curveEvaluator.evaluate(buf, i);

            // 粒子组件 tick（传入发射器自身的 Molang 环境，确保 particle_age 等变量正确）
            // 碰撞组件在此只写入 collRadius / collRestitution / collDrag / collFlags，不做检测
            for (IParticleComponent comp : particleComponents) {
                comp.tick(buf, i, tickDt, molang);
            }

            // 触发粒子时间线事件
            ParticleLifetimeEvents particleEvents = definition.getParticlePreset().findLifetimeEvents();
            if (particleEvents != null && !particleEvents.getTimeline().isEmpty()) {
                float particleAge = buf.getAge(i);
                int lastIdx = particleTimelineTracker.getOrDefault(i, -1);
                int newLastIdx = fireParticleTimeline(particleEvents, particleAge, lastIdx, buf, i);
                if (newLastIdx != lastIdx) {
                    particleTimelineTracker.put(i, newLastIdx);
                }
            }

            // 位移积分 + 方块扫掠 —— 唯一的位置推进点（旧 buf.integrateParticle 已迁入此处）
            // collisionEnabled=false（第一人称）时传 null Level，只做无碰撞积分、不进入扫掠
            float ageBeforeMove = buf.getAge(i);
            byte result = CollisionResolver.move(buf, i, tickDt,
                    collisionEnabled ? level : null, impactScratch);

            if ((result & CollisionResolver.RESULT_COLLIDED) != 0) {
                collisionStats.collisions++;
                collisionStats.collisionsThisTick++;
            }
            if ((result & CollisionResolver.RESULT_CONTACT_EDGE) != 0) {
                collisionStats.contactEdges++;
                // D11-A：致死的那一 tick 同样触发碰撞事件，故先判上升沿、再判致死
                eventExecutor.fireCollisionEvents(collisionEvents, i, buf, impactScratch[0]);
            }
            if ((result & CollisionResolver.RESULT_EXPIRED) != 0) {
                // expire_on_contact 等价于过期
                collisionStats.deadByContact++;
                eventExecutor.fireExpirationEvents(i, buf);
                pendingDead.add(i);
            }

            // §7.2 penetrationTicks：仅 debug 开关下采样；跳过出生那一 tick（出生即重叠的粒子会直接穿过，不计入）
            if (ParticleCollisionStats.isPenetrationSamplingEnabled() && ageBeforeMove > 0f
                    && level != null && buf.isAlive(i)
                    && (buf.getCollFlags(i) & ParticleArray.COLL_ENABLED) != 0) {
                BlockPos pos = BlockPos.containing(buf.getPosX(i), buf.getPosY(i), buf.getPosZ(i));
                if (!level.getBlockState(pos).isAir()) collisionStats.penetrationTicks++;
            }
        }

        // 清理已过期粒子的 timeline 追踪记录
        particleTimelineTracker.int2IntEntrySet().removeIf(entry -> !buf.isAlive(entry.getIntKey()));
    }

    /** 自然到期只触发一次过期事件并停喷，实例的回收取决于粒子是否排空。 */
    private void checkEmitterLifetime() {
        if (loop != null) return;
        EmitterPreset preset = definition.getEmitterPreset();
        var expirationExpr = preset.getExpirationExpr();
        boolean lifetimeEnded = preset.getActiveTimeExpr() != null
                ? emitterAge >= emitterLifetime
                : expirationExpr != null && molang.evaluate(expirationExpr) != 0;
        if (!lifetimeEnded) return;

        EmitterLifetimeEvents events = preset.findLifetimeEvents();
        if (events != null && !events.getExpirationEvent().isEmpty()) {
            eventExecutor.fireEventNames(Arrays.stream(events.getExpirationEvent().split(","))
                    .map(String::trim).filter(name -> !name.isEmpty()).toList());
        }
        stopEmitting();
    }

    /**
     * 查询运行时组件中是否有任意一个处于非激活相位（即睡眠中）。
     */
    private boolean isInActivePhase() {
        for (IEmitterComponent comp : emitterComponents) {
            if (!comp.isInActivePhase()) return false;
        }
        return true;
    }

    // ====== Getters/Setters ======

    public UUID getInstanceId() { return instanceId; }
    public ParticleEffectDefinition getDefinition() { return definition; }
    public ParticleDoubleBuffer getDoubleBuffer() { return doubleBuffer; }
    /** 实例是否仍参与渲染与 tick；软停中的实例仍为 true，直到粒子排空才翻成 false。 */
    public boolean isActive() { return !expired; }
    public boolean isExpired() { return expired; }
    /** 是否仍在出生新粒子。 */
    public boolean isEmitting() { return emitting; }
    public float getEmitterAge() { return emitterAge; }
    public float getEmitterLifetime() { return emitterLifetime; }

    /**
     * 停止出生新粒子（软停）。
     * <p>
     * 已在场的粒子照常老化、运动并各自到期，实例在粒子排空后由
     * {@link #tick(Level, float)} 回收。手动停喷不会触发自然到期事件。
     * <p>
     * 同时与锚点解绑：锚点在效果停止后通常随即消失或已离开原位，继续轮询既拿不到新位姿，
     * 也会让停在半空的烟带跟着走。解绑后位姿停在最后一次轮询到的值，粒子留在原地散开。
     */
    public void stopEmitting() {
        this.emitting = false;
        this.anchor = null;
        this.anchorLocatorName = null;
    }

    /**
     * 实例级碰撞开关（§4.7）。为 false 时位移推进阶段只做无碰撞积分、不进入扫掠与碰撞事件。
     * 第一人称发射器在构造时置 false —— 它们是视图层装饰，且摄像机可以处在方块内部。
     */
    public boolean isCollisionEnabled() { return collisionEnabled; }

    public void setCollisionEnabled(boolean collisionEnabled) { this.collisionEnabled = collisionEnabled; }

    /** §7.2 验证用的每实例碰撞统计。 */
    public ParticleCollisionStats getCollisionStats() { return collisionStats; }

    // ====== 事件系统辅助方法 ======

    /**
     * 触发发射器时间线事件（在 tick 末尾调用）。
     */
    private void fireEmitterTimeline() {
        EmitterLifetimeEvents emitterEvents = definition.getEmitterPreset().findLifetimeEvents();
        if (emitterEvents == null) return;

        // 触发 timeline 事件
        if (!emitterEvents.getTimeline().isEmpty()) {
            int idx = 0;
            for (Map.Entry<Float, String> entry : emitterEvents.getTimeline().entrySet()) {
                if (idx < emitterTimelineLastIndex) { idx++; continue; }
                if (emitterAge >= entry.getKey()) {
                    String[] names = entry.getValue().split(",");
                    for (String name : names) {
                        String trimmed = name.trim();
                        if (!trimmed.isEmpty()) {
                            List<EventNode> nodes = definition.getEvents() != null
                                    ? definition.getEvents().get(trimmed) : null;
                            if (nodes != null) {
                                eventExecutor.execute(nodes);
                            }
                        }
                    }
                    emitterTimelineLastIndex = idx + 1;
                }
                idx++;
            }
        }

        // 触发 travel_distance_events
        if (!emitterEvents.getTravelDistanceEvents().isEmpty()) {
            // travel distance events 需要追踪发射器移动距离，暂仅处理 timeline
        }

        // 触发 looping_travel_distance_events
        if (!emitterEvents.getLoopingTravelDistanceEvents().isEmpty()) {
            // 暂未实现循环移动距离事件
        }
    }

    /**
     * 触发粒子时间线事件。
     *
     * @param particleEvents 粒子生命周期事件定义
     * @param particleAge    粒子当前年龄
     * @param lastIndex      上次触发到的索引
     * @param buf            粒子数组
     * @param particleIndex  粒子索引
     * @return 更新后的 lastIndex
     */
    private int fireParticleTimeline(ParticleLifetimeEvents particleEvents, float particleAge,
                                     int lastIndex, ParticleArray buf, int particleIndex) {
        if (particleEvents.getTimeline().isEmpty()) return lastIndex;
        int idx = 0;
        for (Map.Entry<Float, String> entry : particleEvents.getTimeline().entrySet()) {
            if (idx <= lastIndex) { idx++; continue; }
            if (particleAge >= entry.getKey()) {
                String[] names = entry.getValue().split(",");
                for (String name : names) {
                    String trimmed = name.trim();
                    if (!trimmed.isEmpty()) {
                        List<EventNode> nodes = definition.getEvents() != null
                                ? definition.getEvents().get(trimmed) : null;
                        if (nodes != null) {
                            eventExecutor.execute(nodes, buf, particleIndex);
                        }
                    }
                }
                lastIndex = idx;
            }
            idx++;
        }
        return lastIndex;
    }

    /** 获取发射器位置（从变换矩阵提取平移分量）。 */
    public Vec3 getPosition() {
        return new Vec3(transform.m30(), transform.m31(), transform.m32());
    }

    /** 设置发射器位置（仅平移，保持旋转和缩放不变）。 */
    public void setPosition(Vec3 pos) {
        transform.m30((float) pos.x);
        transform.m31((float) pos.y);
        transform.m32((float) pos.z);
    }

    /** 获取发射器旋转（从变换矩阵分解出标准化四元数）。 */
    public Quaternionf getRotation() {
        Quaternionf q = new Quaternionf();
        transform.getNormalizedRotation(q);
        return q;
    }

    /** 设置发射器旋转（保持位置和缩放不变）。 */
    public void setRotation(Quaternionf quat) {
        Vec3 pos = getPosition();
        Vec3 scale = getScale();
        transform.identity();
        transform.translate((float) pos.x, (float) pos.y, (float) pos.z);
        transform.rotate(quat);
        transform.scale((float) scale.x, (float) scale.y, (float) scale.z);
    }

    /** 获取发射器缩放（从变换矩阵分解出各轴缩放）。 */
    public Vec3 getScale() {
        org.joml.Vector3f s = new org.joml.Vector3f();
        transform.getScale(s);
        return new Vec3(s.x(), s.y(), s.z());
    }

    /**
     * 变换矩阵缩放三轴的均值，用作世界模式的出生尺寸倍率。
     * <p>
     * 取标量均值是因为 billboard 的 quad 在渲染期才对齐屏幕，世界坐标里没有
     * "水平/垂直"两个确定的缩放轴；发射器缩放为各向同性（本项目所有入口传入的
     * 都是统一缩放）时该均值即为精确值。
     */
    private static float averageScale(Matrix4f mat) {
        org.joml.Vector3f s = new org.joml.Vector3f();
        mat.getScale(s);
        return (s.x() + s.y() + s.z()) / 3f;
    }

    /** 设置发射器缩放（非均匀，保持位置和旋转不变）。 */
    public void setScale(Vec3 scale) {
        Vec3 pos = getPosition();
        Quaternionf quat = getRotation();
        transform.identity();
        transform.translate((float) pos.x, (float) pos.y, (float) pos.z);
        transform.rotate(quat);
        transform.scale((float) scale.x, (float) scale.y, (float) scale.z);
    }

    /** 获取完整变换矩阵。 */
    public Matrix4f getTransform() { return transform; }

    /**
     * 渲染线程按帧插值系数取发射器在上一 tick 与当前 tick 之间的位姿。
     * <p>
     * 局部空间粒子在发射器局部坐标中存储，渲染时需要把这个矩阵乘到粒子上，
     * 才能与载具/实体模型使用同一个帧间插值相位。无历史位姿时返回当前位姿副本。
     *
     * @param partialTick 帧间插值系数，范围 0 到 1
     * @return 新的位姿矩阵
     */
    public Matrix4f getInterpolatedTransform(float partialTick) {
        if (oldTransform == null) return new Matrix4f(transform);
        float delta = Float.isFinite(partialTick) ? Math.clamp(partialTick, 0f, 1f) : 1f;
        return SparkMathKt.lerp(oldTransform, transform, delta);
    }

    /** 设置完整变换矩阵。同时更新 oldTransform，避免与上次位姿产生错误插值。 */
    public void setTransform(Matrix4f mat) {
        transform.set(mat);
        if (oldTransform == null) oldTransform = new Matrix4f(mat);
        else oldTransform.set(mat);
    }

    /**
     * 更新发射器位姿（用于锚点跟随等连续运动场景）。
     * 将当前 transform 保存为 oldTransform，然后设置新位姿，
     * 使粒子发射时能在 old→new 路径上按时间比例插值，避免高速移动时的团块感。
     */
    public void updateTransform(Matrix4f newTransform) {
        if (oldTransform == null) {
            oldTransform = new Matrix4f(newTransform);
        } else {
            oldTransform = transform;  // 引用交换：上一帧的变成旧值
        }
        transform = newTransform;
    }

    /** 绑定到定位器锚点，发射器每 tick 轮询 locator 位姿以跟随移动 */
    public void bindToAnchor(IParticleAnchor anchor, String locatorName) {
        this.anchor = anchor;
        this.anchorLocatorName = locatorName;
    }

    public boolean isBoundToAnchor() { return anchor != null; }

    /**
     * 设置本实例的 MoLang 自定义变量。
     * <p>
     * 变量写入发射器实例私有的变量空间，对所有存活粒子共享且跨 tick 保留，
     * 直到被新值覆盖、移除或实例过期。内置变量与定义内曲线名由引擎维护，不能通过本接口覆盖。
     *
     * @param name 裸变量名（JSON 中写作 {@code v.name} 或 {@code variable.name}）
     * @param value 有限数值
     * @throws IllegalArgumentException 名称为空、非法标识符、与内置变量或曲线重名，或值为 NaN/无穷
     */
    public void setVariable(String name, double value) {
        validateVariableName(name);
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("MoLang variable value must be finite: " + name);
        }
        molang.setVariable(name, value);
    }

    /**
     * 批量设置本实例的 MoLang 自定义变量，先校验全部条目再写入，失败时不留半更新状态。
     *
     * @param variables 变量名到有限数值的映射，不允许空键或空值
     * @throws IllegalArgumentException 任一名称非法、与内置变量或曲线重名，或值不是有限数
     */
    public void setVariables(Map<String, ? extends Number> variables) {
        Objects.requireNonNull(variables, "variables");
        for (Map.Entry<String, ? extends Number> entry : variables.entrySet()) {
            validateVariableName(entry.getKey());
            Number value = entry.getValue();
            if (value == null || !Double.isFinite(value.doubleValue())) {
                throw new IllegalArgumentException("MoLang variable value must be finite: " + entry.getKey());
            }
        }
        for (Map.Entry<String, ? extends Number> entry : variables.entrySet()) {
            molang.setVariable(entry.getKey(), entry.getValue().doubleValue());
        }
    }

    /**
     * 移除本实例注入的 MoLang 自定义变量。
     *
     * @param name 裸变量名
     * @throws IllegalArgumentException 名称非法、为内置保留名或与曲线重名
     */
    public void removeVariable(String name) {
        validateVariableName(name);
        molang.getContext().getVariableStorage().set(name, null);
    }

    /** 校验注入变量名，保证变量空间不与引擎内置绑定和曲线结果冲突。 */
    private void validateVariableName(String name) {
        Objects.requireNonNull(name, "name");
        if (!isVariableIdentifier(name)) {
            throw new IllegalArgumentException("MoLang variable name must be a bare identifier: " + name);
        }
        if (RESERVED_VARIABLES.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Reserved MoLang variable: " + name);
        }
        for (String curve : definition.getCurves().keySet()) {
            String clean = curve.replace("variable.", "").replace("v.", "");
            if (clean.equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("MoLang variable collides with curve: " + name);
            }
        }
    }

    /** 变量名只允许 ASCII 标识符，避免与 Molang 命名空间/路径语法混淆。 */
    private static boolean isVariableIdentifier(String name) {
        if (name.isEmpty()) return false;
        char first = name.charAt(0);
        if (!(first == '_' || first >= 'a' && first <= 'z' || first >= 'A' && first <= 'Z')) return false;
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) return false;
        }
        return true;
    }

    // ====== 运行时贴图 ======

    /**
     * 设置运行时贴图，后续所有粒子将使用此贴图渲染。
     * 可用于实现动态换贴图（如将粒子贴图改为命中方块的贴图）。
     */
    public void setTexture(ResourceLocation texture) {
        this.texture = texture;
    }

    /** 获取当前运行时贴图。 */
    public ResourceLocation getTexture() {
        return texture;
    }

    /** 获取发射器速度（方块/秒）。*/
    public Vec3 getVelocity() { return velocity; }

    /** 设置发射器速度（方块/秒），用于 emitter_local_space.velocity 粒子继承发射器速度。*/
    public void setVelocity(Vec3 velocity) { this.velocity = velocity; }
}
