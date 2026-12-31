# 移动平台

Spark Core 支持 Create 自带的装置实体，也支持 NeoForge 1.21.1 的 Sable 和 Forge 1.20.1 的 Valkyrien Skies（VS）。两端使用相同的公开接口，位于 `cn.solarmoon.spark_core.physics.platform`。下游只需依赖对应版本的 Spark Core。

## 使用条件

- 在运行环境安装相应平台模组及其依赖。Spark 的 JAR 不包含平台模组。三个平台模组均未安装时，`MovingPlatforms.isAvailable()` 为 `false`，查询返回空结果，`toWorld` 返回输入点。
- 服务端 `config/spark_core-common.toml` 中的 `movingTerrain = true` 启用 Sable 或 VS 的自动碰撞，`platformFeedback = false` 关闭反作用力。两项均在物理世界启动时读取。关闭自动碰撞时可使用主线程坐标与射线查询。Create 装置跟随实体生命周期在逻辑两端各自挂载一个运动学刚体，独立于这两项配置。
- 开启接触响应并在 `collideWithGroups` 中包含 `CollisionGroups.TERRAIN` 的动态刚体可以直接落在平台上。代理只参与接触求解，禁止为它创建关节。下游若自行过滤碰撞宿主，需要放行 `PlatformSurface`。已有独立甲板代理的宿主应为相应刚体覆写 `PhysicsHost.acceptsMovingTerrain(body)` 并返回 `false`。此方法只筛选区块平台，在主线程采样和物理线程配对两处执行。请使用无副作用且能跨线程读取的判断。默认返回 `true`，不预留任何下游碰撞位。
- Sable 和 VS 只采样已加载且归属明确的平台区块。接触区即时构建，每轮额外预取至多 6 节。单次局部采样区域任一边超过 256 格时跳过该区域。平台须使用单位缩放。没有玩家的测试服需要由测试夹具保证船厂区域已加载。VS 船厂与 Sable 地块仅提供平台几何，普通地形高程索引、唤醒与脏节广播均排除这部分存储空间。

```java
// 自行处理甲板碰撞的宿主。privateDeckBody 是当前使用专用代理的刚体引用。
@Override
public boolean acceptsMovingTerrain(PhysicsCollisionObject body) {
    return body != privateDeckBody;
}
```

游戏时间跳变时，Spark 在当前姿态恢复采样。平台实例和存储节身份一致、结构有效时可复用碰撞几何。连续激活的节每刻校验 512 个状态，八刻覆盖全节。需要即时响应的直接写节操作应主动调用 `MovingPlatforms.invalidate`。

## 主线程查询

`PlatformFrame` 是可跨线程持有的双精度快照。局部坐标由平台的方块来源决定。世界坐标指玩家所在维度的物理位置。用 `frame.samePlatform(other)` 比较两个快照的维度和宿主标识。

| 方块来源 | 按宿主查询 | `hit.getLocalPos()` | `hit.getStoragePos()` |
| --- | --- | --- | --- |
| Sable 子世界、VS 船厂 | `MovingPlatforms.frameAt(level, storage)` | 区块存储坐标 | 同一存储坐标 |
| Create 装置 | `MovingPlatforms.frameOf(entity)` | 装置自身的方块坐标 | `null` |

`frame.getEntityId()` 返回装置实体 UUID，区块平台返回 `null`。Create 装置的局部零号方块中心是旋转枢轴。不要把装置坐标传给 `level.getBlockState` 或 `level.setBlock`。命中时的方块状态直接读 `hit.getState()`。已知局部坐标时，在主线程调用 `frame.stateAt(level, local)` 读取当前方块，空气、归属变化或未加载时返回 `null`。Spark 提供只读查询，装拆与结构写入由 Create 管理。

有普通方块或实体的世界射线结果时，用 `clipBefore` 按距离合并。已有结果为 MISS 时，其世界位置应是射线终点。更近的普通墙体会挡住平台，等距时保留已有结果。

```java
// 已知存储坐标时，取得方块中心的世界位置。
Vec3 center = MovingPlatforms.toWorld(level, Vec3.atCenterOf(blockPos));

// worldHit 是调用方已有的世界空间 HitResult。过滤器返回 true 时跳过该平台方块。
PlatformHit hit = MovingPlatforms.clipBefore(level, from, worldHit, state -> state.is(Blocks.GLASS));
if (hit != null) {
    BlockPos local = hit.getLocalPos();
    BlockState state = hit.getState();
    Vec3 point = hit.getLocation();
    Vec3 outward = hit.getNormal();
    Vec3 surfaceVelocity = hit.getFrame().velocityAt(point);
}
```

只检测平台时使用 `MovingPlatforms.clip(level, from, to)`。查询会在区块平台和实体装置之间选取最近命中。命中方块、面和 `localHit.location` 均在平台局部空间。`hit.location` 与 `hit.normal` 在世界空间。普通场景可直接调用，无需先检查模组是否安装。

跨刻处理时，按实际意图区分跟随挂点与操作方块。挂点可离开平台边界，保存平台快照与局部点即可。延迟作用于方块时要复核当前状态。

```kotlin
// 主线程。挂点跟随同一个平台，平台卸载或离开本维度时返回 null。
val mountWorld = savedFrame.refresh(level)?.toWorld(mountLocal)

// 主线程。确认平台身份和方块状态，再计算该局部点此刻的世界位置。
val currentPoint = savedHit.resolve(level)?.toWorld(savedHit.localHit.location)
```

`resolve` 无法区分同一位置同一状态的重放方块，也无法核实方块实体内部数据。若业务依赖这些信息，写入时还需按业务标识检查。Create 在装置入场时采集结构。碰撞器失效时立即撤销该装置的查询快照，下一次实体更新时重新采集。区块平台中方块实体驱动的形状没有触发方块变更通知时，主线程可调用 `MovingPlatforms.invalidate(level, storage)` 刷新几何。

范围查询用 `intersecting(level, worldBox)` 枚举平台，对每个快照调用 `localBounds(worldBox)` 得到包含八个角的平台局部包围盒。点用 `toWorld` 和 `toLocal`，方向用 `toWorldDirection` 和 `toLocalDirection`。这些查询使用逻辑姿态。客户端镜头和渲染插值、弹药命中规则、爆炸效果由下游处理。

## 物理线程接触

在物理子步 POST 回调中，`MovingPlatforms.support(physicsLevel, body)` 返回竖向冲量最大的支撑平台。无有效支撑时返回 `null`。接触法线朝上的分量至少为 0.5 才计入支撑。使用接触点处的刚体速度减去 `frame.velocityAt(worldPoint)` 计算相对地速，单位为格/秒。平台角速度使用世界轴，单位为弧度/秒。

`PlatformSurface` 由 Spark 提供，公开签名只使用 Spark、物理库和原版类型。可选平台模组缺席时，Java 类型匹配也可以直接执行。接触回调使用同一侧的刚体与流形点。若已有宿主，可用 `owner instanceof PlatformSurface platform` 匹配。只有碰撞体时使用 `surfaceOf`。

```java
// 物理线程。body2 与 point2 必须属于同一侧。
PlatformSurface platform = MovingPlatforms.surfaceOf(body2);
if (platform != null) {
    BlockState state = platform.stateAt(point2);
    BlockPos local = platform.contactBlock(point2);
    Vec3 groundSpeed = platform.getFrame().velocityAt(worldPoint);
}
```

装置按子形状编号定位方块，缺少编号时用当前子步位姿反算。`stateAt` 读到空气或超出本碰撞体时返回 `null`。需要同时取得位置与状态时，可用 `stateAt(local)` 复用已算好的坐标。流形点只在接触回调内有效。跨线程时保存不可变的位姿、坐标和方块状态，写方块须排入主线程。

装置表面速度与本子步写入 Bullet 的速度一致，主线程停止更新超过 60 毫秒时外推终止。湿滑系数用 `platform.slipAt(worldBlock, material)`，参数为接触面内侧的世界方块位置和方块物理材质。流体采样来自物理地形。`PlatformWetness` 仅作用于 `slipAt()`，不影响 `sampleFluid` 和 `sampleFluidBatch` 的浮力采样。主线程按上一轮接触位置检查降雨与水体遮挡。Sable 使用水体遮挡区域，VS 使用船厂局部空气连通性。VS 需要启用连通性才能识别密封舱。首次接触或连通状态未知时按外部水体处理，首次接触的降雨贡献为零。

## 可选反作用力

Create 装置始终由自身控制器驱动。对 Sable 和 VS 开启 `platformFeedback` 后，Spark 将求解得到的法向和两个摩擦方向的冲量按平台合并，同时累计相对枢轴的角冲量。每个游戏刻产生一轮持续 50 毫秒的反馈。平台引擎按实际步长分摊冲量，60 Hz 回调每步领取一轮的三分之一。积压最多保留四轮，溢出时舍弃最早一轮并记录警告。采样检测到卸载、换绑或不连续运动时，撤销相关目标的待处理冲量。

Sable 在预步将世界冲量转换到当前局部空间。Spark 以默认水密度和排水浮力为依据，按 1 kpg ≈ 1000 kg 对 Sable 的线冲量和角冲量做近似换算。Spark 采样到 Sable 物理暂停时会清空待消费冲量，暂停期间保留甲板承托并停止累积反馈。VS 使用千克，在物理回调把分摊的冲量除以当步时长，向质心施加世界力并施加世界力矩。两者按实际质量和转动惯量统一缩放线冲量和角冲量，反馈产生的线加速度上限为 30 m/s²，角加速度上限为 8 rad/s²。这是两个独立求解器之间的近似耦合，达到限幅时只回传部分冲量。下游应核对已有的载荷传递逻辑，避免重复施力。

## 验证

```powershell
.\gradlew --offline test runGameTestServer
.\gradlew --offline -PplatformTest=none runGameTestServer
.\gradlew --offline -PplatformTest=create runGameTestServer
.\gradlew --offline -PplatformTest=sable test runGameTestServer
.\gradlew --offline -PplatformTest=sable -PplatformFeedback=false runGameTestServer
.\gradlew --offline -PplatformTest=sable-only runGameTestServer
.\gradlew --offline -PplatformTest=sable runClient
```

测试代码位于 `src/platformTest` 和 `src/createTest`。带 `platformTest` 参数的服务端在 `build/platform-runs/<模式>` 中运行，测试前后清理该目录里的专用世界。离线运行需要已缓存依赖。

`sable` 加载 Sable 1.2.2 和 Create 6.0.10-280，配套 Ponder 1.0.82。`sable-only` 单独加载 Sable。客户端使用独立的 `build/platform-runs/sable/client` 目录。Sable 的装配场地位于世界原点附近。远坐标用例只验证 Spark 与 Bullet 的变换和接触。

- `sparkMovingPlatform` 在约一千三百万格处验证双精度承托、切向冲量和方块映射。`none` 要求所有平台适配器均未启用。
- `sparkRealDeck` 检查实际装配、长射线、遮挡和过滤、连续承托时的刚体复用以及换块后的接触材质。`sparkSealedDeck` 比较水下舱内外的实际湿滑系数。
- `sparkDynamicDeck` 用两艘同形自由落体船做对照。60 kg 球体以相对甲板向下 8 m/s 的速度冲击其中一艘船质心以东一格的位置。显式测试模式默认开启反馈，关闭反馈的对照要求接触成立且两船的位移、倾角、竖直速度和角速度差均接近零。
- `sparkCreateDeck` 与 `sparkMovingBearing` 验证机械轴承装拆、偏心点速度、承托、方块定位及旋转中材质与几何切换。
