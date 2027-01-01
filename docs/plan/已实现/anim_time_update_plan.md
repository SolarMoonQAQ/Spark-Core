# 基岩版动画的 anim_time_update 与 MoLang 秒数

**状态**　已实现于 NeoForge 1.21.1。每段动画可独立取时，同一控制器状态支持动态权重和加权增量层。方向与俯仰参数由动画体提供。

**Forge 1.20.1 范围**　通用 MoLang 运行时包含 `query.delta_time`，未绑定动画步长时返回 0。`build.gradle.kts` 的源集排除了动画播放器、动画上下文绑定和动画测试。下文的动画用法与回归用例适用于启用这些模块的 NeoForge 构建。

## 内容包用法

[基岩版动画字段](https://learn.microsoft.com/en-us/minecraft/creator/reference/content/visualreference/actor_animation.v1.8.0?view=minecraft-bedrock-stable)将 `anim_time_update` 定义为动画片段的 MoLang 表达式。默认值是 `query.anim_time + query.delta_time`。[MoLang 查询参考](https://learn.microsoft.com/en-us/minecraft/creator/reference/content/molangreference/examples/molangconcepts/queryfunctions?view=minecraft-bedrock-stable)给出的两个量都以秒计。表达式的结果直接指定下一时刻，允许和本步时间相等或向回移动。

持枪姿态可将俯仰做成 0、1、2 秒的压枪、平举、抬枪关键帧。下面的片段读取宿主提供的角度变量，正值表示抬枪。使用 `hold_on_last_frame` 让第 2 秒保留末帧，并允许下一步回到平举。

```json
{
  "animation_length": 2,
  "loop": "hold_on_last_frame",
  "anim_time_update": "math.clamp(1 + v.aim_pitch / 45, 0, 2)",
  "bones": {
    "arm": {
      "rotation": { "0": [40, 0, 0], "1": [0, 0, 0], "2": [-40, 0, 0] }
    }
  }
}
```

方向可用多段这样的动画。以下是控制器的状态片段，`v.side_weight` 由宿主提供，取值 0 到 1。每段动画可有自己的俯仰关键帧。方向改变时只需更新权重。开火后坐使用独立播放的增量层，避免俯仰回扫触发开火事件。

```json
{
  "animations": [
    { "front": "1 - v.side_weight" },
    { "side": "v.side_weight" }
  ]
}
```

## 播放与求值

| 输入 | Spark 的物理子步行为 |
| --- | --- |
| 省略 `anim_time_update` | 直接累加 `(speed / tps) * overallSpeed` 秒。时间推进不访问 MoLang 上下文或编译缓存。 |
| 数字或纯数字字符串，包括 `0` | 资源加载时解析，运行时直接采样固定秒数。 |
| `query.anim_time + query.delta_time` | 使用上次提交的累计秒数和含两级倍率的有效步长。每个允许自动取时的实例每子步求值一次。 |
| 参数表达式 | 表达式结果直接给出目标秒数。绝对时间无需乘播放倍率。结果超出有限浮点范围时保留上次有效时间，每实例最多警告一次。 |
| `paused`、`selfDriving`、任一倍率为零 | 自动时钟冻结，允许手动定位。状态淡入淡出按物理步计时。 |

- 在每秒 60 步、实例速度 2、整体速度 0.25 时，`query.delta_time` 为 1/120 秒。负倍率保留符号。淡入期用零步长读取姿态参数，退出期固定片段时间。求值完成后恢复上下文的时间和步长。
- `changeSpeed(n, speed)` 影响接下来的 n 个完整物理步。物理步中途提交的请求从下一步开始。时长非正或倍率非有限时恢复一倍速。普通播放的 `getProgress` 按实际步长外推，暂停、外部驱动和自定义取时读取已提交进度。
- 循环片段按正模取关键帧。长度 1 秒的片段在 2.25 秒时，普通 `query.anim_time` 为 2.25，关键帧采样位置为 0.25。`bindTrackTimes` 使骨骼和同名 IK 权重共用各组的片段内秒数，曲线取共享采样时间。时钟表达式本身使用实例时间。
- 末帧保持片段的自动时钟限于 0 到 `maxLength` 秒，表达式到达末端后继续求值。单次播放采样末帧后在下一自动步退出。显式 `seek` 只定位并同步通知游标。
- 主线程按上次检查与本次检查之间的累计时间处理点事件，前开后闭。起点零秒单独触发一次。静止和回退不补播。一次检查跨过同一标记超过 64 次时合并为一次，浮点分辨率低于单个周期时跳过无法分辨的循环。区间事件按当前采样位置判断，回退时同步游标。

## 权重和姿态

物理线程先提交时间，再计算当前状态内的动态权重。常量在进入状态时解析。负权重与非有限值按零处理。淡入时乘过渡进度，稳定播放期按本步权重混合，淡出从最后实际显示的权重开始。

同层只统计含该骨骼变换的片段。层内按参与权重和归一化，层间影响取权重和并封顶 1。层内与层间统一按模型的 ZYX 顺序构造四元数。混合完成后才写回欧拉角，正侧向奇点处将 X、Z 耦合角保存在 X。

`ADDITIVE` 层将位移乘权重，将旋转从单位四元数球面插值后右乘至下层姿态，将缩放从 1 插值后逐轴相乘。IK 权重和曲线沿用按层覆盖的标量语义。

## 实现与回归验证

路径相对 `src/main/{kotlin,java}/cn/solarmoon/spark_core/`。

| 入口 | 验证 |
| --- | --- |
| `animation/anim/origin/OAnimation.kt#CODEC`、`animation/anim/origin/OKeyFrame.kt#MAP_CODEC` | `IKChannelSamplingTest` 校验 JSON 和二进制往返，包括多帧时间表及分离关键帧。`JavaApiInteropTest` 校验 Java 构造入口。 |
| `animation/anim/AnimInstance.kt#physTick`、`animation/anim/AnimController.kt#changeSpeed`、`js/molang/JSMolangValue.kt#withAnimContext`、`molang/runtime/MolangContext.java#queryDeltaTime` | `AnimationClockTest` 覆盖时钟、变速、外部控制及点事件。`TrackTimeTest` 校验分组与解绑。 |
| `state_machine/graph/actions/PlayAnimAction.kt#applyWeightExpression`、`animation/anim/AnimLayer.kt#sampleBone`、`animation/anim/AnimController.kt#blendBone` | `DynamicBlendTest` 在同一物理步验证两段俯仰关键帧、方向权重、正侧向与局部后坐。`AnimLayerBlendTest` 验证按骨骼归一化。 |

## 接入与迁移

`OAnimation.STREAM_CODEC` 在曲线后写入可选时间表达式。传输或保存这种二进制数据时，读写端需要使用一致的格式。JSON 可省略该字段。

Spark 2.2.0 的普通动画将已按秒累加的时间再次除以物理步频。60 步每秒时，播放 1 秒会读到约 0.01667。使用秒数语义时应复核针对步频做过补偿的素材，尤其是 ARMS 的 `regular/posture.animation.json`、`humanoid/locomotion.animation.json` 和 Machine-Max 的 `r700/r700.animation.json`。R700 的 `parallel0` 在 `Vent` 上使用 `q.anim_time * 36000`。

| 定位 | 证据 |
| --- | --- |
| `src/main/kotlin/cn/solarmoon/spark_core/js/molang/QueryContext.kt:24 @ d8303bf9` | 查询直接读取动画的 `time` |
| `src/main/kotlin/cn/solarmoon/spark_core/animation/anim/AnimInstance.kt:62 @ d719aa96` 和 `src/main/kotlin/cn/solarmoon/spark_core/animation/anim/AnimInstance.kt:178 @ d719aa96` | 步长单位为秒，累加器按步长推进 |
| `src/main/kotlin/cn/solarmoon/spark_core/js/molang/JSMolangValue.kt:51 @ d719aa96` | 向上下文写入 `time / tps`，产生重复换算 |
| `src/main/kotlin/cn/solarmoon/spark_core/animation/anim/AnimInstance.kt:139 @ c5efafac` 和 `src/test/kotlin/cn/solarmoon/spark_core/animation/anim/TrackTimeTest.kt:54 @ c5efafac` | 分组路径按轨道秒数求值，解除绑定的断言固定了重复换算 |
