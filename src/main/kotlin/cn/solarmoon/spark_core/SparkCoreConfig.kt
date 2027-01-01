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
 * - 服务端：`config/spark_core-common.toml`
 * - 客户端：`.minecraft/config/spark_core-common.toml`
 */
object SparkCoreConfig {

    @JvmStatic
    val SPEC: ForgeConfigSpec

    // ==================== 物理引擎 ====================
    /** 是否启用单线程物理模式（调试/兼容性诊断用） */
    @JvmStatic
    val SINGLE_THREAD_PHYSICS: ForgeConfigSpec.BooleanValue

    /** 仅 GameTestServer 在每个维度 tick 等待固定数量的物理子步。 */
    @JvmStatic
    val BLOCKING_GAME_TEST_PHYSICS: ForgeConfigSpec.BooleanValue

    // ==================== 移动平台 ====================
    /** 服务端主线程在物理世界启动时读取，控制移动平台的地形碰撞。 */
    @JvmStatic
    val PLATFORM_COLLISIONS_ENABLED: ForgeConfigSpec.BooleanValue

    /** 自动接触反馈倍率，取值 0..1，显式冲量独立于此倍率。 */
    @JvmStatic
    val PLATFORM_CONTACT_IMPULSE_SCALE: ForgeConfigSpec.DoubleValue

    // ==================== 内容包诊断 ====================
    /** 客户端进入游戏/重载时如何提示内容包读取问题 */
    @JvmStatic
    val PACK_ISSUE_NOTIFICATION: ForgeConfigSpec.EnumValue<PackIssueNotificationMode>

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

        BLOCKING_GAME_TEST_PHYSICS = builder
            .comment(
                "仅 GameTestServer 生效。每个游戏刻等待完整的物理步进，关闭后可测试常规异步调度。",
                "GameTestServer only. Wait for a full physics round each tick. Disable to test normal scheduling.",
                "物理线程仍由 singleThreadPhysics 决定，不影响普通服务器、客户端或游戏内 /test。",
                "Thread ownership still follows singleThreadPhysics. Normal servers, clients and /test are unaffected."
            )
            .define("blockingGameTestPhysics", true)

        builder.comment("移动平台，重启世界生效。", "Moving platforms. Reload the world to apply changes.")
            .push("movingPlatforms")
        PLATFORM_COLLISIONS_ENABLED = builder
            .comment(
                "为已加载的 VS 船体生成服务端地形碰撞。",
                "Enable server-side collisions with blocks on loaded VS ships."
            )
            .define("enableCollisions", true)
        PLATFORM_CONTACT_IMPULSE_SCALE = builder
            .comment(
                "接触反作用力倍率，需要开启 enableCollisions。0 关闭接触反馈，1 按安全限幅反馈。显式冲量不受影响。",
                "Requires enableCollisions. 0 disables contact feedback, 1 applies full feedback up to the safety limits. Explicit impulses are unaffected."
            )
            .defineInRange("contactImpulseScale", 0.1, 0.0, 1.0)
        builder.pop()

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

        SPEC = builder.build()
    }
}
