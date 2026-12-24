package cn.solarmoon.spark_core

import net.minecraftforge.common.ForgeConfigSpec

/**
 * 客户端内容包问题提示模式。
 */
enum class PackIssueNotificationMode {
    /** 不发送聊天提示，日志仍然完整 */
    OFF,

    /** 一条摘要 */
    SUMMARY,

    /** 按模块列出前几条，最多 10 行（默认） */
    DETAIL,
}

/**
 * Spark-Core 配置系统。
 *
 * 使用 Forge Common Config（ModConfig.Type.COMMON），
 * 服务端和客户端各自拥有独立的配置文件，互不影响：
 * - 服务端：`<world>/serverconfig/spark_core-common.toml`
 * - 客户端：`.minecraft/config/spark_core-common.toml`
 */
object SparkCoreConfig {

    @JvmStatic
    val SPEC: ForgeConfigSpec

    // ==================== 物理引擎 ====================
    /** 是否启用单线程物理模式（调试/兼容性诊断用） */
    @JvmStatic
    val SINGLE_THREAD_PHYSICS: ForgeConfigSpec.BooleanValue

    // ==================== 内容包诊断 ====================
    /** 客户端进入游戏/重载时如何提示内容包读取问题 */
    @JvmStatic
    val PACK_ISSUE_NOTIFICATION: ForgeConfigSpec.EnumValue<PackIssueNotificationMode>

    // ==================== 地形微体素破坏 ====================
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

    /** 客户端同一 Section 触发重烘焙的最小间隔（tick） */
    @JvmStatic
    val TERRAIN_VOXEL_CLIENT_REBUILD_INTERVAL: ForgeConfigSpec.IntValue

    /** 2×2×2 半格降采样碰撞的象限清空阈值；0 表示禁用碰撞变形，保持原版整块碰撞 */
    @JvmStatic
    val TERRAIN_VOXEL_HALF_COLLISION_THRESHOLD: ForgeConfigSpec.DoubleValue

    init {
        val builder = ForgeConfigSpec.Builder()

        builder.comment(
            "物理引擎配置",
            "Physics engine settings.",
            "单线程模式下物理计算在主线程同步执行，多线程模式（默认）使用独立协程。",
            "In single-thread mode physics runs synchronously on the main thread.",
            "服务端与客户端各自独立配置，互不影响。",
            "Server and client configs are independent."
        )

        SINGLE_THREAD_PHYSICS = builder
            .comment(
                "是否启用单线程物理模式",
                "Enable single-threaded physics mode.",
                "默认关闭（使用独立物理线程）。",
                "Default: false (uses dedicated physics thread).",
                "调试或排查兼容性问题时建议开启。",
                "Useful for debugging and compatibility diagnostics."
            )
            .define("singleThreadPhysics", false)

        builder.comment(
            "内容包诊断",
            "Content pack diagnostics.",
            "控制客户端进入游戏/重载时如何提示内容包读取问题。",
            "Controls how content pack read issues are reported in chat on the client.",
        )

        PACK_ISSUE_NOTIFICATION = builder
            .comment(
                "提示模式：OFF（关闭聊天提示）、SUMMARY（一条摘要）、DETAIL（按模块最多列出 10 条，默认）",
                "Notification mode: OFF, SUMMARY, DETAIL (up to 10 lines, default).",
                "无论该值如何，日志都会保留完整记录。",
                "Logs keep the full record regardless of this value.",
            )
            .defineEnum("packIssueNotification", PackIssueNotificationMode.DETAIL)

        builder.comment(
            "地形微体素破坏配置",
            "Terrain 16x16x16 sub-voxel destruction settings."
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

        TERRAIN_VOXEL_CLIENT_REBUILD_INTERVAL = builder
            .comment(
                "客户端同一 Section 触发重烘焙的最小间隔 tick（默认 2）",
                "Minimum ticks between client section mesh rebuilds (default: 2)."
            )
            .defineInRange("clientRebuildIntervalTicks", 2, 1, 20)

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
