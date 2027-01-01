package cn.solarmoon.spark_core.event

import cn.solarmoon.spark_core.physics.level.PhysicsLevel
import net.minecraftforge.eventbus.api.Event

/**
 * 物理世界快照刷新完成事件（主线程）。
 *
 * [PhysicsLevel.requestStep] 完成逐刚体状态采样及查询世界同步后，
 * 在处理地形和请求步进前同步派发一次。依赖刚体状态的缓存可在最高优先级
 * 响应通知并失效，业务查询使用较低优先级。跳过步进请求时不派发。
 *
 * 语义约定（供订阅者使用）：
 * - **事件即一步**：收到一次事件即代表快照前进了一步，订阅者按"一次事件 = 推进一次"处理即可，
 *   不需要额外的待排队步数计数器，也不需要新鲜度标志。
 * - 事件率与快照刷新率一致；物理线程过载导致快照被跳过时，事件随之变稀。
 *
 * @param physicsLevel 本次刷新的物理世界
 * @param physicsStep  采样时已执行的物理子步计数，仅用于诊断
 */
class PhysicsSnapshotReadyEvent(
    val physicsLevel: PhysicsLevel,
    val physicsStep: Long,
) : Event()
