package cn.solarmoon.spark_core.event

import net.minecraft.world.level.Level
import net.minecraftforge.eventbus.api.Event

/**
 * 维度主线程每游戏刻准备本轮物理输入。订阅者可提交 Level 的 ALL 和 PRE 任务。
 * 派发返回后排空任务，再判断物理线程能否接收本轮请求。掉步时本事件也会触发。
 *
 * @param level 当前逻辑端正在推进的维度
 */
class PhysicsInputEvent(val level: Level) : Event()
