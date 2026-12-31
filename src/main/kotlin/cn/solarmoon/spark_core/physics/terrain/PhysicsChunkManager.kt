package cn.solarmoon.spark_core.physics.terrain

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.registry.common.SparkAttachments
import cn.solarmoon.spark_core.util.PPhase
import cn.solarmoon.spark_core.util.toVec3
import com.jme3.bullet.collision.PhysicsCollisionEvent
import com.jme3.bullet.collision.PhysicsCollisionListener
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.objects.PhysicsGhostObject
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Vector3f
import io.netty.util.internal.ConcurrentSet
import kotlinx.coroutines.*
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.AABB
import net.neoforged.neoforge.network.PacketDistributor
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 管理所有物理区块的加载、卸载和激活
 * 负责根据载具位置动态管理物理区块的激活状态
 * 所有耗时操作都在主线程执行，避免物理线程阻塞
 *
 * @property physicsLevel 所属物理世界
 */
class PhysicsChunkManager(
    private val physicsLevel: PhysicsLevel
): PhysicsCollisionListener {
    private enum class WeatherPhase {
        DRY, RAINING
    }

    private val activator = PhysicsGhostObject(SphereCollisionShape(2f))

    // 已加载的物理区块（包含构建状态）
    //
    // 必须是并发容器：主线程在 startBuildingChunks / unloadPhysicsChunk /
    // loadAndActivateChunkTerrain 做 insert/remove，物理线程通过 getBlockSnapshotAt 与
    // 流体查询读它。早前是普通 LinkedHashMap，HashMap 扩容迁移期间被并发读虽不再死循环，
    // 但「读到 null / 读到旧数据」是允许的后果；更大的风险是主线程一边迭代一边被 remove
    // 触发 CME。流体批量采样会把访问频率从「每帧几次」放大到「每帧每艘船 × N 个静力点」，
    // 暴露面放大 2~3 个数量级，故先堵掉结构性风险。
    private val loadedChunks = ConcurrentHashMap<ChunkPos, PhysicsChunk>()

    // Minecraft已加载的区块（不构建物理表示）
    private val mcLoadedChunks = mutableMapOf<ChunkPos, LevelChunk>()

    // 脏section管理
    private val dirtySections = ConcurrentSet<SectionPos>()

    // 地形构建线程池
    private val terrainBuilderExecutor = Executors.newFixedThreadPool( // 实测大部分时候地形构建线程限制，单核即可
        (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1).coerceAtMost(1)
    ) { r -> Thread(r, "TerrainShapeBuilder-${physicsLevel.name}") }.asCoroutineDispatcher()

    val terrainBuilderScope = CoroutineScope(
        terrainBuilderExecutor + SupervisorJob() +
                CoroutineExceptionHandler { _, exception ->
                    SparkCore.LOGGER.error("地形构建线程异常", exception)
                }
    )

    // 配置参数
    private val buildRadius = 2 // 构建半径（区块数）
    private val activationRadius = 2 // 激活半径（方块数）
    @Volatile
    private var weatherEpoch = 0
    private var lastWeatherPhase = currentWeatherPhase()

    // ===== 区块实体方块高程索引（Phase 1） =====

    /** 区块高程索引，内存常驻，供物理线程查询未加载区块的地形信息。 */
    val chunkHeightIndex = ChunkHeightIndex()

    // ===== 预约调度系统（Phase 2.7，基于 MC Ticket） =====

    /**
     * 每个 chunk 的最晚过期物理步（同一 chunk 多次调度取最大）。
     *
     * 取最大值是租约语义：续期可以延长、不能缩短，因此只要还有一方在有效期内重新登记，
     * 这个区块就不会被提前释放。
     */
    private val chunkExpireTicks = ConcurrentHashMap<ChunkPos, Int>()

    /**
     * terrain 调度为每个 chunk 需要激活的 section Y 范围（多来源取并集）。
     *
     * 只增不减直到该区块被释放：多来源（多发弹、首段与视界）各自登记自己的窗口，读时取并集，
     * 任何一方还在有效期内就保持激活。停用只发生在 [releaseChunkTerrain] 之后由
     * [updateActivation] 观察到"已无任何来源"时，因此持有期内不会出现"停用尾部 + 启用新段"的往返。
     */
    private val terrainRanges = ConcurrentHashMap<ChunkPos, MutableSet<IntRange>>()

    /**
     * API 强制路径缓存的地形构建请求。
     * scheduleTerrain 不再立即执行 loadAndActivateChunkTerrain，
     * 而是缓存到此处，等待 requestStep() 统一在主线程、物理线程 IDLE 时消费。
     * 构建以区块为单位；激活范围只由当前各来源的持有记录决定。
     */
    private val pendingBuildRequests = ConcurrentHashMap.newKeySet<ChunkPos>()

    // ===== 动态物体（载具）占用区块保活注册表 =====

    /**
     * 动态物体（载具）占用的区块与 section Y 范围。
     * 被占用的区块不卸载（MC ticket 保活）且该 Y 范围保持激活，直到物体释放。
     * 每个区块按持有者 UUID 记录当前 section Y 范围；同一持有者更新时替换自己的范围。
     *
     * 仅供主线程调用（载具服务端 preTick 中更新），使用并发容器仅为防御。
     */
    private val vehicleHeldRanges = ConcurrentHashMap<ChunkPos, MutableMap<UUID, IntRange>>()

    /**
     * 上次 updateActivation 处理后仍有激活 section 的 chunk 集合（主线程独占，可变）。
     * 用于增量遍历：每 tick 只检查“激活候选”（载具/terrain/动态物体占用范围 ∪ 上次激活过的 chunk），
     * 避免对全部已加载 chunk（数百个）做无意义的范围匹配。
     * 每次 updateActivation 末尾整体重建，卸载/过期 chunk 自动清除。
     */
    private val activeChunks = mutableSetOf<ChunkPos>()

    // 性能统计
    private val totalSections: Int
        get() = loadedChunks.values.sumOf { it.getTotalSectionCount() }
    private val activeSections: Int
        get() = loadedChunks.values.sumOf { it.getActiveSectionCount() }

    init {
        activator.addCollideWithGroup(CollisionGroups.PHYSICS_BODY)
    }

    /**
     * 当前天气版本号，用于 section 的湿滑缓存刷新去重
     */
    fun currentWeatherEpoch(): Int = weatherEpoch

    /**
     * 在主线程每 tick 调用：
     * - 检测天气阶段（晴/雨）是否变化
     * - 若变化，仅刷新当前已激活 section 的湿滑系数
     */
    fun updateWeatherSlipIfNeeded() {
        val newPhase = currentWeatherPhase()
        if (newPhase == lastWeatherPhase) return
        lastWeatherPhase = newPhase
        weatherEpoch++
        refreshActiveSectionSlip()
    }

    private fun currentWeatherPhase(): WeatherPhase {
        return if (physicsLevel.mcLevel.isRaining) WeatherPhase.RAINING else WeatherPhase.DRY
    }

    /**
     * 仅刷新活跃 section，避免走重型重建路径
     */
    private fun refreshActiveSectionSlip() {
        val minSection = physicsLevel.mcLevel.minSection
        val maxSection = physicsLevel.mcLevel.maxSection
        loadedChunks.values.forEach { chunk ->
            for (sectionY in minSection until maxSection) {
                val section = chunk.getSection(sectionY) ?: continue
                if (section.isActive) {
                    section.refreshSlipIfNeeded(weatherEpoch)
                }
            }
        }
    }

    /**
     * 卸载指定区块的物理表示
     */
    fun unloadPhysicsChunk(chunkPos: ChunkPos) {
        // 被动态物体占用的区块不卸载（保活）
        if (vehicleHeldRanges.containsKey(chunkPos)) return
        val chunk = loadedChunks[chunkPos] ?: return

        // 从脏section集合中移除该区块的所有section
        dirtySections.removeAll { it == chunkPos }

        // 移出 loadedChunks 再卸载
        loadedChunks.remove(chunkPos)
        chunk.unload()
    }

    /**
     * 根据刚体位置更新构建范围
     */
    fun updateBuild(boundingBoxes: List<AABB>) {

        // 1. 收集需要构建的区块
        val chunksToBuild = collectChunksToBuild(boundingBoxes)

        // 2. 开始构建新区块
        startBuildingChunks(chunksToBuild)

    }

    /**
     * 收集所有需要构建的区块
     */
    private fun collectChunksToBuild(boundingBoxes: List<AABB>): Set<ChunkPos> {
        val chunksToBuild = mutableSetOf<ChunkPos>()

        boundingBoxes.forEach { aabb ->
            // 忽视超出可建造范围的AABB
            val minY = SectionPos.blockToSectionCoord(aabb.minY.toInt())
            val maxY = SectionPos.blockToSectionCoord(aabb.maxY.toInt())
            if (minY > physicsLevel.mcLevel.maxSection + 1 || maxY < physicsLevel.mcLevel.minSection - 1) return@forEach
            // 计算构建范围的区块坐标
            val minBuildX = SectionPos.blockToSectionCoord(aabb.minX.toInt()) - buildRadius
            val maxBuildX = SectionPos.blockToSectionCoord(aabb.maxX.toInt()) + buildRadius
            val minBuildZ = SectionPos.blockToSectionCoord(aabb.minZ.toInt()) - buildRadius
            val maxBuildZ = SectionPos.blockToSectionCoord(aabb.maxZ.toInt()) + buildRadius

            // 收集范围内的所有区块
            for (chunkX in minBuildX..maxBuildX) {
                for (chunkZ in minBuildZ..maxBuildZ) {
                    val chunkPos = ChunkPos(chunkX, chunkZ)
                    if (chunkPos in mcLoadedChunks) {
                        chunksToBuild.add(chunkPos)
                    }
                }
            }
        }

        return chunksToBuild
    }

    /**
     * 开始构建新区块
     */
    private fun startBuildingChunks(chunksToBuild: Set<ChunkPos>) {
        chunksToBuild.forEach { chunkPos ->
            // 如果区块未构建，开始构建
            if (!loadedChunks.containsKey(chunkPos)) {
                val mcChunk = mcLoadedChunks[chunkPos] ?: return@forEach
                val chunk = PhysicsChunk(chunkPos, physicsLevel, mcChunk)
                chunk.load()
                loadedChunks[chunkPos] = chunk
            }
        }
    }

    /**
     * 在物理线程中获取指定世界位置的方块快照
     * 用于碰撞处理等物理计算
     *
     * @param worldPos 世界坐标
     * @return 方块快照，如果位置无效或没有碰撞体积则返回null
     */
    fun getBlockSnapshotAt(worldPos: BlockPos): SectionSnapshot.BlockSnapshot? {
        val section = getSectionForBlockPos(worldPos) ?: return null
        return section.getBlockSnapshot(worldPos)
    }

    // ========== 流体查询（物理线程） ==========

    /**
     * 按 chunk/section 坐标直接取 section，供批量查询在缓存未命中时使用。
     *
     * 注意：**不要**在批量路径里逐点调用 `getSectionForBlockPos` —— 它每次分配一个
     * `ChunkPos`。静力采样点是一团连续偏移，绝大多数点落在同一 chunk 同一 section 上，
     * [sampleFluidBatch] 内部自带缓存，命中率极高。
     */
    fun getSectionByCoords(chunkX: Int, chunkZ: Int, sectionY: Int): PhysicsChunkSection? {
        return loadedChunks[ChunkPos(chunkX, chunkZ)]?.getSection(sectionY)
    }

    /**
     * 采样某点的流体状态。
     *
     * @return null = 该点无流体（含 section 未加载 / 无流体索引 / 点在液面之上）
     */
    fun sampleFluid(x: Double, y: Double, z: Double): FluidSample? {
        val scratch = FloatArray(1)
        val id = sampleFluidId(x, y, z, scratch)
        if (id < 0) return null
        return FluidSample(id, scratch[0], (scratch[0] - y).toFloat())
    }

    /** 该点是否浸没在流体中 */
    fun isSubmerged(x: Double, y: Double, z: Double): Boolean =
        sampleFluidId(x, y, z, FloatArray(1)) >= 0

    /**
     * 批量采样（**推荐路径**）。
     *
     * 内部缓存上一次命中的 chunk 与 section，不经过 `getSectionForBlockPos`，
     * 且不复用 `SectionSnapshot.getRelativePos()`（那是 clamp 语义，会把跨界采样点
     * 静默夹到边界格、返回邻格的水面高度）。
     *
     * @param points  `[x0,y0,z0, x1,y1,z1, ...]`
     * @param outIds  输出 fluid 全局 id，-1 = 无
     * @param outSy   输出液面世界 Y，无则 `Float.NEGATIVE_INFINITY`
     * @return 命中数量
     */
    fun sampleFluidBatch(points: DoubleArray, outIds: IntArray, outSy: FloatArray): Int {
        val n = points.size / 3
        require(outIds.size >= n && outSy.size >= n) {
            "outIds/outSy must be at least points.size / 3 = $n"
        }
        var lastChunkKey = Long.MIN_VALUE
        var lastChunk: PhysicsChunk? = null
        var lastSectionY = Int.MIN_VALUE
        var lastIdx: SectionFluidIndex? = null
        var lastY0 = 0
        val scratch = FloatArray(1)
        var hits = 0
        var i = 0
        for (k in 0 until n) {
            val x = points[i]
            val y = points[i + 1]
            val z = points[i + 2]
            i += 3

            val fx = Math.floor(x).toInt()
            val fy = Math.floor(y).toInt()
            val fz = Math.floor(z).toInt()
            val cx = fx shr 4
            val cz = fz shr 4
            val sy = fy shr 4

            val chunkKey = ChunkPos.asLong(cx, cz)
            if (chunkKey != lastChunkKey) {
                lastChunkKey = chunkKey
                lastChunk = loadedChunks[ChunkPos(cx, cz)]
                lastSectionY = Int.MIN_VALUE      // 强制重新定位 section
                lastIdx = null
            }
            if (sy != lastSectionY) {
                lastSectionY = sy
                lastIdx = lastChunk?.getSection(sy)?.getFluidIndex()
                lastY0 = sy shl 4
            }

            val idx = lastIdx
            if (idx != null) {
                val lx = fx - (cx shl 4)
                val ly = fy - (sy shl 4)
                val lz = fz - (cz shl 4)
                // strict 越界判定：越界 ≠「无水」，而是本次查询定位错误
                if (lx in 0..15 && ly in 0..15 && lz in 0..15) {
                    val id = idx.sampleLocal(lx, ly, lz, lastY0, y, scratch)
                    if (id >= 0) {
                        outIds[k] = id
                        outSy[k] = scratch[0]
                        hits++
                        continue
                    }
                }
            }
            outIds[k] = -1
            outSy[k] = Float.NEGATIVE_INFINITY
        }
        return hits
    }

    /**
     * 单次采样的内部实现：返回 fluid 全局 id（-1 = 无），液面世界 Y 写入 [outSurface]。
     */
    private fun sampleFluidId(x: Double, y: Double, z: Double, outSurface: FloatArray): Int {
        val fx = Math.floor(x).toInt()
        val fy = Math.floor(y).toInt()
        val fz = Math.floor(z).toInt()
        val cx = fx shr 4
        val cz = fz shr 4
        val sy = fy shr 4
        val idx = getSectionByCoords(cx, cz, sy)?.getFluidIndex() ?: return -1

        val lx = fx - (cx shl 4)
        val ly = fy - (sy shl 4)
        val lz = fz - (cz shl 4)
        // strict：越界直接判定为「无」，绝不 clamp（clamp 会返回另一个格子的数据）
        if (lx < 0 || lx > 15 || ly < 0 || ly > 15 || lz < 0 || lz > 15) return -1
        return idx.sampleLocal(lx, ly, lz, sy shl 4, y, outSurface)
    }

    /**
     * 根据BoundingBox列表更新区块激活状态
     * 统一激活所有BoundingBox范围内的section，停用范围外的section
     *
     * 增量遍历优化：仅检查“激活候选”chunk（载具激活范围 ∪ terrain 调度 ∪ 动态物体占用 ∪ 上次激活过的 chunk），
     * 不再对全部已加载 chunk（数百个）做范围匹配，避免每 tick 数万次无效判断。
     */
    fun updateActivation(boundingBoxes: List<AABB>) {
        // 使用Map记录每个区块需要激活的Y范围
        val activationMap = mutableMapOf<ChunkPos, MutableSet<IntRange>>()

        // 收集所有需要激活的区块和section范围（boundingBoxes 为空时 activationMap 也为空）
        boundingBoxes.forEach { aabb ->
            // 忽视超出可建造范围的AABB
            val minY = SectionPos.blockToSectionCoord((aabb.minY - activationRadius).toInt())
            val maxY = SectionPos.blockToSectionCoord((aabb.maxY + activationRadius).toInt())
            if (minY > physicsLevel.mcLevel.maxSection || maxY < physicsLevel.mcLevel.minSection) return@forEach
            // 计算BoundingBox覆盖的区块和section范围
            val minChunkX = SectionPos.blockToSectionCoord((aabb.minX - activationRadius).toInt())
            val maxChunkX = SectionPos.blockToSectionCoord((aabb.maxX + activationRadius).toInt())
            val minChunkZ = SectionPos.blockToSectionCoord((aabb.minZ - activationRadius).toInt())
            val maxChunkZ = SectionPos.blockToSectionCoord((aabb.maxZ + activationRadius).toInt())

            // 计算BoundingBox覆盖的section Y范围
            val minSectionY = SectionPos.blockToSectionCoord((aabb.minY - activationRadius).toInt())
            val maxSectionY = SectionPos.blockToSectionCoord((aabb.maxY + activationRadius).toInt())
            val sectionRange = minSectionY..maxSectionY

            // 为每个受影响的区块添加激活范围
            for (chunkX in minChunkX..maxChunkX) {
                for (chunkZ in minChunkZ..maxChunkZ) {
                    val chunkPos = ChunkPos(chunkX, chunkZ)
                    activationMap.getOrPut(chunkPos) { mutableSetOf() }.add(sectionRange)
                }
            }
        }

        // 收集激活候选：载具激活范围 ∪ terrain 调度 ∪ 动态物体占用 ∪ 上次激活过的 chunk
        val candidates = HashSet<ChunkPos>(activationMap.size + terrainRanges.size + vehicleHeldRanges.size + activeChunks.size + 8)
        candidates.addAll(activationMap.keys)
        candidates.addAll(terrainRanges.keys)
        candidates.addAll(vehicleHeldRanges.keys)
        candidates.addAll(activeChunks)

        val nextActiveChunks = HashSet<ChunkPos>()
        candidates.forEach { chunkPos ->
            val chunk = loadedChunks[chunkPos] ?: return@forEach

            // terrain 调度为该 chunk 激活的 Y 范围（多来源取并集，若有）
            val terrainRangesForChunk = terrainRanges[chunkPos]
            // 载具为该 chunk 需要的 Y 范围（若有）
            val vehicleRanges = activationMap[chunkPos]
            // 动态物体占用的保活 Y 范围（若有）
            val heldRanges = vehicleHeldRanges[chunkPos]?.values

            if (vehicleRanges.isNullOrEmpty() && terrainRangesForChunk.isNullOrEmpty() && heldRanges.isNullOrEmpty()) {
                // 既无载具需要也无 terrain 调度，停用
                chunk.deactivateAll()
            } else {
                // 合并载具范围 ∪ terrain 调度范围 ∪ 动态物体占用范围
                val allRanges = mutableSetOf<IntRange>()
                vehicleRanges?.let { allRanges.addAll(it) }
                terrainRangesForChunk?.let { allRanges.addAll(it) }
                heldRanges?.let { allRanges.addAll(it) }
                val mergedRanges = mergeRanges(allRanges)
                chunk.activateSectionsInRanges(mergedRanges)
                if (chunk.hasActiveSections()) nextActiveChunks.add(chunkPos)
            }
        }

        // 整体重建活跃集合（卸载/过期 chunk 自动清除）
        activeChunks.clear()
        activeChunks.addAll(nextActiveChunks)
    }

    /**
     * 合并重叠的IntRange
     */
    private fun mergeRanges(ranges: Set<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()

        val sortedRanges = ranges.sortedBy { it.first }
        val merged = mutableListOf<IntRange>()
        var currentRange = sortedRanges.first()

        for (range in sortedRanges.drop(1)) {
            if (range.first <= currentRange.last + 1) {
                // 范围重叠或相邻，合并
                currentRange = currentRange.first..maxOf(currentRange.last, range.last)
            } else {
                // 不重叠，保存当前范围并开始新的
                merged.add(currentRange)
                currentRange = range
            }
        }
        merged.add(currentRange)

        return merged
    }

    /**
     * 向后兼容的重载方法，接受单个焦点位置
     */
    fun updateActivation(focusPos: Vector3f) {
        // 创建以焦点位置为中心的BoundingBox
        val halfSize = 16.0 // 区块半径转换为方块数
        val aabb = AABB(
            focusPos.x - halfSize, focusPos.y - halfSize, focusPos.z - halfSize,
            focusPos.x + halfSize, focusPos.y + halfSize, focusPos.z + halfSize
        )
        updateActivation(listOf(aabb))
    }

    /**
     * 获取指定位置的物理section
     */
    fun getSectionForBlockPos(blockPos: BlockPos): PhysicsChunkSection? {
        val chunkPos = ChunkPos(blockPos)
        return loadedChunks[chunkPos]?.getSectionForBlockPos(blockPos)
    }

    /**
     * 处理区块加载事件（主线程调用）
     *
     * 除了存入 mcLoadedChunks，还计算并写入区块高程索引。
     */
    fun onChunkLoaded(chunkPos: ChunkPos, chunk: LevelChunk) {
        if (isStorage(chunkPos.x, chunkPos.z)) return
        if (chunkPos in mcLoadedChunks) return
        mcLoadedChunks[chunkPos] = chunk
        // 计算并写入区块实体方块高程索引
        chunkHeightIndex.computeAndPut(chunk, physicsLevel.mcLevel)
    }

    /**
     * 处理区块卸载事件（主线程调用）。
     *
     * 注意：不删除 chunkHeightIndex 中的索引条目。
     * 区块卸载后内存索引仍然保留，供物理线程查询未加载区块的地形信息（空间换时间）。
     */
    fun onChunkUnloaded(chunkPos: ChunkPos) {
        if (isStorage(chunkPos.x, chunkPos.z)) return
        mcLoadedChunks.remove(chunkPos)
        unloadPhysicsChunk(chunkPos)
    }

    /**
     * 批量处理方块更新事件
     */
    fun onBlockUpdated(blockPositions: Set<BlockPos>) {
        val dirtySections = mutableSetOf<SectionPos>()
        // 收集受影响的 section，并按 chunk 分组以更新高程索引
        val chunkAffectedSections = mutableMapOf<ChunkPos, MutableSet<Int>>()
        blockPositions.forEach { blockPos ->
            val sectionPos = SectionPos.of(blockPos)
            dirtySections.add(sectionPos)
            if (isStorage(sectionPos.x(), sectionPos.z())) return@forEach
            // 记录该 chunk 中受影响的 sectionY
            val chunkPos = ChunkPos(blockPos)
            chunkAffectedSections.getOrPut(chunkPos) { mutableSetOf() }.add(sectionPos.y())

            physicsLevel.submitDeduplicatedTask("terrain_update_activate_${blockPos.toShortString()}", PPhase.ALL) {
                // 幽灵体位置是方块中心的绝对坐标；`+0.5` 在 ≳3e7 格处会被 float 直接吃掉（决策 D4）
                activator.setPhysicsLocationDp(
                    blockPos.toVec3().add(0.5, 0.5, 0.5).toVec3d()
                )
                physicsLevel.world.contactTest(activator, this)
            }
        }
        markDirtySections(dirtySections)

        // 增量更新受影响的 chunk 的高程索引
        for ((chunkPos, sectionYs) in chunkAffectedSections) {
            val mcChunk = mcLoadedChunks[chunkPos] ?: continue
            for (sectionY in sectionYs) {
                chunkHeightIndex.updateSection(chunkPos, mcChunk, physicsLevel.mcLevel, sectionY)
            }
        }
    }

    // ========== Attachment 持久化 ==========

    /**
     * 将区块高程索引持久化到 ServerLevel 的 Attachment 中。
     * 在 LevelEvent.Save 时调用。
     */
    fun saveToAttachment(serverLevel: ServerLevel) {
        serverLevel.setData(
            SparkAttachments.CHUNK_SOLID_INTERVALS,
            chunkHeightIndex.toPersistentMap()
        )
    }

    /**
     * 从 ServerLevel 的 Attachment 中恢复区块高程索引。
     * 在 PhysicsLevelInitEvent 时调用。
     */
    fun loadFromAttachment(level: Level) {
        val data = level.getData(
            SparkAttachments.CHUNK_SOLID_INTERVALS
        )
        if (data.isNotEmpty()) {
            data.keys.removeIf { isStorage(ChunkPos.getX(it), ChunkPos.getZ(it)) }
            chunkHeightIndex.loadFromPersistentMap(data)
        }
    }

    // ========== 预约调度实现（基于 MC Ticket 系统，内部方法仅主线程调用） ==========

    /**
     * 预约加载指定区块的指定 Y 范围地形，并在保持一定物理步后自动释放。
     *
     * 立即添加 MC ticket，并把 Y 范围登记为激活来源、把构建请求排进 `pendingBuildRequests`
     * （构建与激活都等到同一个 `requestStep` 里处理，激活目标集只由 [updateActivation] 决定）。
     * 同一 chunk 上的多次调度按来源取并集：范围累加、过期取最晚，因此任何一方还在有效期内
     * 该区块就保持加载与激活。
     *
     * @param chunkPos 目标区块
     * @param yRange 需要加载的 section Y 范围（section 坐标）
     * @param holdTicks 从登记时刻起保持多少**物理步**（与 physicsLevel.tickCount 比较）。逾时自动释放。
     *                  上限受 MC 票的寿命约束：本方法只加票、不续期，票的寿命是 1200 **游戏 tick**，
     *                  而物理步以 `dynamicRepeat` 个/游戏 tick 的速度推进，所以 holdTicks 最多只能是
     *                  `1200 × dynamicRepeat`（标称 5 → 6000 物理步；降频到 1 时收缩到 1200）。
     *                  超过这个值会在租约到点之前先丢票，chunk 可能被卸载而 chunkExpireTicks 仍持有。
     *
     * 调用线程：仅主线程。
     *           跨线程调用方应通过 SparkLevel.scheduleChunkLoad 外观（内部已投递主线程）。
     */
    fun scheduleTerrain(chunkPos: ChunkPos, yRange: IntRange, holdTicks: Int) {
        val currentTick = physicsLevel.tickCount
        val expireTick = currentTick + holdTicks

        // 1. 过期取最晚——续期可以延长、不能缩短
        chunkExpireTicks.merge(chunkPos, expireTick) { old, new -> maxOf(old, new) }

        // 1b. 记录该来源的激活范围（多来源取并集，供 updateActivation 合并）
        terrainRanges.getOrPut(chunkPos, ::mutableSetOf).add(yRange)

        // 2. 添加 MC ticket 强制加载该 chunk
        val serverLevel = physicsLevel.mcLevel as? ServerLevel ?: return
        serverLevel.chunkSource.addRegionTicket(
            SPARK_TERRAIN_TICKET, chunkPos, 2, chunkPos, true
        )

        // 3. 不立即构建，缓存构建请求，等待 requestStep() 统一处理（确保物理线程 IDLE）
        pendingBuildRequests.add(chunkPos)
    }

    /**
     * 取消对某区块的全部 terrain 调度请求，并在没有其它来源持有时摘票。
     * PhysicsChunk 由 MC 自然卸载时通过 onChunkUnloaded 自动清理。
     *
     * 调用方：SparkLevel.cancelChunkLoad（Level 公开 API）。
     * 语义：取消该 chunk 上**所有** terrain 调度的范围登记与过期时刻——它不区分来源，
     * 一发弹提前取消会把同一区块上其它弹丸的窗口一起清掉；载具保活（[holdVehicleChunkTerrain]）
     * 走另一张表，仍在持有时票会保留。
     *
     * 调用线程：仅主线程。
     *           跨线程调用方应通过 SparkLevel.cancelChunkLoad 外观（内部已投递主线程）。
     */
    fun cancelAllSchedules(chunkPos: ChunkPos) {
        releaseChunkTerrain(chunkPos)
    }

    /**
     * 移除 MC ticket，让该 chunk 随 MC 自然卸载机制处理。
     * PhysicsChunk 的卸载由 onChunkUnloaded 在 MC 卸载时自动触发，
     * 无需手动调用 unloadPhysicsChunk（避免误卸载载具正在使用的 chunk）。
     */
    private fun releaseChunkTerrain(chunkPos: ChunkPos) {
        // 清理本系统追踪的状态（激活范围由下一帧 updateActivation 接管，要么载具续上要么自然停用）
        chunkExpireTicks.remove(chunkPos)
        terrainRanges.remove(chunkPos)
        // 载具仍通过 holdVehicleChunkTerrain 持有该区块时，票要留给它。MC 的票是
        // SortedArraySet#addOrGet 语义（同一张票重复 add 只刷新 createdTick，remove 一次即整条摘除），
        // 没有引用计数，所以“还有别方持有就不摘票”只能在调用侧守住。
        // 只要还有任意载具持有该区块，就保留共享票。
        if (vehicleHeldRanges.containsKey(chunkPos)) return
        // 构建请求到这里才摘：载具仍持有时容器它也要用，而激活已完全由 updateActivation 按并集
        // 决定，terrain 的范围既已清掉就不会把激活窗口撑宽。
        pendingBuildRequests.remove(chunkPos)
        // 移除 MC ticket——之后 MC 根据玩家距离等条件自行决定是否卸载该 chunk
        val serverLevel = physicsLevel.mcLevel as? ServerLevel
        serverLevel?.chunkSource?.removeRegionTicket(
            SPARK_TERRAIN_TICKET, chunkPos, 2, chunkPos, true
        )
    }

    // ========== 动态物体占用区块保活（主线程调用） ==========

    /**
     * 动态物体（载具）声明占用指定区块的指定 section Y 范围。
     *
     * 占用后该区块：
     * - 通过 MC ticket 强制保持加载，不随玩家离开而卸载
     * - 该 Y 范围合并进 updateActivation 保持激活
     * - 若物理区块尚未构建，缓存构建请求等待 requestStep() 统一构建
     *
     * 每 tick 重复调用会通过 addRegionTicket 刷新 MC ticket 的寿命，
     * 因此长期占用无需额外续期逻辑；物体离开时调用 [releaseVehicleHeldChunkTerrain] 释放。
     *
     * @param holderId 持有者 UUID；重复调用仅更新该持有者自己的范围
     * @param chunkPos 目标区块
     * @param yMinSection 占用 section Y 范围下限（section 坐标）
     * @param yMaxSection 占用 section Y 范围上限（section 坐标）
     *
     * 调用线程：仅主线程（载具服务端 preTick）。
     */
    fun holdVehicleChunkTerrain(holderId: UUID, chunkPos: ChunkPos, yMinSection: Int, yMaxSection: Int) {
        val yRange = yMinSection..yMaxSection
        // 记录保活范围（供 updateActivation 合并，保持 section 激活）
        vehicleHeldRanges.getOrPut(chunkPos, ::mutableMapOf)[holderId] = yRange
        // 仅当物理区块尚未构建时才缓存构建请求，避免已构建区块每 tick 重复走构建/激活路径
        // （已构建区块的 section 激活由 updateActivation 每 tick 合并 vehicleHeldRanges 保证）
        if (!loadedChunks.containsKey(chunkPos)) {
            pendingBuildRequests.add(chunkPos)
        }
        // 添加 MC ticket 强制加载该 chunk（每 tick 调用即刷新 ticket 寿命）
        val serverLevel = physicsLevel.mcLevel as? ServerLevel ?: return
        serverLevel.chunkSource.addRegionTicket(
            SPARK_TERRAIN_TICKET, chunkPos, 2, chunkPos, true
        )
    }

    /**
     * 仅释放指定持有者对区块的占用。其他载具或 terrain 调度仍持有时保留票和构建请求；
     * 最后一个来源释放后，区块随 MC 自然卸载机制处理。
     *
     * 调用线程：仅主线程。
     * @param holderId 要释放的持有者 UUID，未登记时不做任何操作
     * @param chunkPos 目标区块
     */
    fun releaseVehicleHeldChunkTerrain(holderId: UUID, chunkPos: ChunkPos) {
        val holders = vehicleHeldRanges[chunkPos] ?: return
        if (holders.remove(holderId) == null || holders.isNotEmpty()) return
        vehicleHeldRanges.remove(chunkPos)
        // 另一侧（terrain 调度）仍持有该区块时，票与构建请求都留给它
        if (terrainRanges.containsKey(chunkPos)) return
        // 取消残留的构建请求，避免载具离开后 requestStep 重新构建/强制加载该区块
        pendingBuildRequests.remove(chunkPos)
        val serverLevel = physicsLevel.mcLevel as? ServerLevel
        serverLevel?.chunkSource?.removeRegionTicket(
            SPARK_TERRAIN_TICKET, chunkPos, 2, chunkPos, true
        )
    }

    /**
     * 检查指定区块的指定 Y 范围地形是否已就绪。
     *
     * @return true = 地形刚体已在物理世界中可用（已加载 + 已构建 + 已激活）
     */
    fun isTerrainReady(chunkPos: ChunkPos, yRange: IntRange): Boolean {
        val physicsChunk = loadedChunks[chunkPos] ?: return false
        for (sectionY in yRange) {
            val section = physicsChunk.getSection(sectionY) ?: continue
            // 无碰撞方块的 section 不提供支撑，也无需等待构建/激活，视为就绪
            if (section.hasNoCollisionBlocks()) continue
            // 就绪 = 已激活 + 刚体已在碰撞世界里。两个条件缺任一个都有一侧假阳性：
            // 只看 isInWorld：deactivate() 先把 removePhysicsBody 排进物理线程、再同步置
            //   isActive = false，这段窗口里刚体仍算在世界上，会假通过；
            // 只看 isActive：activate() 在入场任务刚入队时就置 isActive = true，而那个任务要到
            //   本物理步的 processTasks(ALL) 才执行，因此 isActive 可以先于“真正进世界”为真。
            if (!section.isActive || section.physicsBody?.isInWorld != true) return false
        }
        return true
    }

    /**
     * 消费缓存的地形构建请求，仅主线程在 {@code requestStep()} 中调用。
     * 在 updateBuild/updateActivation 之前执行，确保物理线程 IDLE 时才构建。
     */
    fun processPendingBuildRequests() {
        if (pendingBuildRequests.isEmpty()) return
        val requests = HashSet(pendingBuildRequests)
        pendingBuildRequests.clear()
        for (chunkPos in requests) {
            loadAndActivateChunkTerrain(chunkPos)
        }
    }

    /**
     * 每 tick 清理过期的调度请求。
     * 在 [updateActivation] 之后调用。
     *
     * 仅移除 MC ticket + 清理追踪状态，不手动卸载 PhysicsChunk。
     * PhysicsChunk 由 onChunkUnloaded 在 MC 自然卸载时自动清理。
     */
    fun updateScheduledChunks() {
        if (chunkExpireTicks.isEmpty() && terrainRanges.isEmpty()) return
        val now = physicsLevel.tickCount
        // 两张表理论上成对（scheduleTerrain 同时写、releaseChunkTerrain 同时清），但配对只靠调用约定。
        // 扫并集可兜住“有范围、没有过期时刻”的残留：那种条目不会被任何其它扫描捞到，还会让
        // releaseVehicleHeldChunkTerrain 的守卫永远早退，两侧都不再摘票。缺过期时刻按立即到期处理。
        val toRelease = (chunkExpireTicks.keys + terrainRanges.keys)
            .filter { chunkPos -> chunkExpireTicks[chunkPos]?.let { now >= it } ?: true }
            .toSet()
        for (chunkPos in toRelease) {
            releaseChunkTerrain(chunkPos)
        }
    }

    /**
     * 构建该区块的 PhysicsChunk（在 [processPendingBuildRequests] 里调用）。
     *
     * 此时 MC ticket 已提前添加，chunk 由 MC ticket 系统保证已加载。
     * 只建容器、不建刚体：section 的激活由紧随其后的 [updateActivation] 按所有来源的并集统一决定，
     * 避免两条路径各算一个目标集而互相抵消（见方法内的注释）。
     */
    private fun loadAndActivateChunkTerrain(chunkPos: ChunkPos) {
        // 非阻塞：仅当 MC 已加载（ChunkEvent.Load 已触发写入 mcLoadedChunks）时才构建，
        // 未加载则放回请求等待下一 tick 重试（MC ticket 保证最终加载，通常 1~2 tick 内就绪）。
        // 注意不能用 serverLevel.getChunk(x, z)（nonnull=true）同步强制加载，
        // 否则主线程会阻塞在磁盘 I/O / 地形生成上造成卡顿。
        val mcChunk = mcLoadedChunks[chunkPos] ?: run {
            pendingBuildRequests.add(chunkPos)
            return
        }

        // 如果物理区块尚未构建，则构建
        if (!loadedChunks.containsKey(chunkPos)) {
            val physicsChunk = PhysicsChunk(chunkPos, physicsLevel, mcChunk)
            physicsChunk.load()
            loadedChunks[chunkPos] = physicsChunk
        }

        // 这里不激活 section：激活目标集只能由 updateActivation 按“所有来源的并集”决定。
        // 若在这里按本批区间调用 activateSectionsInRanges，它会重算目标集、把别的来源刚激活的
        // section 停掉，紧接着同一 tick 的 updateActivation 又补回来——一次 activate/deactivate
        // 往返就是过去 reactivations 抖动的唯一来源。
        // 本方法与 updateActivation 都在同一个 requestStep 内（前者在 processPendingBuildRequests，
        // 后者紧随其后），所以推迟激活不会晚于本 tick。
        activeChunks.add(chunkPos)
    }

    /**
     * 标记该section为脏, 待物理步进时更新
     */
    fun markDirtySections(sections: Set<SectionPos>) {
        dirtySections.addAll(sections)
    }

    /**
     * 更新所有脏section的碰撞体积
     * 在物理步进前调用
     *
     * 该方法会：
     * 1. 遍历所有脏section并更新其物理刚体
     * 2. 收集实际发生变化的section
     * 3. 将实际变化的section同步到客户端
     */
    fun updateDirtySections() {
        if (dirtySections.isEmpty()) return

        val sectionsToUpdate = dirtySections.toMutableSet()
        dirtySections.clear()
        sectionsToUpdate.removeIf { pos ->
            if (!isStorage(pos.x(), pos.z())) return@removeIf false
            physicsLevel.platformTerrain?.invalidate(pos)
            true
        }

        // 直接发送原始的脏section列表，不等待异步构建完成
        if (!physicsLevel.mcLevel.isClientSide && sectionsToUpdate.isNotEmpty()) {
            PacketDistributor.sendToPlayersInDimension(
                physicsLevel.mcLevel as ServerLevel,
                TerrainUpdatePayload(sectionsToUpdate)
            )
        }

        // 异步更新每个脏section
        sectionsToUpdate.forEach { sectionPos ->
            val chunkPos = ChunkPos(sectionPos.x(), sectionPos.z())
            val physicsChunk = loadedChunks[chunkPos] ?: return@forEach
            val sectionY = sectionPos.y()
            val physicsSection = physicsChunk.getSection(sectionY) ?: return@forEach
            // 开始异步更新
            physicsSection.startAsyncUpdate(this)
        }
    }

    private val pendingVoxelDamageSyncSections = LongOpenHashSet()

    /** 由 `VoxelDamageListener` 在主线程通知：该 Section 的微体素空洞已变动，待同步窗口刷新给物理线程。 */
    fun markVoxelDamageSectionDirty(sectionPos: SectionPos) {
        pendingVoxelDamageSyncSections.add(sectionPos.asLong())
    }

    /**
     * 主线程空闲窗口调用：将本 tick 发生微体素变动的脏 Section 权威掩码拉取到对应 [PhysicsChunkSection]，
     * 并清空上一帧物理预测掩码。
     */
    fun syncVoxelDamageToPhysics(serverLevel: ServerLevel) {
        if (pendingVoxelDamageSyncSections.isEmpty()) return
        val it = pendingVoxelDamageSyncSections.iterator()
        while (it.hasNext()) {
            val secPos = SectionPos.of(it.nextLong())
            if (isStorage(secPos.x(), secPos.z())) {
                physicsLevel.platformTerrain?.invalidate(secPos)
                continue
            }
            val physicsSection = getSectionByCoords(secPos.x(), secPos.z(), secPos.y()) ?: continue
            physicsSection.replaceSyncedMainHoles(VoxelCarveCollector.copySectionHoleMasks(serverLevel, secPos))
        }
        pendingVoxelDamageSyncSections.clear()
    }

    /** 主线程在普通地形采样、索引与广播前排除子世界地块，坐标以区块为单位。 */
    private fun isStorage(x: Int, z: Int): Boolean =
        MovingPlatforms.isStorage(physicsLevel.mcLevel, x, z)

    fun loaded(pos: ChunkPos): Boolean {
        return loadedChunks.containsKey(pos)
    }

    /**
     * 获取性能统计信息
     */
    fun getStats(): String {
        return "物理区块: ${loadedChunks.size}, Section总数: $totalSections, " +
                "活跃Section: $activeSections, 索引Chunk数: ${chunkHeightIndex.size}"
    }

    /**
     * 清理所有资源
     */
    fun destroy() {
        // 先释放所有 MC ticket（预约调度 + 动态物体保活）
        val serverLevel = physicsLevel.mcLevel as? ServerLevel
        (chunkExpireTicks.keys + terrainRanges.keys + vehicleHeldRanges.keys).toSet().forEach { chunkPos ->
            serverLevel?.chunkSource?.removeRegionTicket(
                SPARK_TERRAIN_TICKET, chunkPos, 2, chunkPos, true
            )
        }

        loadedChunks.values.forEach { it.unload() }
        loadedChunks.clear()

        // 关闭线程池
        terrainBuilderScope.cancel()
        (terrainBuilderExecutor.executor as? ExecutorService)?.shutdownNow()

        // 清空调度与保活状态
        chunkExpireTicks.clear()
        terrainRanges.clear()
        pendingBuildRequests.clear()
        vehicleHeldRanges.clear()
        activeChunks.clear()
    }

    /**
     * 激活因地形破坏而受到影响的动态休眠刚体
     */
    override fun collision(event: PhysicsCollisionEvent) {
        val bodyA = event.objectA
        val bodyB = event.objectB
        var rigid : PhysicsRigidBody? = null
        if (bodyA == activator && bodyB is PhysicsRigidBody)
            rigid = bodyB
        else if (bodyB == activator && bodyA is PhysicsRigidBody)
            rigid = bodyA
        if (rigid == null) return
        if (rigid.isDynamic && !rigid.isActive)
            rigid.activate()
    }

    companion object {
        /**
         * Spark-Core 自定义地形强制加载 Ticket 类型。
         *
         * lifespan = 1200 一分钟长时间，完全由 scheduleTerrain / cancelAllSchedules 手动控制生命周期。
         * 不使用 TicketType.FORCED，因其会随 ForcedChunksSavedData 持久化到存档。
         */
        @JvmStatic
        val SPARK_TERRAIN_TICKET: TicketType<ChunkPos> = TicketType.create(
            "spark_terrain",
            Comparator.comparingLong(ChunkPos::toLong),
            1200  // 1分钟（20tps × 60s），ticket 最长存活时间。实际由 scheduleTerrain 的 holdTicks 提前释放
        )
    }
}
