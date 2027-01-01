package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.api.SparkLevel
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.platform.PlatformGeometry
import cn.solarmoon.spark_core.physics.platform.PlatformSection
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection
import cn.solarmoon.spark_core.physics.terrain.SectionSnapshot
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage
import io.github.sweetzonzi.voxel_carve.api.VoxelBlockProvider
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve
import io.github.sweetzonzi.voxel_carve.api.VoxelMath
import io.github.sweetzonzi.voxel_carve.api.VoxelSliceVisitor
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta
import io.github.sweetzonzi.voxel_carve.api.async.VoxelDamageListener
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3

/**
 * Spark-Core Bullet 物理线程专用的地形 `16×16×16` 微体素读写桥接（委托给独立纯 Java 库 `VoxelCarve`）。
 *
 * 每个物理维度实例（[PhysicsLevel]）持有一个独立的 [PhysicsTerrainVoxels]，负责在不触碰主线程 `Level` 的前提下
 * 完成物理线程内的高频微体素射线采样与预测性雕刻：
 * - **零锁读己所写（Read-Your-Own-Writes）**：读取时直接合并 `PhysicsChunkSection.syncedMainHoles | pendingPhysicsHoles`；
 * - **预测性雕刻与崩塌对齐**：挖掘时使用 [VoxelMath] 纯函数计算单方块 `deltaMask`，立即写入 `pendingPhysicsHoles`，
 *   当剩余实心占比 `<= TerrainVoxelDamage.getCollapseRemainingRatio()` 时同步调用 `section.markRemoved(pos)`；
 * - **跨线程主线程回写**：通过 [VoxelCarveCollector.enqueueBlockDelta] 无锁投递预计算掩码及 [VoxelCarveOpMeta]，
 *   在物理同步窗口（物理线程 IDLE 间隙）由主线程零重算合入并下发轻量客户端原语包；
 * - **脏 Section 订阅**：通过 [registerVoxelDamageListener] 注册全局 [VoxelDamageListener]，接收主线程空洞变化
 *   与双端 `2×2×2` 半格碰撞变化的 Section 脏通知。
 *
 * ### 线程安全契约
 * - [registerVoxelDamageListener]：任意线程安全（幂等初始化）；
 * - 其余全部实例方法（[hasDamage]、[walkSolidSlices]、[carveSphere]、[carveTunnel]、[carveCone]）：
 *   **仅限对应 [physicsLevel] 的单一物理步进线程**调用，严禁跨线程并发调用同一实例。
 *
 * ### 使用示例（物理线程弹道求解）
 * ```kotlin
 * val voxels = physicsLevel.terrainVoxels
 * voxels.walkSolidSlices(rayStart, rayEnd, probeRadius = 0.04f) { slice ->
 *     val thicknessMeters = slice.thickness()
 *     consumePenetration(thicknessMeters, slice.solidFillRatio())
 * }
 * val profile = VoxelCarveProfile.rough(0.35f, seed).withScorch(0.4f)
 * val result = voxels.carveCone(entryPos, exitPos, 0.08f, 0.16f, profile)
 * ```
 *
 * @property physicsLevel 所属物理维度实例
 */
class PhysicsTerrainVoxels(private val physicsLevel: PhysicsLevel) {

    companion object {
        @Volatile
        private var listenerRegistered = false

        /**
         * 向 `VoxelCarve` 注册全局 [VoxelDamageListener]（幂等，仅首次调用生效）。
         *
         * 监听回调会将主线程的微体素损伤变动与双端 `2×2×2` 半格碰撞变动转发给对应 [PhysicsLevel] 的地形管理器。
         *
         * **线程安全**：任意线程安全（通常在 Spark-Core 模组初始化阶段调用）。
         */
        @JvmStatic
        fun registerVoxelDamageListener() {
            if (listenerRegistered) return
            listenerRegistered = true
            VoxelCarveCollector.registerListener(object : VoxelDamageListener {
                override fun onServerSectionDamageChanged(level: ServerLevel, sectionPos: SectionPos) {
                    val physics = SparkLevel.getPhysicsLevelOrNull(level) ?: return
                    physics.terrainManager.markVoxelDamageSectionDirty(sectionPos)
                    physics.platformTerrain?.invalidateVoxelDamage(sectionPos)
                }

                override fun onServerSectionCollisionChanged(level: ServerLevel, sectionPos: SectionPos) {
                    val physics = SparkLevel.getPhysicsLevelOrNull(level) ?: return
                    physics.terrainManager.markDirtySections(setOf(sectionPos))
                    physics.platformTerrain?.invalidate(sectionPos)
                }

                override fun onClientSectionCollisionChanged(level: Level, sectionPos: SectionPos) {
                    SparkLevel.getPhysicsLevelOrNull(level)?.terrainManager?.markDirtySections(setOf(sectionPos))
                }
            })
        }
    }

    private val physicsProvider = PhysicsVoxelBlockProvider(physicsLevel)
    private val platformProvider = PlatformVoxelBlockProvider()

    // ==================== 只读查询（物理线程） ====================

    /**
     * `O(1)` 判断指定方块在物理地形快照（`syncedMainHoles | pendingPhysicsHoles`）中是否存在微体素空洞损伤。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param worldPos 目标方块世界坐标
     * @return `true` 表示该方块已加载且存在微体素空洞；否则返回 `false`
     */
    fun hasDamage(worldPos: BlockPos): Boolean {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(worldPos) ?: return false
        return section.hasVoxelDamage(worldPos)
    }

    /**
     * 在物理线程沿 `start → end` 零 GC 逐片遍历含实心微体素的横向切片（严格从近到远）。
     *
     * 读取视图自动叠加主线程同步掩码与本物理步已挖掩码（Read-Your-Own-Writes）。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param start       射线起点（世界坐标，单位：米）
     * @param end         射线终点（世界坐标，单位：米）
     * @param probeRadius 探测截面半径（单位：米，非负；`0f` 表示中心细线）
     * @param visitor     切片回调，返回 `false` 立即终止遍历
     */
    fun walkSolidSlices(
        start: Vec3,
        end: Vec3,
        probeRadius: Float,
        visitor: VoxelSliceVisitor
    ) {
        VoxelMath.walkSolidSlices(physicsProvider, start, end, probeRadius, visitor)
    }

    /**
     * 在物理线程沿区块平台局部存储线段 `localStart → localEnd` 零 GC 逐片遍历含实心微体素的横向切片。
     *
     * 读取视图自动叠加该平台已挂载节的 `syncedMainHoles | pendingPhysicsHoles`（Read-Your-Own-Writes），
     * 并严格限定在 [surface] 所属平台的存储节内，不越界读取相邻船厂或普通地形。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param surface     命中的区块平台接触面（如 Sable / VS2 船体节）
     * @param localStart  线段起点（平台局部存储坐标，单位：米）
     * @param localEnd    线段终点（平台局部存储坐标，单位：米）
     * @param probeRadius 探测截面半径（单位：米，非负）
     * @param visitor     切片回调，返回 `false` 立即终止遍历
     */
    fun walkPlatformSolidSlices(
        surface: PlatformSection,
        localStart: Vec3,
        localEnd: Vec3,
        probeRadius: Float,
        visitor: VoxelSliceVisitor
    ) {
        platformProvider.bind(surface)
        try {
            VoxelMath.walkSolidSlices(platformProvider, localStart, localEnd, probeRadius, visitor)
        } finally {
            platformProvider.unbind()
        }
    }

    /**
     * 在物理线程对区块平台局部存储空间执行预测性球形微体素雕刻，并向服务端主线程无锁投递合入队列。
     *
     * 仅作用于 [surface] 所属平台的已挂载节；若触发崩塌阈值则同步标记预测移除。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param surface     命中的区块平台接触面
     * @param localCenter 球心（平台局部存储坐标，单位：米）
     * @param radius      球形半径（单位：米）
     * @param profile     边缘毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘统计结果
     */
    fun carvePlatformSphere(
        surface: PlatformSection,
        localCenter: Vec3,
        radius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        if (!TerrainVoxelDamage.isEnabled() || !radius.isFinite() || radius <= 0f) return VoxelCarveResult.EMPTY
        val qRadius = VoxelMath.quantizeRadius(radius)
        val effRadius = VoxelMath.dequantizeRadius(qRadius)
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY

        val collapseRatio = TerrainVoxelDamage.getCollapseRemainingRatio()
        val opMeta = VoxelCarveOpMeta.Sphere(localCenter, qRadius, profile)
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelMath.forEachBlockInSphere(localCenter, effRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carvePlatformSphereSingleBlock(
                surface, mutablePos, localCenter, effRadius, profile, opMeta, collapseRatio
            )
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    /**
     * 在物理线程对区块平台局部存储空间沿 `localStart → localEnd` 执行预测性圆台微体素雕刻，
     * 并向服务端主线程无锁投递合入队列。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param surface     命中的区块平台接触面
     * @param localStart  线段起点（平台局部存储坐标，单位：米）
     * @param localEnd    线段终点（平台局部存储坐标，单位：米）
     * @param startRadius 起点处截面半径（单位：米，非负）
     * @param endRadius   终点处截面半径（单位：米，非负）
     * @param profile     边缘毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘统计结果
     */
    fun carvePlatformCone(
        surface: PlatformSection,
        localStart: Vec3,
        localEnd: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        if (!TerrainVoxelDamage.isEnabled()) return VoxelCarveResult.EMPTY

        val collapseRatio = TerrainVoxelDamage.getCollapseRemainingRatio()
        val opMeta = VoxelCarveOpMeta.Cone(localStart, localEnd, startRadius, endRadius, profile)
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelMath.forEachBlockInCone(localStart, localEnd, startRadius, endRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carvePlatformConeSingleBlock(
                surface, mutablePos, localStart, localEnd, startRadius, endRadius, profile, opMeta, collapseRatio
            )
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    // ==================== 预测性挖掘（物理线程） ====================

    /**
     * 在物理线程预测性挖出以 [center] 为球心的球形缺口（自动跨方块边界）。
     *
     * 半径会先经 [VoxelMath.quantizeRadius] / [VoxelMath.dequantizeRadius] 按 `0.5mm` 精度量化（上限 `32.7675m`），
     * 确保物理线程、服务端主线程与客户端重放出的微体素掩码逐位一致；仅当底层世界为 [ServerLevel] 时向主线程投递合入队列。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param center  球心世界坐标（单位：米）
     * @param radius  球形半径（单位：米，需 `> 0` 且有限；非法值或配置禁用时返回 [VoxelCarveResult.EMPTY]）
     * @param profile 边缘毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘的聚合统计结果（其中 `collapsedBlocks` 为在物理侧触发预测 `markRemoved` 的方块数）
     */
    fun carveSphere(center: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        if (!TerrainVoxelDamage.isEnabled() || !radius.isFinite() || radius <= 0f) return VoxelCarveResult.EMPTY
        val qRadius = VoxelMath.quantizeRadius(radius)
        val effRadius = VoxelMath.dequantizeRadius(qRadius)
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY

        val collapseRatio = TerrainVoxelDamage.getCollapseRemainingRatio()
        val opMeta = VoxelCarveOpMeta.Sphere(center, qRadius, profile)
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelMath.forEachBlockInSphere(center, effRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveSphereSingleBlock(mutablePos, center, effRadius, profile, opMeta, collapseRatio)
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    /**
     * 在物理线程沿 `start → end` 预测性挖出等半径圆柱通道（等价于 `startRadius == endRadius` 的 [carveCone]）。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param start   线段起点（世界坐标，单位：米）
     * @param end     线段终点（世界坐标，单位：米）
     * @param radius  圆柱半径（单位：米，需 `> 0` 且有限）
     * @param profile 边缘毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘的聚合统计结果
     */
    fun carveTunnel(start: Vec3, end: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        return carveCone(start, end, radius, radius, profile)
    }

    /**
     * 在物理线程沿 `start → end` 预测性挖出变径圆台/锥形通道（入口半径 [startRadius] → 出口半径 [endRadius]）。
     *
     * 挖掘结果立即写入本地 `pendingPhysicsHoles` 以供本步后续物理射线立即可见，并在服务端维度下通过
     * [VoxelCarveCollector.enqueueBlockDelta] 无锁回传给主线程合入。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param start       线段起点（世界坐标，单位：米）
     * @param end         线段终点（世界坐标，单位：米）
     * @param startRadius 起点处截面半径（单位：米，非负）
     * @param endRadius   终点处截面半径（单位：米，非负；与 [startRadius] 至少其一 `> 0`）
     * @param profile     边缘毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘的聚合统计结果（配置禁用或无新增被挖体素时返回 [VoxelCarveResult.EMPTY]）
     */
    fun carveCone(
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        if (!TerrainVoxelDamage.isEnabled()) return VoxelCarveResult.EMPTY

        val collapseRatio = TerrainVoxelDamage.getCollapseRemainingRatio()
        val opMeta = VoxelCarveOpMeta.Cone(start, end, startRadius, endRadius, profile)
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelMath.forEachBlockInCone(start, end, startRadius, endRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveConeSingleBlock(mutablePos, start, end, startRadius, endRadius, profile, opMeta, collapseRatio)
            if (outcome > 0) {
                affected++
                newlyCarved += outcome
            } else if (outcome < 0) {
                affected++
                newlyCarved += -outcome
                collapsed++
            }
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    /**
     * 在物理线程预测性应用跨方块共享角点有符号场 [field]，并在服务端维度下通过
     * [VoxelCarveCollector.enqueueField] 无锁回传给主线程合入。
     *
     * 物理侧逐目标块合并进 `pendingPhysicsHoles` 以供本步后续射线立即 Read-Your-Own-Writes 可见，
     * 并在触发崩塌阈值时调用 `section.markRemoved(pos)`；主线程合入时按权威世界状态重算并执行统一悬空剪枝与客户端原语广播。
     *
     * **线程安全**：仅限物理线程调用。
     *
     * @param field   已量化的不可变共享角点场
     * @param profile 几何切面、毛刺与焦黑/红热视觉轮廓
     * @return 本次预测性挖掘的聚合统计结果
     */
    fun carveField(field: VoxelFieldCarve, profile: VoxelCarveProfile): VoxelCarveResult {
        if (!TerrainVoxelDamage.isEnabled() || field.targets().isEmpty()) return VoxelCarveResult.EMPTY

        val collapseRatio = TerrainVoxelDamage.getCollapseRemainingRatio()
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0

        for (pos in field.targets()) {
            val section = physicsLevel.terrainManager.getSectionForBlockPos(pos) ?: continue
            val snap = section.getBlockSnapshot(pos) ?: continue
            val state = snap.state
            if (!VoxelMath.isBlockStateCarvableStateless(state)) continue

            val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
            val solidMask = VoxelMath.getOriginalSolidMask(state)
            val solidCount = VoxelMath.getOriginalSolidCount(state)
            if (solidCount <= 0) continue

            val delta = VoxelMath.computeFieldDelta(
                pos, solidMask,
                section.getSyncedMainMask(localIdx),
                section.getPendingPhysicsMask(localIdx),
                field, profile
            ) ?: continue

            val carved = section.mergePendingPhysicsCarve(localIdx, delta, solidMask)
            if (carved <= 0) continue
            affected++
            newlyCarved += carved

            val remaining = VoxelMath.countRemainingSolid(
                solidMask,
                section.getSyncedMainMask(localIdx),
                section.getPendingPhysicsMask(localIdx)
            )
            if (remaining == 0 || remaining.toFloat() / solidCount.toFloat() <= collapseRatio) {
                section.markRemoved(pos)
                collapsed++
            }
        }

        val mcLevel = physicsLevel.mcLevel
        if (mcLevel is ServerLevel && (affected > 0 || !field.assumeEmpty().isEmpty())) {
            VoxelCarveCollector.enqueueField(mcLevel, field, profile)
        }
        return if (affected == 0) VoxelCarveResult.EMPTY else VoxelCarveResult(affected, newlyCarved, collapsed)
    }

    // ==================== 内部实现 ====================

    private fun carveSphereSingleBlock(
        pos: BlockPos,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        collapseRatio: Float
    ): Int {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(pos) ?: return 0
        val snap = section.getBlockSnapshot(pos) ?: return 0
        val state = snap.state
        if (!VoxelMath.isBlockStateCarvableStateless(state)) return 0

        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val solidMask = VoxelMath.getOriginalSolidMask(state)
        val solidCount = VoxelMath.getOriginalSolidCount(state)
        if (solidCount <= 0) return 0
        val delta = VoxelMath.computeSphereDelta(
            pos, solidMask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx),
            center, radius, profile
        ) ?: return 0

        return commitPhysicsDelta(section, pos.immutable(), localIdx, state, solidMask, solidCount, delta, opMeta, profile.quantizedScorch(), collapseRatio)
    }

    private fun carveConeSingleBlock(
        pos: BlockPos,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        collapseRatio: Float
    ): Int {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(pos) ?: return 0
        val snap = section.getBlockSnapshot(pos) ?: return 0
        val state = snap.state
        if (!VoxelMath.isBlockStateCarvableStateless(state)) return 0

        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val solidMask = VoxelMath.getOriginalSolidMask(state)
        val solidCount = VoxelMath.getOriginalSolidCount(state)
        if (solidCount <= 0) return 0
        val delta = VoxelMath.computeConeDelta(
            pos, solidMask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx),
            start, end, startRadius, endRadius, profile
        ) ?: return 0

        return commitPhysicsDelta(section, pos.immutable(), localIdx, state, solidMask, solidCount, delta, opMeta, profile.quantizedScorch(), collapseRatio)
    }

    private fun commitPhysicsDelta(
        section: PhysicsChunkSection,
        immutablePos: BlockPos,
        localIdx: Int,
        state: BlockState,
        solidMask: LongArray,
        solidCount: Int,
        deltaMask: LongArray,
        opMeta: VoxelCarveOpMeta,
        scorchLevel: Int,
        collapseRatio: Float
    ): Int {
        val newlyCarved = section.mergePendingPhysicsCarve(localIdx, deltaMask, solidMask)
        if (newlyCarved <= 0) return 0

        val mcLevel = physicsLevel.mcLevel
        if (mcLevel is ServerLevel) {
            VoxelCarveCollector.enqueueBlockDelta(mcLevel, immutablePos, state, deltaMask, scorchLevel, opMeta)
        }

        val remaining = VoxelMath.countRemainingSolid(
            solidMask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx)
        )
        val remainingRatio = remaining.toFloat() / solidCount.toFloat()
        if (remaining == 0 || remainingRatio <= collapseRatio) {
            section.markRemoved(immutablePos)
            return -newlyCarved
        }
        return newlyCarved
    }

    private fun carvePlatformSphereSingleBlock(
        surface: PlatformSection,
        pos: BlockPos,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        collapseRatio: Float
    ): Int {
        val geom = surface.geometryAt(pos.x, pos.y, pos.z) ?: return 0
        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val state = geom.stateAtIndex(localIdx) ?: return 0
        if (!VoxelMath.isBlockStateCarvableStateless(state)) return 0

        val solidMask = VoxelMath.getOriginalSolidMask(state)
        val solidCount = VoxelMath.getOriginalSolidCount(state)
        if (solidCount <= 0) return 0
        val delta = VoxelMath.computeSphereDelta(
            pos, solidMask,
            geom.getSyncedMainMask(localIdx),
            geom.getPendingPhysicsMask(localIdx),
            center, radius, profile
        ) ?: return 0

        return commitPlatformDelta(geom, pos.immutable(), localIdx, state, solidMask, solidCount, delta, opMeta, profile.quantizedScorch(), collapseRatio)
    }

    private fun carvePlatformConeSingleBlock(
        surface: PlatformSection,
        pos: BlockPos,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        collapseRatio: Float
    ): Int {
        val geom = surface.geometryAt(pos.x, pos.y, pos.z) ?: return 0
        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val state = geom.stateAtIndex(localIdx) ?: return 0
        if (!VoxelMath.isBlockStateCarvableStateless(state)) return 0

        val solidMask = VoxelMath.getOriginalSolidMask(state)
        val solidCount = VoxelMath.getOriginalSolidCount(state)
        if (solidCount <= 0) return 0
        val delta = VoxelMath.computeConeDelta(
            pos, solidMask,
            geom.getSyncedMainMask(localIdx),
            geom.getPendingPhysicsMask(localIdx),
            start, end, startRadius, endRadius, profile
        ) ?: return 0

        return commitPlatformDelta(geom, pos.immutable(), localIdx, state, solidMask, solidCount, delta, opMeta, profile.quantizedScorch(), collapseRatio)
    }

    private fun commitPlatformDelta(
        geom: PlatformGeometry,
        immutablePos: BlockPos,
        localIdx: Int,
        state: BlockState,
        solidMask: LongArray,
        solidCount: Int,
        deltaMask: LongArray,
        opMeta: VoxelCarveOpMeta,
        scorchLevel: Int,
        collapseRatio: Float
    ): Int {
        val newlyCarved = geom.mergePendingPhysicsCarve(localIdx, deltaMask, solidMask)
        if (newlyCarved <= 0) return 0

        val mcLevel = physicsLevel.mcLevel
        if (mcLevel is ServerLevel) {
            VoxelCarveCollector.enqueueBlockDelta(mcLevel, immutablePos, state, deltaMask, scorchLevel, opMeta)
        }

        val remaining = VoxelMath.countRemainingSolid(
            solidMask,
            geom.getSyncedMainMask(localIdx),
            geom.getPendingPhysicsMask(localIdx)
        )
        val remainingRatio = remaining.toFloat() / solidCount.toFloat()
        if (remaining == 0 || remainingRatio <= collapseRatio) {
            geom.markRemovedAtIndex(localIdx)
            return -newlyCarved
        }
        return newlyCarved
    }

    private class PlatformVoxelBlockProvider : VoxelBlockProvider {
        private var surface: PlatformSection? = null
        private var cachedSecX = Int.MIN_VALUE
        private var cachedSecY = Int.MIN_VALUE
        private var cachedSecZ = Int.MIN_VALUE
        private var cachedGeom: PlatformGeometry? = null

        fun bind(target: PlatformSection) {
            surface = target
            cachedSecX = Int.MIN_VALUE
            cachedSecY = Int.MIN_VALUE
            cachedSecZ = Int.MIN_VALUE
            cachedGeom = null
        }

        fun unbind() {
            surface = null
            cachedGeom = null
        }

        private fun resolveGeom(bx: Int, by: Int, bz: Int): PlatformGeometry? {
            val sx = bx shr 4
            val sy = by shr 4
            val sz = bz shr 4
            if (sx != cachedSecX || sy != cachedSecY || sz != cachedSecZ) {
                cachedSecX = sx
                cachedSecY = sy
                cachedSecZ = sz
                cachedGeom = surface?.geometryAt(bx, by, bz)
            }
            return cachedGeom
        }

        override fun getSolidBlockState(bx: Int, by: Int, bz: Int): BlockState? {
            val geom = resolveGeom(bx, by, bz) ?: return null
            val localIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
            val state = geom.stateAtIndex(localIdx) ?: return null
            return if (VoxelMath.getOriginalSolidCount(state) > 0) state else null
        }

        override fun getOriginalSolidMask(state: BlockState): LongArray = VoxelMath.getOriginalSolidMask(state)

        override fun isFullSolidCube(state: BlockState): Boolean = VoxelMath.isFullSolidCube(state)

        override fun hasHoleDamage(bx: Int, by: Int, bz: Int): Boolean {
            val geom = resolveGeom(bx, by, bz) ?: return false
            val localIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
            return geom.hasVoxelDamageAtIndex(localIdx)
        }

        override fun isHoleBitSet(bx: Int, by: Int, bz: Int, localIndex: Int): Boolean {
            val geom = resolveGeom(bx, by, bz) ?: return false
            val blockLocalIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
            return geom.isVoxelHoleBitSet(blockLocalIdx, localIndex)
        }
    }

    private class PhysicsVoxelBlockProvider(
        private val physicsLevel: PhysicsLevel
    ) : VoxelBlockProvider {
        private var cachedSecX = Int.MIN_VALUE
        private var cachedSecY = Int.MIN_VALUE
        private var cachedSecZ = Int.MIN_VALUE
        private var cachedSection: PhysicsChunkSection? = null
        private val lookupPos = BlockPos.MutableBlockPos()

        private fun resolveSection(bx: Int, by: Int, bz: Int): PhysicsChunkSection? {
            val sx = bx shr 4
            val sy = by shr 4
            val sz = bz shr 4
            if (sx != cachedSecX || sy != cachedSecY || sz != cachedSecZ) {
                cachedSecX = sx
                cachedSecY = sy
                cachedSecZ = sz
                cachedSection = physicsLevel.terrainManager.getSectionByCoords(sx, sz, sy)
            }
            return cachedSection
        }

        override fun getSolidBlockState(bx: Int, by: Int, bz: Int): BlockState? {
            val section = resolveSection(bx, by, bz) ?: return null
            lookupPos.set(bx, by, bz)
            val snap = section.getBlockSnapshot(lookupPos) ?: return null
            return if (VoxelMath.getOriginalSolidCount(snap.state) > 0) snap.state else null
        }

        override fun getOriginalSolidMask(state: BlockState): LongArray = VoxelMath.getOriginalSolidMask(state)

        override fun isFullSolidCube(state: BlockState): Boolean = VoxelMath.isFullSolidCube(state)

        override fun hasHoleDamage(bx: Int, by: Int, bz: Int): Boolean {
            val section = resolveSection(bx, by, bz) ?: return false
            val localIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
            return section.hasVoxelDamageAtIndex(localIdx)
        }

        override fun isHoleBitSet(bx: Int, by: Int, bz: Int, localIndex: Int): Boolean {
            val section = resolveSection(bx, by, bz) ?: return false
            val blockLocalIdx = SectionSnapshot.getIndexFromRelativePos(bx and 15, by and 15, bz and 15)
            return section.isVoxelHoleBitSet(blockLocalIdx, localIndex)
        }
    }
}
