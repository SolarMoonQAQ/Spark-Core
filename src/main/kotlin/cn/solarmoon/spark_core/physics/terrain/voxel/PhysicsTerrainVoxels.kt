package cn.solarmoon.spark_core.physics.terrain.voxel

import cn.solarmoon.spark_core.api.terrain.VoxelCarveProfile
import cn.solarmoon.spark_core.api.terrain.VoxelCarveResult
import cn.solarmoon.spark_core.api.terrain.VoxelSliceVisitor
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection
import cn.solarmoon.spark_core.physics.terrain.SectionSnapshot
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3

/**
 * 物理线程专用的地形微体素读写入口（挂在 [PhysicsLevel] 上，供投射物等物理线程逻辑使用）。
 *
 * - 读取时自动合并 `PhysicsChunkSection.syncedMainHoles | pendingPhysicsHoles`（零分配、无锁）；
 * - 挖掘时支持无缝跨越方块与 Section 边界，立即写入 `pendingPhysicsHoles` 供同帧后续射线感知，
 *   并在触及全局崩塌阈值时顺手调用 `section.markRemoved(pos)`；
 * - 同时将 [PendingBlockCarve] 入队给主线程 [LevelVoxelDamageManager]，在下一 tick 空闲窗口合入权威表。
 */
class PhysicsTerrainVoxels(private val physicsLevel: PhysicsLevel) {

    private val physicsProvider = PhysicsVoxelBlockProvider(physicsLevel)

    // ==================== 只读查询（物理线程） ====================

    fun hasDamage(worldPos: BlockPos): Boolean {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(worldPos) ?: return false
        return section.hasVoxelDamage(worldPos)
    }

    fun walkSolidSlices(
        start: Vec3,
        end: Vec3,
        probeRadius: Float,
        visitor: VoxelSliceVisitor
    ) {
        VoxelSliceWalker.walk(physicsProvider, start, end, probeRadius, visitor)
    }

    // ==================== 预测性挖掘（物理线程） ====================

    fun carveSphere(center: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled || !radius.isFinite() || radius <= 0f) return VoxelCarveResult.EMPTY
        val qRadius = VoxelBitMath.quantizeRadius(radius)
        val effRadius = VoxelBitMath.dequantizeRadius(qRadius)
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY

        val opMeta = VoxelCarveOpMeta.Sphere(center.x, center.y, center.z, qRadius, profile.roughness, profile.seed)
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelCarveMath.forEachBlockInSphere(center, effRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveSphereSingleBlock(mutablePos, center, effRadius, profile, opMeta, settings)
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

    fun carveTunnel(start: Vec3, end: Vec3, radius: Float, profile: VoxelCarveProfile): VoxelCarveResult {
        return carveCone(start, end, radius, radius, profile)
    }

    fun carveCone(
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile
    ): VoxelCarveResult {
        val settings = VoxelDamageSettings.current()
        if (!settings.enabled) return VoxelCarveResult.EMPTY

        val opMeta = VoxelCarveOpMeta.Cone(
            start.x, start.y, start.z, end.x, end.y, end.z,
            startRadius, endRadius, profile.roughness, profile.seed
        )
        var affected = 0
        var newlyCarved = 0
        var collapsed = 0
        val mutablePos = BlockPos.MutableBlockPos()

        VoxelCarveMath.forEachBlockInCone(start, end, startRadius, endRadius, profile) { bx, by, bz ->
            mutablePos.set(bx, by, bz)
            val outcome = carveConeSingleBlock(mutablePos, start, end, startRadius, endRadius, profile, opMeta, settings)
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

    // ==================== 内部实现 ====================

    private fun carveSphereSingleBlock(
        pos: BlockPos,
        center: Vec3,
        radius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        settings: VoxelDamageSettings.Snapshot
    ): Int {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(pos) ?: return 0
        val snap = section.getBlockSnapshot(pos) ?: return 0
        val state = snap.state
        if (!LevelVoxelDamageManager.isBlockStateCarvableStateless(state)) return 0

        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val solidEntry = VoxelSolidMaskCache.get(state)
        val delta = VoxelCarveMath.computeSphereDelta(
            pos, solidEntry.mask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx),
            center, radius, profile
        ) ?: return 0

        return commitPhysicsDelta(section, pos.immutable(), localIdx, state, solidEntry, delta, opMeta, settings)
    }

    private fun carveConeSingleBlock(
        pos: BlockPos,
        start: Vec3,
        end: Vec3,
        startRadius: Float,
        endRadius: Float,
        profile: VoxelCarveProfile,
        opMeta: VoxelCarveOpMeta,
        settings: VoxelDamageSettings.Snapshot
    ): Int {
        val section = physicsLevel.terrainManager.getSectionForBlockPos(pos) ?: return 0
        val snap = section.getBlockSnapshot(pos) ?: return 0
        val state = snap.state
        if (!LevelVoxelDamageManager.isBlockStateCarvableStateless(state)) return 0

        val localIdx = SectionSnapshot.getIndexFromRelativePos(pos.x and 15, pos.y and 15, pos.z and 15)
        val solidEntry = VoxelSolidMaskCache.get(state)
        val delta = VoxelCarveMath.computeConeDelta(
            pos, solidEntry.mask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx),
            start, end, startRadius, endRadius, profile
        ) ?: return 0

        return commitPhysicsDelta(section, pos.immutable(), localIdx, state, solidEntry, delta, opMeta, settings)
    }

    private fun commitPhysicsDelta(
        section: PhysicsChunkSection,
        immutablePos: BlockPos,
        localIdx: Int,
        state: BlockState,
        solidEntry: VoxelSolidMaskCache.Entry,
        deltaMask: LongArray,
        opMeta: VoxelCarveOpMeta,
        settings: VoxelDamageSettings.Snapshot
    ): Int {
        val newlyCarved = section.mergePendingPhysicsCarve(localIdx, deltaMask, solidEntry.mask)
        if (newlyCarved <= 0) return 0

        // 仅服务端物理世界向主线程权威表提交持久化/同步挖掘任务
        val mcLevel = physicsLevel.mcLevel
        if (mcLevel is ServerLevel) {
            LevelVoxelDamageManager.get(mcLevel).enqueuePhysicsCarve(
                PendingBlockCarve(immutablePos, state, deltaMask, opMeta)
            )
        }

        val remaining = VoxelBitMath.countRemainingSolid(
            solidEntry.mask,
            section.getSyncedMainMask(localIdx),
            section.getPendingPhysicsMask(localIdx)
        )
        val remainingRatio = remaining.toFloat() / solidEntry.solidCount.toFloat()
        if (remaining == 0 || remainingRatio <= settings.collapseRemainingRatio) {
            // 与现有方块级 markRemoved 对称：同帧后续射线立刻整块跳过
            section.markRemoved(immutablePos)
            return -newlyCarved
        }
        return newlyCarved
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
            return if (VoxelSolidMaskCache.getSolidCount(snap.state) > 0) snap.state else null
        }

        override fun getOriginalSolidMask(state: BlockState): LongArray = VoxelSolidMaskCache.getMask(state)

        override fun isFullSolidCube(state: BlockState): Boolean = VoxelSolidMaskCache.isFullCube(state)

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
