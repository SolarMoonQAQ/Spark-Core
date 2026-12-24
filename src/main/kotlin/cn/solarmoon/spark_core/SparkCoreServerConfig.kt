package cn.solarmoon.spark_core

import net.minecraftforge.common.ForgeConfigSpec

/**
 * Spark-Core 服务端世界配置（1.20.1 Forge `ModConfig.Type.SERVER`）。
 *
 * 位于 `<world>/serverconfig/spark_core-server.toml`（整合包默认模板可放 `defaultconfigs/spark_core-server.toml`），
 * 并在玩家进服/配置重载时由 Forge 自动同步至客户端，确保双端碰撞阈值与破坏开关严格一致。
 */
object SparkCoreServerConfig {

    @JvmStatic
    val SPEC: ForgeConfigSpec

    /** 是否启用地形 16×16×16 微体素破坏 */
    @JvmStatic
    val TERRAIN_VOXEL_DAMAGE_ENABLED: ForgeConfigSpec.BooleanValue

    /** 方块剩余实心微体素比例 <= 此阈值时触发整块崩塌 */
    @JvmStatic
    val TERRAIN_VOXEL_COLLAPSE_RATIO: ForgeConfigSpec.DoubleValue

    /** 崩塌拆块时是否掉落物品 */
    @JvmStatic
    val TERRAIN_VOXEL_DROP_ON_COLLAPSE: ForgeConfigSpec.BooleanValue

    /** 受损方块自动恢复延迟（tick）；0 = 永久保留 */
    @JvmStatic
    val TERRAIN_VOXEL_RECOVERY_TICKS: ForgeConfigSpec.IntValue

    /** 单区块内允许同时记录的受损方块上限 */
    @JvmStatic
    val TERRAIN_VOXEL_MAX_BLOCKS_PER_CHUNK: ForgeConfigSpec.IntValue

    /** 2×2×2 半格降采样碰撞的象限清空阈值；0 表示禁用碰撞变形，保持原版整块碰撞 */
    @JvmStatic
    val TERRAIN_VOXEL_HALF_COLLISION_THRESHOLD: ForgeConfigSpec.DoubleValue

    init {
        val builder = ForgeConfigSpec.Builder()

        builder.comment(
            "地形微体素破坏世界规则配置（由服务端权威控制并自动同步至客户端）",
            "Terrain 16x16x16 sub-voxel destruction world rules (server-authoritative, synced to clients)."
        ).push("terrainVoxelDamage")

        TERRAIN_VOXEL_DAMAGE_ENABLED = builder
            .comment("是否启用地形微体素破坏（默认 true）", "Enable terrain sub-voxel destruction (default: true).")
            .define("enabled", true)

        TERRAIN_VOXEL_COLLAPSE_RATIO = builder
            .comment(
                "方块剩余实心微体素比例 <= 该阈值时触发整块崩塌（默认 0.12）",
                "Collapse whole block when remaining solid sub-voxel ratio <= this value (default: 0.12)."
            )
            .defineInRange("collapseRemainingRatio", 0.12, 0.0, 0.95)

        TERRAIN_VOXEL_DROP_ON_COLLAPSE = builder
            .comment("微体素崩塌拆块时是否掉落物品（默认 false）", "Drop block items when collapsing (default: false).")
            .define("dropItemsOnCollapse", false)

        TERRAIN_VOXEL_RECOVERY_TICKS = builder
            .comment(
                "受损方块自动恢复延迟（tick），0 表示永久保留（默认 0）",
                "Auto-recovery delay in ticks; 0 keeps damage permanently (default: 0)."
            )
            .defineInRange("recoveryDelayTicks", 0, 0, 20 * 60 * 60 * 24)

        TERRAIN_VOXEL_MAX_BLOCKS_PER_CHUNK = builder
            .comment(
                "单区块允许同时记录微体素损伤的方块上限（默认 512）",
                "Maximum damaged blocks tracked per chunk (default: 512)."
            )
            .defineInRange("maxDamagedBlocksPerChunk", 512, 16, 4096)

        TERRAIN_VOXEL_HALF_COLLISION_THRESHOLD = builder
            .comment(
                "2×2×2 半格降采样碰撞的象限剩余比例阈值（默认 0.20；0.0 表示禁用碰撞变形）",
                "Remaining solid ratio threshold per 0.5m octant for 2x2x2 collision reshaping (default: 0.20; 0.0 disables)."
            )
            .defineInRange("halfVoxelCollisionThreshold", 0.20, 0.0, 0.90)

        builder.pop()

        SPEC = builder.build()
    }
}
