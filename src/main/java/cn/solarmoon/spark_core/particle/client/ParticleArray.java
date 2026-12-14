package cn.solarmoon.spark_core.particle.client;

import java.util.Random;

/**
 * SoA (Structure of Arrays) 粒子存储。
 * <p>
 * 所有粒子字段按类型分解为独立数组，更新/渲染时顺序遍历同一数组，
 * 利用 CPU 缓存线预取，大幅减少缓存未命中。
 * <p>
 * 对比 AoS (List<ParticleInstance>):
 *   AoS: 每粒子对象 ~30 字段 ≈ 200+ 字节 → 每条缓存线仅 ~3 粒子
 *   SoA: 16 floats/缓存线 → 一次 posX[i] 遍历拉 16 粒子入 L1
 * <p>
 * 线程安全约定:
 *   - tick 线程: 写入所有数组 (独占)
 *   - render 线程: 只读所有数组 (通过 volatile swap 确保可见性)
 *   - 无并发写竞争 (同一时刻只有一线程持有写入权)
 */
public class ParticleArray {

    private static final int INITIAL_CAPACITY = 256;
    private static final int GROWTH_FACTOR = 2;
    public static final int MAX_CAPACITY = 16384;
    private static final Random RANDOM = new Random();

    // ====== 碰撞标志位（collFlags 的数位定义）======
    /** 本 tick 启用方块碰撞扫掠；由 ParticleMotionCollision 运行时组件每 tick 重写 */
    public static final byte COLL_ENABLED = 1;
    /** 接触即死亡（expire_on_contact） */
    public static final byte COLL_EXPIRE = 1 << 1;
    /** 上一 tick 处于接触状态；由 CollisionResolver 独占写入，组件必须读-改-写保留 */
    public static final byte COLL_CONTACT = 1 << 2;

    // ====== 位置 (双缓冲 lerp 用) ======
    private float[] posX, posY, posZ;
    private float[] prevPosX, prevPosY, prevPosZ;

    // ====== 运动 ======
    private float[] velX, velY, velZ;
    // 仅需要朝向的公告板按需分配。三元组随粒子移动，低速时沿用最后的方向。
    private float[] dirX, dirY, dirZ;
    private float[] accelX, accelY, accelZ;
    private float[] dragCoeff;

    // ====== 旋转 ======
    private float[] rot, rotRate, rotAccel;

    // ====== 外观 ======
    private float[] width, height;
    private float[] prevWidth, prevHeight; // 上一 tick 的尺寸，用于渲染插值
    private float[] r, g, b, a;
    private float[] u0, v0, u1, v1;
    /**
     * 出生时烘焙的发射器尺寸倍率（标量，取发射器缩放三轴的均值）。
     * <p>
     * 发射器缩放作用于"分布在数据空间的量"：位置/速度（见
     * {@code ParticleEmitterInstance.emitParticles}）已由变换矩阵烘焙，而
     * {@code particle_appearance_billboard.size} 与 {@code particle_motion_collision.collision_radius}
     * 是逐 tick 从 MoLang 求值的，变换矩阵碰不到它们，故在此存一份乘数。
     * <p>
     * 尺寸与碰撞半径共用同一个倍率，保证「贴图正好落在方块表面」这一不变式在任意缩放下成立
     * （见 {@code CollisionTestParticleContentTest} 的视觉/碰撞半边长断言）。
     * 局部空间模式下发射器变换由渲染期父矩阵承载、已在渲染时缩放 quad，且该模式下碰撞被门控
     * （见 {@code ParticleEffectDeserializer} 的 worldSpace 判定），故此处为 1。
     */
    private float[] sizeScale;

    // ====== 生命周期 ======
    private float[] age;
    private float[] maxLifetime;
    private boolean[] alive;

    // ====== 粒子随机种子 ======
    private float[] random1, random2, random3, random4;

    // ====== 碰撞参数（每 tick 由 ParticleMotionCollision 运行时组件写入）======
    private float[] collRadius;       // 碰撞半径（方块），已按规范夹取到 [0, 0.5]
    private float[] collRestitution;  // 弹性系数
    private float[] collDrag;         // 碰撞阻力（方块/秒）
    private byte[] collFlags;         // 见 COLL_* 常量

    // ====== 元数据 ======
    private int count;
    private int capacity;

    public ParticleArray() {
        this(INITIAL_CAPACITY);
    }

    public ParticleArray(int initialCapacity) {
        this.capacity = Math.min(Math.max(initialCapacity, 16), MAX_CAPACITY);
        this.count = 0;

        // 位置
        posX = new float[capacity];
        posY = new float[capacity];
        posZ = new float[capacity];
        prevPosX = new float[capacity];
        prevPosY = new float[capacity];
        prevPosZ = new float[capacity];

        // 运动
        velX = new float[capacity];
        velY = new float[capacity];
        velZ = new float[capacity];
        accelX = new float[capacity];
        accelY = new float[capacity];
        accelZ = new float[capacity];
        dragCoeff = new float[capacity];

        // 旋转
        rot = new float[capacity];
        rotRate = new float[capacity];
        rotAccel = new float[capacity];

        // 外观
        width = new float[capacity];
        height = new float[capacity];
        prevWidth = new float[capacity];
        prevHeight = new float[capacity];
        r = new float[capacity];
        g = new float[capacity];
        b = new float[capacity];
        a = new float[capacity];
        u0 = new float[capacity];
        v0 = new float[capacity];
        u1 = new float[capacity];
        v1 = new float[capacity];
        sizeScale = new float[capacity];

        // 生命周期
        age = new float[capacity];
        maxLifetime = new float[capacity];
        alive = new boolean[capacity];

        // 随机种子
        random1 = new float[capacity];
        random2 = new float[capacity];
        random3 = new float[capacity];
        random4 = new float[capacity];

        // 碰撞参数
        collRadius = new float[capacity];
        collRestitution = new float[capacity];
        collDrag = new float[capacity];
        collFlags = new byte[capacity];
    }

    // ==================== 容量管理 ====================

    private void grow() {
        int newCapacity = Math.min(capacity * GROWTH_FACTOR, MAX_CAPACITY);
        if (newCapacity <= capacity) {
            throw new IllegalStateException("粒子数组已达最大容量 " + MAX_CAPACITY);
        }

        posX = growArray(posX, newCapacity);
        posY = growArray(posY, newCapacity);
        posZ = growArray(posZ, newCapacity);
        prevPosX = growArray(prevPosX, newCapacity);
        prevPosY = growArray(prevPosY, newCapacity);
        prevPosZ = growArray(prevPosZ, newCapacity);

        velX = growArray(velX, newCapacity);
        velY = growArray(velY, newCapacity);
        velZ = growArray(velZ, newCapacity);
        if (dirX != null) {
            dirX = growArray(dirX, newCapacity);
            dirY = growArray(dirY, newCapacity);
            dirZ = growArray(dirZ, newCapacity);
        }
        accelX = growArray(accelX, newCapacity);
        accelY = growArray(accelY, newCapacity);
        accelZ = growArray(accelZ, newCapacity);
        dragCoeff = growArray(dragCoeff, newCapacity);

        rot = growArray(rot, newCapacity);
        rotRate = growArray(rotRate, newCapacity);
        rotAccel = growArray(rotAccel, newCapacity);

        width = growArray(width, newCapacity);
        height = growArray(height, newCapacity);
        prevWidth = growArray(prevWidth, newCapacity);
        prevHeight = growArray(prevHeight, newCapacity);
        r = growArray(r, newCapacity);
        g = growArray(g, newCapacity);
        b = growArray(b, newCapacity);
        a = growArray(a, newCapacity);
        u0 = growArray(u0, newCapacity);
        v0 = growArray(v0, newCapacity);
        u1 = growArray(u1, newCapacity);
        v1 = growArray(v1, newCapacity);
        sizeScale = growArray(sizeScale, newCapacity);

        age = growArray(age, newCapacity);
        maxLifetime = growArray(maxLifetime, newCapacity);
        alive = growArray(alive, newCapacity);

        random1 = growArray(random1, newCapacity);
        random2 = growArray(random2, newCapacity);
        random3 = growArray(random3, newCapacity);
        random4 = growArray(random4, newCapacity);

        collRadius = growArray(collRadius, newCapacity);
        collRestitution = growArray(collRestitution, newCapacity);
        collDrag = growArray(collDrag, newCapacity);
        collFlags = growArray(collFlags, newCapacity);

        this.capacity = newCapacity;
    }

    private static float[] growArray(float[] src, int newCapacity) {
        float[] dst = new float[newCapacity];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }

    private static boolean[] growArray(boolean[] src, int newCapacity) {
        boolean[] dst = new boolean[newCapacity];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }

    private static byte[] growArray(byte[] src, int newCapacity) {
        byte[] dst = new byte[newCapacity];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst;
    }

    // ==================== 核心操作 ====================

    /**
     * 分配一个新的粒子槽位，返回其索引。
     * 所有字段初始化为默认值。
     */
    public int allocate() {
        if (count >= capacity) grow();
        int slot = count;
        count++;

        posX[slot] = 0; posY[slot] = 0; posZ[slot] = 0;
        prevPosX[slot] = 0; prevPosY[slot] = 0; prevPosZ[slot] = 0;
        if (dirX != null) dirX[slot] = dirY[slot] = dirZ[slot] = 0;
        velX[slot] = 0; velY[slot] = 0; velZ[slot] = 0;
        accelX[slot] = 0; accelY[slot] = 0; accelZ[slot] = 0;
        dragCoeff[slot] = 0;
        rot[slot] = 0; rotRate[slot] = 0; rotAccel[slot] = 0;
        width[slot] = 0.25f; height[slot] = 0.25f;
        prevWidth[slot] = 0.25f; prevHeight[slot] = 0.25f;
        sizeScale[slot] = 1f;
        r[slot] = 1; g[slot] = 1; b[slot] = 1; a[slot] = 1;
        u0[slot] = 0; v0[slot] = 0; u1[slot] = 1; v1[slot] = 1;
        age[slot] = 0; maxLifetime[slot] = Float.MAX_VALUE;
        alive[slot] = true;
        random1[slot] = RANDOM.nextFloat();
        random2[slot] = RANDOM.nextFloat();
        random3[slot] = RANDOM.nextFloat();
        random4[slot] = RANDOM.nextFloat();

        collRadius[slot] = 0; collRestitution[slot] = 0; collDrag[slot] = 0; collFlags[slot] = 0;

        return slot;
    }

    /**
     * 标记指定索引的粒子为死亡（不立即回收，由 compact() 统一处理）。
     */
    public void markDead(int index) {
        if (index >= 0 && index < count) {
            alive[index] = false;
        }
    }

    /**
     * 检查指定索引的粒子是否存活。
     */
    public boolean isAlive(int index) {
        return index >= 0 && index < count && alive[index];
    }

    /**
     * 在 tick 开始时调用，保存上一 tick 的位置供渲染线程 lerp。
     */
    public void snapshotPositions() {
        System.arraycopy(posX, 0, prevPosX, 0, count);
        System.arraycopy(posY, 0, prevPosY, 0, count);
        System.arraycopy(posZ, 0, prevPosZ, 0, count);
    }

    /**
     * 在 tick 开始时调用，保存上一 tick 的尺寸供渲染线程 lerp。
     */
    public void snapshotSizes() {
        System.arraycopy(width, 0, prevWidth, 0, count);
        System.arraycopy(height, 0, prevHeight, 0, count);
    }

    /**
     * 新粒子生成后调用，将 prevPos 同步为当前 pos。
     * 避免渲染时从 (0,0,0) lerp 到实际位置。
     */
    public void initPrevPos(int index) {
        prevPosX[index] = posX[index];
        prevPosY[index] = posY[index];
        prevPosZ[index] = posZ[index];
    }

    /**
     * 新粒子生成后调用，将 prevSize 同步为当前 size。
     * 避免渲染时从默认尺寸 lerp 到实际尺寸。
     */
    public void initPrevSize(int index) {
        prevWidth[index] = width[index];
        prevHeight[index] = height[index];
    }

    /**
     * 批量紧凑：将所有存活粒子移动到数组前部，更新 count。
     * 仅在所有粒子遍历完成后、swap 之前调用一次。
     */
    public void compact() {
        int writeIdx = 0;
        for (int readIdx = 0; readIdx < count; readIdx++) {
            if (!alive[readIdx]) continue;
            if (writeIdx != readIdx) copySlotTo(readIdx, writeIdx);
            writeIdx++;
        }
        count = writeIdx;
    }

    private void copySlotTo(int src, int dst) {
        posX[dst] = posX[src];      posY[dst] = posY[src];      posZ[dst] = posZ[src];
        prevPosX[dst] = prevPosX[src]; prevPosY[dst] = prevPosY[src]; prevPosZ[dst] = prevPosZ[src];
        if (dirX != null) {
            dirX[dst] = dirX[src]; dirY[dst] = dirY[src]; dirZ[dst] = dirZ[src];
        }
        velX[dst] = velX[src];      velY[dst] = velY[src];      velZ[dst] = velZ[src];
        accelX[dst] = accelX[src];  accelY[dst] = accelY[src];  accelZ[dst] = accelZ[src];
        dragCoeff[dst] = dragCoeff[src];
        rot[dst] = rot[src];        rotRate[dst] = rotRate[src]; rotAccel[dst] = rotAccel[src];
        width[dst] = width[src];    height[dst] = height[src];
        prevWidth[dst] = prevWidth[src]; prevHeight[dst] = prevHeight[src];
        sizeScale[dst] = sizeScale[src];
        r[dst] = r[src]; g[dst] = g[src]; b[dst] = b[src]; a[dst] = a[src];
        u0[dst] = u0[src]; v0[dst] = v0[src]; u1[dst] = u1[src]; v1[dst] = v1[src];
        age[dst] = age[src];        maxLifetime[dst] = maxLifetime[src];
        alive[dst] = alive[src];
        random1[dst] = random1[src]; random2[dst] = random2[src];
        random3[dst] = random3[src]; random4[dst] = random4[src];
        collRadius[dst] = collRadius[src];
        collRestitution[dst] = collRestitution[src];
        collDrag[dst] = collDrag[src];
        collFlags[dst] = collFlags[src];
    }

    /**
     * 从源 ParticleArray 深拷贝所有粒子数据到此数组。
     * <p>
     * 用于双重缓冲的 startTick() 阶段：将当前渲染缓冲区的完整状态
     * 复制到 tick 缓冲区，确保每个 tick 在上一次状态基础上递进，
     * 而非每次从空数组重新开始。
     * <p>
     * 线程安全：仅由主线程调用（tick 线程），源 buffer 为 volatile 渲染缓冲区（只读）。
     *
     * @param src 源 ParticleArray（渲染缓冲区）
     */
    public void copyFrom(ParticleArray src) {
        int srcCount = src.count;
        if (srcCount == 0) {
            this.count = 0;
            return;
        }
        // 确保容量足够
        while (this.capacity < srcCount) grow();

        System.arraycopy(src.posX, 0, posX, 0, srcCount);
        System.arraycopy(src.posY, 0, posY, 0, srcCount);
        System.arraycopy(src.posZ, 0, posZ, 0, srcCount);
        System.arraycopy(src.prevPosX, 0, prevPosX, 0, srcCount);
        System.arraycopy(src.prevPosY, 0, prevPosY, 0, srcCount);
        System.arraycopy(src.prevPosZ, 0, prevPosZ, 0, srcCount);

        if (src.dirX != null) {
            ensureDirections();
            System.arraycopy(src.dirX, 0, dirX, 0, srcCount);
            System.arraycopy(src.dirY, 0, dirY, 0, srcCount);
            System.arraycopy(src.dirZ, 0, dirZ, 0, srcCount);
        } else if (dirX != null) {
            dirX = dirY = dirZ = null;
        }
        System.arraycopy(src.velX, 0, velX, 0, srcCount);
        System.arraycopy(src.velY, 0, velY, 0, srcCount);
        System.arraycopy(src.velZ, 0, velZ, 0, srcCount);
        System.arraycopy(src.accelX, 0, accelX, 0, srcCount);
        System.arraycopy(src.accelY, 0, accelY, 0, srcCount);
        System.arraycopy(src.accelZ, 0, accelZ, 0, srcCount);
        System.arraycopy(src.dragCoeff, 0, dragCoeff, 0, srcCount);

        System.arraycopy(src.rot, 0, rot, 0, srcCount);
        System.arraycopy(src.rotRate, 0, rotRate, 0, srcCount);
        System.arraycopy(src.rotAccel, 0, rotAccel, 0, srcCount);

        System.arraycopy(src.width, 0, width, 0, srcCount);
        System.arraycopy(src.height, 0, height, 0, srcCount);
        System.arraycopy(src.prevWidth, 0, prevWidth, 0, srcCount);
        System.arraycopy(src.prevHeight, 0, prevHeight, 0, srcCount);
        System.arraycopy(src.sizeScale, 0, sizeScale, 0, srcCount);
        System.arraycopy(src.r, 0, r, 0, srcCount);
        System.arraycopy(src.g, 0, g, 0, srcCount);
        System.arraycopy(src.b, 0, b, 0, srcCount);
        System.arraycopy(src.a, 0, a, 0, srcCount);
        System.arraycopy(src.u0, 0, u0, 0, srcCount);
        System.arraycopy(src.v0, 0, v0, 0, srcCount);
        System.arraycopy(src.u1, 0, u1, 0, srcCount);
        System.arraycopy(src.v1, 0, v1, 0, srcCount);

        System.arraycopy(src.age, 0, age, 0, srcCount);
        System.arraycopy(src.maxLifetime, 0, maxLifetime, 0, srcCount);
        System.arraycopy(src.alive, 0, alive, 0, srcCount);

        System.arraycopy(src.random1, 0, random1, 0, srcCount);
        System.arraycopy(src.random2, 0, random2, 0, srcCount);
        System.arraycopy(src.random3, 0, random3, 0, srcCount);
        System.arraycopy(src.random4, 0, random4, 0, srcCount);

        System.arraycopy(src.collRadius, 0, collRadius, 0, srcCount);
        System.arraycopy(src.collRestitution, 0, collRestitution, 0, srcCount);
        System.arraycopy(src.collDrag, 0, collDrag, 0, srcCount);
        System.arraycopy(src.collFlags, 0, collFlags, 0, srcCount);

        this.count = srcCount;
    }

    /**
     * 清空所有粒子。
     */
    public void clear() {
        count = 0;
    }

    // ==================== 渲染线程 lerp 访问 ====================

    /** 渲染线程调用 — 纯读，无副作用 */
    public float getRenderX(int index, float partialTick) {
        return prevPosX[index] + (posX[index] - prevPosX[index]) * partialTick;
    }

    /** 渲染线程调用 — 纯读，无副作用 */
    public float getRenderY(int index, float partialTick) {
        return prevPosY[index] + (posY[index] - prevPosY[index]) * partialTick;
    }

    /** 渲染线程调用 — 纯读，无副作用 */
    public float getRenderZ(int index, float partialTick) {
        return prevPosZ[index] + (posZ[index] - prevPosZ[index]) * partialTick;
    }

    /** 渲染线程调用 — 对 width 做 partialTick lerp */
    public float getRenderWidth(int index, float partialTick) {
        return prevWidth[index] + (width[index] - prevWidth[index]) * partialTick;
    }

    /** 渲染线程调用 — 对 height 做 partialTick lerp */
    public float getRenderHeight(int index, float partialTick) {
        return prevHeight[index] + (height[index] - prevHeight[index]) * partialTick;
    }

    // ==================== Getter/Setter ====================

    public int getCount() { return count; }
    public int getCapacity() { return capacity; }

    // 位置
    public float getPosX(int i) { return posX[i]; }
    public float getPosY(int i) { return posY[i]; }
    public float getPosZ(int i) { return posZ[i]; }
    public void setPos(int i, float x, float y, float z) { posX[i] = x; posY[i] = y; posZ[i] = z; }

    public float getPrevPosX(int i) { return prevPosX[i]; }
    public float getPrevPosY(int i) { return prevPosY[i]; }
    public float getPrevPosZ(int i) { return prevPosZ[i]; }

    // 速度
    private void ensureDirections() {
        if (dirX == null) {
            dirX = new float[capacity]; dirY = new float[capacity]; dirZ = new float[capacity];
        }
    }

    public void setDirection(int i, float x, float y, float z) {
        ensureDirections();
        dirX[i] = x; dirY[i] = y; dirZ[i] = z;
    }

    public float getDirX(int i) { return dirX == null ? 0 : dirX[i]; }
    public float getDirY(int i) { return dirY == null ? 0 : dirY[i]; }
    public float getDirZ(int i) { return dirZ == null ? 0 : dirZ[i]; }

    public float getVelX(int i) { return velX[i]; }
    public float getVelY(int i) { return velY[i]; }
    public float getVelZ(int i) { return velZ[i]; }
    public void setVel(int i, float x, float y, float z) { velX[i] = x; velY[i] = y; velZ[i] = z; }

    // 加速度
    public float getAccelX(int i) { return accelX[i]; }
    public float getAccelY(int i) { return accelY[i]; }
    public float getAccelZ(int i) { return accelZ[i]; }
    public void setAccel(int i, float x, float y, float z) { accelX[i] = x; accelY[i] = y; accelZ[i] = z; }
    public void setAccelX(int i, float v) { accelX[i] = v; }
    public void setAccelY(int i, float v) { accelY[i] = v; }
    public void setAccelZ(int i, float v) { accelZ[i] = v; }

    // 阻力
    public float getDragCoeff(int i) { return dragCoeff[i]; }
    public void setDragCoeff(int i, float v) { dragCoeff[i] = v; }

    // 旋转
    public float getRot(int i) { return rot[i]; }
    public void setRot(int i, float v) { rot[i] = v; }
    public float getRotRate(int i) { return rotRate[i]; }
    public void setRotRate(int i, float v) { rotRate[i] = v; }
    public float getRotAccel(int i) { return rotAccel[i]; }
    public void setRotAccel(int i, float v) { rotAccel[i] = v; }

    // 外观
    public float getWidth(int i) { return width[i]; }
    public void setWidth(int i, float v) { width[i] = v; }
    public float getHeight(int i) { return height[i]; }
    public void setHeight(int i, float v) { height[i] = v; }

    /**
     * 出生时烘焙的发射器尺寸倍率。默认 1（不缩放），世界模式发射时由发射器写入，
     * 局部空间模式保持 1（缩放由渲染期父矩阵承担，且该模式下碰撞被门控）。
     * 同时被 particle_appearance_billboard 的尺寸与 particle_motion_collision 的
     * 碰撞半径消费。
     */
    public float getSizeScale(int i) { return sizeScale[i]; }
    public void setSizeScale(int i, float v) { sizeScale[i] = v; }

    public float getR(int i) { return r[i]; }
    public void setR(int i, float v) { r[i] = v; }
    public float getG(int i) { return g[i]; }
    public void setG(int i, float v) { g[i] = v; }
    public float getB(int i) { return b[i]; }
    public void setB(int i, float v) { b[i] = v; }
    public float getA(int i) { return a[i]; }
    public void setA(int i, float v) { a[i] = v; }
    public void setColor(int i, float r, float g, float b, float a) {
        this.r[i] = r; this.g[i] = g; this.b[i] = b; this.a[i] = a;
    }

    public float getU0(int i) { return u0[i]; }
    public void setU0(int i, float v) { u0[i] = v; }
    public float getV0(int i) { return v0[i]; }
    public void setV0(int i, float v) { v0[i] = v; }
    public float getU1(int i) { return u1[i]; }
    public void setU1(int i, float v) { u1[i] = v; }
    public float getV1(int i) { return v1[i]; }
    public void setV1(int i, float v) { v1[i] = v; }
    public void setUV(int i, float u0, float v0, float u1, float v1) {
        this.u0[i] = u0; this.v0[i] = v0; this.u1[i] = u1; this.v1[i] = v1;
    }

    // 生命周期
    public float getAge(int i) { return age[i]; }
    public void setAge(int i, float v) { age[i] = v; }
    public float getMaxLifetime(int i) { return maxLifetime[i]; }
    public void setMaxLifetime(int i, float v) { maxLifetime[i] = v; }

    // 随机种子
    public float getRandom1(int i) { return random1[i]; }
    public float getRandom2(int i) { return random2[i]; }
    public float getRandom3(int i) { return random3[i]; }
    public float getRandom4(int i) { return random4[i]; }

    // 碰撞参数
    public float getCollRadius(int i) { return collRadius[i]; }
    public void setCollRadius(int i, float v) { collRadius[i] = v; }
    public float getCollRestitution(int i) { return collRestitution[i]; }
    public void setCollRestitution(int i, float v) { collRestitution[i] = v; }
    public float getCollDrag(int i) { return collDrag[i]; }
    public void setCollDrag(int i, float v) { collDrag[i] = v; }
    public byte getCollFlags(int i) { return collFlags[i]; }
    public void setCollFlags(int i, byte v) { collFlags[i] = v; }
}
