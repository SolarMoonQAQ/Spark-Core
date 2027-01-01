# 移动平台

Spark Core 支持 Create 自带的装置实体，也支持 NeoForge 1.21.1 的 Sable 和 Forge 1.20.1 的 Valkyrien Skies（VS）。两端使用相同的公开接口，位于 `cn.solarmoon.spark_core.physics.platform`。下游只需依赖对应版本的 Spark Core。

## 使用条件

- 在运行环境安装相应平台模组及其依赖。Spark 的 JAR 不包含平台模组。三个平台模组均未安装时，`MovingPlatforms.isAvailable()` 为 `false`，查询返回空结果，`toWorld` 返回输入点。
- 服务端从 `config/spark_core-common.toml` 的 `[movingPlatforms]` 分组读取 Sable 或 VS 的碰撞与接触反馈配置，重启世界生效。Create 装置跟随实体生命周期在逻辑两端各自挂载一个运动学刚体，独立于这两项配置。
- 开启接触响应并在 `collideWithGroups` 中包含 `CollisionGroups.TERRAIN` 的动态刚体可以直接落在平台上。代理只参与接触求解，禁止为它创建关节。下游若自行过滤碰撞宿主，需要放行 `PlatformSurface`。已有独立甲板代理的宿主应为相应刚体覆写 `PhysicsHost.acceptsMovingTerrain(body)` 并返回 `false`。此方法只筛选区块平台，在主线程采样和物理线程配对两处执行。请使用无副作用且能跨线程读取的判断。默认返回 `true`，不预留任何下游碰撞位。
- Sable 和 VS 只采样已加载且归属明确的平台区块。接触区即时构建，每轮额外预取至多 6 节。自动扫掠的局部采样范围每边最多 256 格，显式预约按世界范围校验。平台须使用单位缩放。没有玩家的测试服需要由测试夹具保证船厂区域已加载。VS 船厂与 Sable 地块仅提供平台几何，普通地形高程索引、唤醒与脏节广播均排除这部分存储空间。

```toml
[movingPlatforms]
enableCollisions = true
contactImpulseScale = 0.1
```

`enableCollisions` 控制船体方块的自动碰撞。关闭后仍可查询坐标、检测射线和施加显式冲量。`contactImpulseScale` 的范围为 `0.0` 至 `1.0`，默认值为 `0.1`。需要甲板承托且希望关闭接触反馈时，保持 `enableCollisions = true` 并设置 `contactImpulseScale = 0.0`。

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

## 平台地形预约

服务端主线程在载具入场前调用一次 `MovingPlatforms.prepareTerrain(level, bounds, holdGameTicks)`，把返回的 `PlatformTerrainTicket` 保存在该次入场请求中。预约冻结当时的世界范围，覆盖车轮下方和前方要探测的方块。每边须大于零且至多 256 格，平台旋转引起的局部投影增长由 Spark 处理。参数无效抛出 `IllegalArgumentException`，跨线程操作预约抛出 `IllegalStateException`。

```kotlin
// 每个入场请求保存一个字段，覆盖当前刻和随后的 10 个 MC 游戏刻。
private val ticket = MovingPlatforms.prepareTerrain(level, bounds, 10)

// 在后续游戏刻中轮询。过期时应结束等待或发起新的入场请求。
fun canEnter(): Boolean = ticket.isReady()

// 确认刚体已入场，或放弃本次请求时调用。
fun finish() = ticket.release()
```

`isReady()` 只查询最近一次采样。必须等待的时间较长时，可用 `ticket.renew(10)` 延长至当前刻后至少 10 个游戏刻。续期不会缩短已有期限，使用 `isExpired()` 检查是否已失效。失效后续期返回 `false`。各预约独立释放，重叠节共用碰撞体。主动释放或到期后，缺少其他需求的节随下一轮采样离场。

Sable 和 VS 对刚体实际接触区立即建形。每轮最多额外构建 6 节，按预约登记顺序优先处理，剩余预算用于后台预取。首次采样、采样异常、脏节重建及等待挂载期间返回 `false`。无须挂载时返回 `true`。预约只覆盖已加载的平台，不申请区块票。普通地形由 `PhysicsChunkManager` 独立管理，`scheduleChunkLoad` 的 `holdTicks` 以物理步计。

Create 装置随实体挂载。预约也会等待范围内的装置完成装配或换形。关闭区块平台碰撞时只检查 Create。没有启用任何平台碰撞时可以直接入场。

## 物理线程接触

在物理线程用 `body.onCollideSolved` 逐点读取求解后的接触。它覆盖普通地形、移动平台以及其他启用碰撞响应的刚体，无需安装平台模组。每个物理子步先分发接触，再调用各刚体的 `onPostPhysicsTick`。要修改摩擦等求解参数，请使用求解前的 `onCollideProcessed`。

```kotlin
import cn.solarmoon.spark_core.physics.body.onCollideSolved
import com.jme3.math.Vector3f

val normal = Vector3f()
val impulse = Vector3f()
val subscription = body.onCollideSolved { event ->
    event.getNormalOnSelf(normal)    // 对方指向订阅方的世界单位法线
    event.getImpulseOnSelf(impulse)  // 订阅方实际承受的世界线冲量，N·s
    val load = event.normalImpulse   // 法向冲量标量，N·s
    val state = event.otherSurface?.stateAt(event.otherPoint)
    // 在这里消费向量，下一次回调会覆盖内容。
}
```

Java 可直接使用无返回值的 lambda。下面将单次读取结果写入调用方准备的向量。

```java
PhysicsBodyExtensionKt.onCollideSolved(body, event -> {
    event.getImpulseOnSelf(impulse);
    PlatformSurface other = event.getOtherSurface();
    if (other != null) {
        BlockState state = other.stateAt(event.getOtherPoint());
    }
});
```

`o1` 是订阅方，`o2` 是对方。`selfPoint` 与 `otherPoint` 分别表示两侧的只读流形点，仅在回调内有效。`getImpulseOnSelf` 包含法向和切向分量，省略输出向量时会分配新向量。流形点的两个切向基向量和冲量标量使用 Bullet A 侧的底层约定，对 B 侧合成线冲量时切向分量需取反。

事件包括侧壁和零法向冲量的点。需要全部支撑面时，可按法线和冲量筛选，按 `frame.samePlatform` 合并同一平台的多个点。每步的统计结果在刚体 POST 中读取。订阅和空间修改应避开事件分发。在回调中可以通过 `physicsLevel.submitImmediateTask(PPhase.POST) { subscription.dispose() }` 延后退订，摘除刚体同理。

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

装置按子形状编号定位方块，缺少编号时用当前子步位姿反算。`stateAt(local)` 可跨同一平台已挂载的节查询，空气、未激活的节和其他平台的方块返回 `null`。流形点只在接触回调内有效。跨线程时保存不可变的位姿、坐标和方块状态，写方块须排入主线程。

## 物理线程范围与顶高查询

车轮还没接触甲板时，可在物理子步内用 `MovingPlatforms.surfacesIn(physicsLevel, worldBox, results)` 查找附近的碰撞面。它按当前子步的世界包围盒粗筛，每个平台只返回一个 `PlatformSurface`。`results` 是调用方可复用的可变列表，每次查询先清空。省略列表时由 Spark 创建。接触面仅供当前子步使用。探测范围用 `surface.frame.localBounds(worldBox)` 从世界坐标转换到平台局部坐标。

`surface.collisionTop(x, y, z)` 使用平台局部坐标。它在方块 `(floor(x), y, floor(z))` 内按 X、Z 小数部分取碰撞形状的最高顶面，返回局部 Y 坐标（格）。它可跨同平台已挂载的节查询。该点无碰撞或目标节不可用时返回 `Double.NaN`。探测多层时由调用方选择要检查的整数 Y。栅栏和墙的碰撞形状可能高于一格，探测穿过它们上半部的范围时也要检查下面一格。

装置表面速度与本子步写入 Bullet 的速度一致，主线程停止更新超过 60 毫秒时外推终止。湿滑系数用 `platform.slipAt(worldBlock, material)`，参数为接触面内侧的世界方块位置和方块物理材质。流体采样来自物理地形。`PlatformWetness` 仅作用于 `slipAt()`，不影响 `sampleFluid` 和 `sampleFluidBatch` 的浮力采样。主线程按上一轮接触位置检查降雨与水体遮挡。Sable 使用水体遮挡区域，VS 使用船厂局部空气连通性。VS 需要启用连通性才能识别密封舱。首次接触或连通状态未知时按外部水体处理，首次接触的降雨贡献为零。

## 自动接触反馈

Create 装置始终由自身控制器驱动。Sable 和 VS 的接触倍率大于零且自动碰撞开启时，Spark 将求解得到的法向和两个摩擦方向的冲量按平台合并，同时累计相对枢轴的角冲量。每个游戏刻产生一轮持续 50 毫秒的反馈。平台引擎按实际步长分摊冲量，60 Hz 回调每步领取一轮的三分之一。积压最多保留四轮，溢出时舍弃最早一轮并记录警告。采样检测到卸载、换绑或不连续运动时，撤销相关目标的待处理冲量。

Sable 在预步将世界冲量转换到当前局部空间，按 1 kpg ≈ 1000 kg 近似换算。暂停时清空待消费的接触冲量并保留承托。VS 使用千克，在物理回调中将分摊的冲量除以实际步长，向质心施加世界力和力矩。两个引擎在单位换算和倍率生效后，按实际质量和转动惯量对线冲量、角冲量等比例限幅，线加速度上限为 30 m/s²，角加速度上限为 8 rad/s²。下游应核对已有的载荷传递逻辑，避免重复施力。

## 显式冲量

在服务端主线程调用以下接口。线冲量（N·s）和绕质心的角冲量（N·m·s）都沿世界坐标轴表示。单位换算由适配器完成，调用方无需乘物理步长、配置倍率或引擎质量系数。

- `MovingPlatforms.applyImpulseAt(level, frame, point, impulse)` 在世界作用点（格）施加线冲量，自动计算角冲量 `(作用点 − 当前质心) × 冲量`。
- `MovingPlatforms.applyImpulse(level, frame, linearImpulse, angularImpulse)` 一次提交两个分量。任一分量可为 `Vec3.ZERO`，两者同时为零时返回 `false`。只想平移时将角冲量设为零。
- `MovingPlatforms.applyTorqueImpulse(level, frame, angularImpulse)` 只施加角冲量，等价于将线冲量设为 `Vec3.ZERO`。

```java
// level 为 ServerLevel，hit 为本刻的 PlatformHit，blastCenter 为爆心世界坐标。
Vec3 point = hit.getLocation();
Vec3 impulse = point.subtract(blastCenter).normalize().scale(12000.0);
boolean accepted = MovingPlatforms.applyImpulseAt(level, hit.getFrame(), point, impulse);
```

显式冲量独立于 `movingPlatforms.enableCollisions`、接触倍率和接触限幅，不需要平台附近存在 Spark 刚体。返回 `true` 表示 Sable 已施加冲量或 VS 已接收一次性请求。VS 在物理回调中校验目标并整次交付，卸载、切换静态或位姿失效时丢弃。每次冲击只提交一次。非服务端主线程、目标不可用、Create 装置、静态船、暂停的 Sable、零冲量或非有限输入返回 `false`。

物理线程产生的冲量可直接调用 `submitImpulseAt`、`submitImpulse` 或 `submitTorqueImpulse`，参数和单位与对应的 `apply` 方法一致。使用事件当时的快照与世界作用点，`submitImpulseAt` 在提交时计算力臂。即使平台在队列等待期间移动，力臂也与产生冲量时一致。三个接口复用维度主线程任务队列，返回 `true` 只表示排队成功。执行时会复核目标身份和受力资格，失效请求会丢弃。VS 在物理步内完成最终交付。显式冲量与自动反馈互相独立，请避免重复提交同一次碰撞的反作用力。

## 验证

```powershell
.\gradlew --offline test runGameTestServer
.\gradlew --offline -PplatformTest=none runGameTestServer
.\gradlew --offline -PplatformTest=create runGameTestServer
.\gradlew --offline -PplatformTest=sable test runGameTestServer
.\gradlew --offline -PplatformTest=sable -PplatformContactImpulseScale=0 runGameTestServer
.\gradlew --offline -PplatformTest=sable-only runGameTestServer
.\gradlew --offline -PplatformTest=sable runClient
```

测试代码位于 `src/platformTest` 和 `src/createTest`。带 `platformTest` 参数的服务端在 `build/platform-runs/<模式>` 中运行，测试前后清理该目录里的专用世界。离线运行需要已缓存依赖。

`sable` 加载 Sable 1.2.2 和 Create 6.0.10-280，配套 Ponder 1.0.82。`sable-only` 单独加载 Sable。客户端使用独立的 `build/platform-runs/sable/client` 目录。Sable 的装配场地位于世界原点附近。远坐标用例只验证 Spark 与 Bullet 的变换和接触。

- `sparkMovingPlatform` 在约一千三百万格处验证双精度承托、切向冲量和方块映射。`none` 要求所有平台适配器均未启用。
- `sparkSolvedTerrain` 校验普通地形接触冲量与动量变化、POST 时序、退订和地面与平台侧壁的同一步接触。
- `sparkPreparedDeck` 在无载具时预约跨节甲板，检查平台去重、楼梯与水平末地烛的格内顶高、换形后的重新挂载和到期释放。
- `sparkRealDeck` 检查实际装配、长射线、遮挡和过滤、连续承托时的刚体复用以及换块后的接触材质。`sparkSealedDeck` 比较水下舱内外的实际湿滑系数。
- `sparkDynamicDeck` 用两艘同形自由落体船做对照。60 kg 球体以相对甲板向下 8 m/s 的速度冲击其中一艘船质心以东一格的位置。按配置倍率验证船体动量，倍率为零时要求接触成立且两船的位移、倾角、竖直速度和角速度差均接近零。
- `sparkDeckExplosion` 检查偏心冲击后的平移增速、角速度、位移和转向。`sparkDeckTorque` 对同形双船施加相反的角冲量，仅给第二艘附加线冲量，核对转向、角速度和质心运动。`sparkQueuedExplosion` 和 `sparkQueuedTorque` 从物理线程提交相同载荷，检查偏心冲击的力臂、旋转大范围预约与多船去重。接触倍率为零时也要求完整响应。
- `sparkCreateDeck` 与 `sparkMovingBearing` 验证机械轴承装拆、偏心点速度、承托、方块定位及旋转中材质与几何切换。
