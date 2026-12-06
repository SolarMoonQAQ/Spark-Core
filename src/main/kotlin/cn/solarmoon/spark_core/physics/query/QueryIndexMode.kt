package cn.solarmoon.spark_core.physics.query

/** 单个碰撞组的 Java 查询索引策略，不影响该组在 Bullet 中的可见性。 */
enum class QueryIndexMode {
    /** 不维护 Java 索引，该组不能用于粗筛判空。 */
    NONE,

    /** 以紧凑数组存储并扫描该组的 AABB。 */
    ARRAY
}
