# SBW 物理迁移与公共物理基础设施沉淀计划

> **状态：** 进行中（Phase 0–3 公共层已落地并通过验证；关节公共层 `physics.joint` 经评估已撤回，SBW 将直接使用原生 `New6Dof`；Phase 6 SBW 接入与 Phase 7 多版本同步未开始）。
>
> 记录/调研日期：2026-12-21；用户取舍追加：2026-12-22；首批公共层实施与验证：2026-12-22；`Vec2` 复核与 Maven Local 覆盖发布：2026-12-22。Machine-Max 未写入，旧副本保留；本轮实施改动与验证结果见 §0.2，实施后的文档状态见 §9/§11.4。
>
> 涉及仓库：Spark-Core（当前检出 `1.20.1-forge`）、SuperbWarfare（`superbwarfare`）、Machine-Max（`1.21.1`，基础设施来源）。
>
> 关联文档：[1.20.1-forge-port.md](1.20.1-forge-port.md)、[vehicle-physics-measurement.md](../../vehicle-physics-measurement.md)。
>
> 阅读约定：文中区分**已核对的静态事实**、**历史测量数据**、**已落地实现/实测**和**仍待原型验证的问题**。§1–§7、§10–§11 保留原始调研与设计记录；§8 的 `SixDofJoint`/`SixDofJointSpec`/`JointAssembly`/`PhysicsLevel.submitCreateJoint` 等为**已撤回的设计草案**，只作 SBW 自建薄适配的参考，不是 Spark-Core 现有 API。当前 Spark-Core 公共层只有 `physics.geometry`、`physics.belt`、`physics.terrain.climb`；不提供旧 fork API 兼容层。
>
> **2026-12-22 追加结论**：产品取舍已确定——旧 fork 的特化物理行为全部允许降级/简化，游戏性优先；验收底线为接地稳定、可驾驶、无明显抖动或穿模，不要求旧手感/旧数值等价，接受不复刻旧 API。伺服前馈稳定作为游戏性相关项需保留，Machine-Max 已有实现可供参考/移植。无 mesh 地形依赖的平滑高度场必须保留并接入实际接触/驱动路径（§7.3）；爬坡辅助四类照搬 MM。装配内碰撞优先用同 owner 的 `PhysicsWorld.needsCollision` 早退，不默认用 ignore。履带布局/相位、几何、地形已落地；关节经历“先做极薄句柄”后，用户评估 `SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec` 等公共类型和内部状态仍过重，决定**撤回 Spark-Core 的 `physics.joint` 公共层，SBW 直接使用原生 `New6Dof`，确有需要由 SBW 自己封装**。`physics.geometry.Vec2` 经复核**保留为独立双精度值类型**，不替换为 MC `Vec2`（理由见 §6.3，决定见 §11.4）。SBW 消费路径与地形平滑接入仍未开始。

## 0. 结论速览

1. **路线不变**：SBW 改按本仓新版 Spark-Core 重写物理接入；同时把 Machine-Max 中已经工程化的履带包络、节布局、地形攀爬辅助等通用逻辑**复制**到 Spark-Core。MM 侧代码暂不删除；先保留两边，待公共层稳定后再让 MM 委托/删除副本。
2. **首批最稳的是纯几何**：`Vec2`、`Circle2D`、`ConvexHull2D`、`BeltPath2D`、`OrderedBeltSolver` 只依赖 `java.util`，把 Java 21 API 做等价替换即可在 Spark-Core 的 Java 17 编译。`BeltPath2DTest` 的 34 个纯 JUnit 用例可随迁；履带节布局/相位/帧插值属第二批，渲染插值和模组厚度契约留在适配层。纯 Java 是事实与边界属性，**不是保留自有 `Vec2` 的理由**：普通 JUnit 同样可以加载不触碰注册表的 Minecraft 轻量类；保留 `Vec2` 是因为这套照搬 MM 的算法依赖 double 精度、完整二维运算和不可变 record 值语义（§6.3/§11.4）。
3. **地形攀爬四类源码没有 1.20.1 硬阻塞**：`ClimbRange`、`ClimbWall`、`LocalHeightField`、`TerrainSamples` 用到的 MC/JME/Spark 地形 API 在当前 1.20.1 源码中都存在；主要是换包、放宽可见性和 Forge GameTest 适配。但发现若干必须写进公共契约的行为（高度场边界外推、半径 0 越界、非有限参数、非线程安全、非事务快照），不宜当作“无坑直接发布”。
4. **多体路线已明确**：不恢复旧 fork 的 `physics.articulation` / `MultiBodySpace` / 自定义 Featherstone 求解器；每个部件都是普通 `PhysicsRigidBody`，部件间用标准 `New6Dof` 关节约束连接，固定/旋转/平移等机构由六轴限位组合表达。真正的齿轮耦合（`GearJoint`）等非 6DOF 关系继续作为辅助约束，不混入“New6Dof 万能”的说法。
5. **公共层只保留几何/履带布局/地形辅助，不做关节封装**：Spark-Core 只保留 bundled Minie 的原生 `New6Dof`；原拟 `physics.joint` 薄层已被用户评估为过重并撤回。SBW 直接用原生 `New6Dof` + `PhysicsWorld`，若有重复样板就在 SBW 内部做自己的薄适配；炮塔、悬架、履带、轮胎模型等仍留在 SBW。
6. **最大的范围风险不是铰链，而是旧 fork 的定制约束行**：SBW 的履带/轮式/空中/炮塔高级行为大量依赖 `MultiBodyAttachment` 的 weighted row、接触摩擦组、插值点行、稳像/堵转等自研求解器能力。标准 `New6Dof` 只能替代刚体树骨架，**不能直接等价替代这些行**；必须由 SBW 改写为原生接触 + 普通力/冲量/弹簧，或降级/另做原生能力。用户已于 2026-12-22 确认这些高级特化全部允许降级/简化，验收改为可用性底线；伺服前馈稳定另作为游戏性项保留（见 §0.1）。
7. **新路线不是“一定更快”**：仓内已有 1.21 基线（目前 1.20.1 分支没有接回测量任务）显示，合成夹具 32 车时，普通刚体 + New6Dof 在 AE86 上比 MultiBody 慢（0.449 vs 0.389 ms/步），在 M1A2 上反而快（1.950 vs 3.070 ms/步）。它能统一模型、减少定制 native 依赖，但性能须按真实 SBW 载具实测。
8. **SBW 已经有一部分常规刚体+New6Dof 原型**（轮式悬架/炮塔/车轮驱动），但它仍调用旧 `PhysicsJoints`，且不覆盖后坐、安装倾角、连续回转、高级履带等，不能视为迁移完成。实施应从这个已跑通的子集向高复杂度子系统推进。

### 0.1 用户已确认取舍（2026-12-22）

- **旧特化物理全部可降级**：履带耦合约束、点行轮胎、炮塔高级稳像/堵转/特殊阻尼与限位、起落架渐进/非对称阻尼等均不要求保真复刻，优先标准刚体 + `New6Dof` + 原生接触/摩擦/弹簧/伺服/电机，能简化就简化；不把“更真实”当作目标，降级后手感变化甚至提升都可接受。
- **游戏性保留项——伺服前馈稳定**：前馈稳定器涉及游戏性，不能随“全面降级”简单删掉；旧 SBW 物理稳像的复杂实现可以简化/替换，但需保留可用的前馈稳定效果。Machine-Max 已有工程化实现，可作为参考/移植来源（见 §11.3），不在 Spark-Core 公共层放载具专用稳定器。
- **验收底线**：接地稳定、可驾驶、无明显抖动或穿模；不要求旧手感、旧数值或旧性能基线等价。未设置量化帧耗门槛，后续按真实游戏场景回归。
- **API 边界**：接受不复刻旧 fork API，不建兼容层；SBW 调用点按新的薄公共层重写。
- **地形平滑必须保留（2026-12-22 追加）**：新路线没有旧 SBW 那套本地地形 mesh 可作为默认地面，不能把原始方块碰撞当最终接地方案。MM `LocalHeightField` 本身已有三轮邻域平滑、双线性插值、法线/接触计算，首批必须保留这些算法；这里的“保持现状”只指不顺手改平滑数值和边界缺陷，不是取消平滑。四类只负责算高度/接触数据，必须另接实际消费路径才会生效（§7.3）。
- **爬坡辅助照搬 MM（2026-12-22 追加）**：`ClimbRange/ClimbWall/LocalHeightField/TerrainSamples` 按 MM 现有实现、公式与测试迁入，不重新设计攀爬算法；只做 Java17/1.20.1 API、包/可见性和 GameTest 适配。平滑包含在照搬范围内。
- **同 owner 过滤优先，不默认用 ignore（2026-12-22 追加）**：一个装配的各刚体共用同一个 `PhysicsHost` owner、`collideWithOwnerGroups=NONE` 时，`PhysicsWorld.needsCollision` 会对同 owner 对返回 false；直接以这条现成路径关闭整装配自碰撞，不为每根关节设置 ignore，也不维护 pair 引用计数。仅在同 owner 过滤不适用或需选择性排除时才用 ignore（§8.5）。
- **关节不做 Spark-Core 公共封装（2026-12-22 最终收口）**：先尝试的极薄 `SixDofJoint` 仍包含 `SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec/DriveCommand` 等公共类型及缓存唤醒、取消补偿、过期清理/锁等状态机，用户评估使用麻烦、封装过重，决定撤回 `physics.joint`。SBW 直接使用原生 `New6Dof`；确有需要由 SBW 内部自建薄适配（§11.4）。
- **`Vec2` 保留为独立双精度值类型（2026-12-22 复核）**：用户提出“普通单测也能加载不涉及注册表/Level/实体的 MC 类，是否还有必要单独实现 `Vec2`”。核对后确认测试可加载轻量 MC 类的判断成立，但 `physics.geometry.Vec2` 的保留依据是数值精度、二维运算与值语义，不是单测加载限制；改用 MC 1.20.1 `Vec2`（float、运算不全、单位化阈值与值语义不同）会导致照搬 MM 的几何/履带算法 drift，因此**保留现有 `Vec2`**。详见 §6.3/§11.4。

### 0.2 首批公共层实施与验证（2026-12-22，已落地）

**实现位置（均在 Spark-Core 工作树，未提交；MM/SBW 源码未动）：**

- `physics.geometry`（Java 17，`src/main/java/cn/solarmoon/spark_core/physics/geometry/`）：迁入 `Vec2`、`Circle2D`、`ConvexHull2D`、`BeltPath2D`、`OrderedBeltSolver`（仍包私有）与 `package-info.java`。算法、公开签名、容差和异常语义与 MM 零差异，仅做 Java 17 机械替换（`getFirst/getLast`、`Math.clamp`）；来源基线与同步约定写入 Javadoc。自有 `Vec2` 经复核保留为独立双精度值类型，不以 Minecraft `Vec2` 替换（理由见 §6.3；说明已补入 `Vec2`/`package-info` Javadoc）。
- `physics.belt`（Java 17，`.../physics/belt/`）：`BeltLinkLayout`（MM `TrackBeltLayout` 外层布局，新增公共构造校验）、`BeltLinkPhase`（MM `TrackBeltPhase`）与纯函数 `BeltSagDynamics.blendFactor`（MM `TrackBeltState.sagBlendFactor`）。`InterpolatedFrame`、`LINK_LENGTH_RATIO`、厚度/渲染状态、`TrackBeltState/TrackEnvelope2D` 仍留 MM；MM/SBW 尚未委托公共层。
- `physics.terrain.climb`（Java 17，`.../physics/terrain/climb/`）：`ClimbRange`、`ClimbWall`、`LocalHeightField`、`TerrainSamples` 照搬 MM，保留三轮平滑（硬/软隔离、只降不升、不填洞）、双线性插值、法线/接触公式及所有现有边界行为；只做包/可见性/1.20.1 getter 适配。四类只产出高度/接触/几何数据，**尚未接入 SBW 轮/履带接触或驱动消费路径**；MM `CollisionHandler/SubPart/TerrainGeometry` 等保留在 MM。
- **已撤回：`physics.joint` 公共关节层**。原实现 10 个生产文件、10 个测试文件（77 条测试），虽底层仍是标准 `New6Dof`，但公共类型多且内部包含自动唤醒缓存、取消补偿、重试状态机、生命周期锁等机制，不符合“极小包装”初衷。用户决定改用原生 `New6Dof` 后，已删除 Spark-Core 中该包及测试，并恢复 `PhysicsWorld.kt`/`PhysicsLevel.kt` 的原实现（不再新增 `isDestroyed`/生命周期锁/`@Volatile world` 等联动）。原生 `New6Dof` 的探索性实测结论只作后续参考（§8.8），未作为 Spark-Core 测试保留。
- 新增 Forge GameTest：`src/main/java/cn/solarmoon/spark_core/gametest/SparkTerrainClimbGameTest.java`（3 条：半砖高度场与 `markRemoved` 即时可见/新读取器；软硬混合/4 层雪碰撞顶高 0.375 与交界 `-Inf`；真实标签/非完整形状/无碰撞植物/雪层分类，含 1.20.1 `grass` 属 `mineable/axe` 的现状）。

**实际验证结果（JDK 17，Gradle 8.14.4，`--rerun-tasks`）：**

| 验证 | 结果 |
| --- | --- |
| 保留公共层 JUnit（geometry 65、belt 40、terrain.climb 56） | **161/161 通过**，0 失败/错误/跳过 |
| 全项目 `test --rerun-tasks`（砍掉 joint 后实际重跑） | **208 tests，207 通过，1 既有失败**：仅 `DoublePrecisionNativeTest` native 版本自报 23.1.2 与内嵌声明 23.1.0 不一致（环境既有项，不在新增代码范围） |
| 全量 `runGameTestServer --rerun-tasks` | **15/15 通过**（既有 12 + 新增 3） |

**Maven Local 覆盖发布（2026-12-22 02:14 +08:00，随后执行）：** 用户要求更新文档后“覆盖发即可”。执行 `publishToMavenLocal`（含 `compileJava`、`reobfJar`、`publishMavenPublicationToMavenLocal`）**BUILD SUCCESSFUL**，覆盖 `cn.solarmoon:spark_core:1.20.1-2.0.0`：`~/.m2/repository/cn/solarmoon/spark_core/1.20.1-2.0.0/spark_core-1.20.1-2.0.0.jar` 为 24,913,058 bytes、SHA-256 `B7EB04BB3D22089CD6B5D4A0EDC8E53754434FFF2639BB1E4E64E52902A33EB0`（覆盖前旧产物 24,828,906 bytes、SHA-256 `3C7EA9D3B9783F980B912C7A34C9E77799BC887A0E6A1FDF931BB942F52307A3`）；POM 仍为 770 bytes、SHA-256 `DF6F6C0833D879FE83806486CCFCC8DC07F9DCEF7D4EA9FB31579377DAE86F3F`；`maven-metadata-local.xml` 的 `lastUpdated` 更新为 `20261221181432`。已核对覆盖后的 jar 含 `physics.geometry`（含 `Vec2`）、`physics.belt`、`physics.terrain.climb` 新类。此次仅更新计划文档与两处 Javadoc 注释，未改任何算法、公开签名或测试；上表测试结果仍是撤回 joint 后、本次文档更新前对同一份逻辑代码的实测。

**与设计草案/原计划的偏差与诚实边界：**

- 关节层撤回后，Spark-Core 不提供 `SixDofJoint`、关节线程门面、自动唤醒/缓存、例外 ignore claim 管理或 `JointAssembly`；SBW 直接用原生 `New6Dof` 时必须自行遵守：物理线程操作、先加入刚体再加关节、按 `removeJoint → destroy → 移除刚体` 顺序、常规自碰撞走同 owner 零组过滤。原生 `New6Dof` 的默认值/符号/弹簧单位/休眠与生命周期注意点见 §8.2/§8.8（来自临时探针，未保留为仓库测试）。
- 暂停的关节探索暴露出需要 SBW 原型实测的边界：真实 Forge 服务器多线程协程 `close()/restart()` 与直接 `world.destroy()` 的并发时序、`NeedsCollisionEvent` 监听器覆盖、大坐标（如 3e7）精度/漂移、长期休眠阈值、性能/求解行数；本轮不把这些计入已验收，也不在 Spark-Core 提供对应封装。
- 地形边界保持 MM 现状并已用文档+测试锁定：`getHeight` 网格外线性外推、`radius<1`（尤其 0）越界、NaN/Inf 传播、重复 `smooth()` 非幂等且覆盖 raw、硬软交界任一角无效返回 `-Infinity`、`solveContact` 最多三次固定点/NaN 跳过等；本轮**不修**这些行为，后续要改须单列契约与对照。
- 许可/归属：用户已确认仓库拥有者/合作者允许将 MM 代码放入 Spark-Core；各迁移文件保留来源与基线提交 `e2efdfbd`，未自行新增法律文本，正式发布前的许可声明由仓库所有者决定。

## 1. 决策摘要

1. **SBW 改用本仓 1.20.1 Forge 的 Spark-Core，并按新核心重写物理接入层。**
   - 不再以旧内嵌包 `cn.solarmoon:spark_core:1.20.1-1.4.8` 的 API 作为兼容目标，也不为它反推完整兼容层。
   - 旧内嵌包是第三方深度修改的 fork，原仓库已删除；本仓没有它的上游源码，不能依赖它继续演进。它只作行为对照与临时回退。
   - 旧 fork 的 `physics.articulation.*` 依赖其定制 native 求解器；本路线明确放弃它，不尝试在标准 Minie/Bullet 上“仿造同名 API”。
2. **配套把 Machine-Max 中通用、与模组无关的物理基础设施沉淀到 Spark-Core。**
   - 两类明确候选：**履带包络/节布局几何**、**地形攀爬辅助（可爬范围、虚拟立面、局部高度场、地形采样适配）**。
   - MM 代码暂不删除；先复制到 Spark-Core，行为由共享测试锁定。MM 继续使用自己的副本，直到新公共层在 SBW/MM 上验证稳定。
   - 公共层不出现 `SubPart`、`TrackLink`、MM 控制/渲染状态、SBW 载具实体或内容包类型；模组适配与渲染状态留在各自模组。
3. **多体一律采用常规刚体 + New6Dof。**
   - 每个成员是标准 `PhysicsRigidBody`，质量/惯量/碰撞形状/碰撞组由装配者正常设置。
   - 部件间拓扑由 `New6Dof` 的六轴限位、原生 motor/servo/spring 表达；复杂多轴机构优先“多个单自由度关节串链”，不把多轴大角度旋转硬塞进一个欧拉型 6DOF。
   - 不引入 `MultiBodySpace` 或自定义约束求解器；旧 fork 的 `MultiBodyAttachment` / `NativeConstraintRows` 不在公共层复刻。
4. **先调研设计，后开工。** 2026-12-22 已确认产品取舍（§0.1/§11）与首批范围（§11.4），并已完成 Phase 0–3 公共层实施与验证（§0.2）；关节公共层经用户评估后撤回（Phase 4/5 取消），Phase 6 SBW 接入与 Phase 7 多版本同步仍待做。实施顺序为：纯几何 → 履带布局/相位 → 地形攀爬 → SBW 直接用原生 `New6Dof` 做由简到难的子系统重写 → 多版本同步/最终移除旧 jar。详见 §9。

## 2. 调研范围、证据口径与上一版勘误

### 2.1 证据来源

- **静态源码核对**：Spark-Core 当前 `1.20.1-forge` 工作区；Machine-Max `1.21.1` 源码与测试；SuperbWarfare 当前主源码；bundled jME/Minie Java 源码；本机 Libbulletjme 23.1.x native 源（用于确认 `New6Dof` 的 DOF/motor/spring 语义）。
- **旧 jar 仅作接口对照**：用 `javap -public/-p` 查看 `1.20.1-1.4.8` 类/签名/资源结构，不复制或反编译其实现作为代码来源；旧 fork native 的导出/符号只用于识别哪些能力依赖定制求解器。
- **历史测量数据**：[vehicle-physics-measurement.md](../../vehicle-physics-measurement.md) 中 2026-11-30 的 1.21 基线。该文档所述的 `physicsMeasurementTest` 在当前 `1.20.1-forge` 的 `build.gradle.kts` 中没有 sourceSet/task 配置，`src/physicsMeasurement` 只是遗留源码，不能直接当成本轮实测结果。
- **本轮未执行构建、测试或游戏内运行**；所有“实测/动态/性能”结论均标明需后续验证。

### 2.2 证据分层

| 等级 | 含义 | 本文中的例子 |
| --- | --- | --- |
| 已核对事实 | 源码/编译字节码/旧 jar 签名可直接复核 | Java 17 API 缺口；1.20.1 地形 API 存在；`New6Dof` 默认限位规则；`addJoint` 默认不禁相连碰撞 |
| 历史测量 | 既有夹具数据，不代表真实游戏负载 | 32 车 rigid vs MultiBody 的 ms/步 |
| 已撤回/历史设计草案 | 不作为 Spark-Core 现有 API | `physics.joint`、`SixDofJoint*`、`JointAssembly`（已撤回，仅留参考）；`BeltLinkLayout` 已落地 |
| 待原型实测 | 静态阅读无法定论 | `New6Dof` native spring 的稳定域/符号、远坐标精度、实际 SBW 手感与性能 |

### 2.3 对上一版文档的勘误/补充

- 原先把 `TrackBeltLayout` 写作“只依赖 `BeltPath2D`/`Vec2`”不准确：它的嵌套 `InterpolatedFrame` 还依赖 `TrackRenderer.LINK_LENGTH_RATIO` 和渲染轮轴/帧插值语义；直接整类复制会带入渲染依赖。详见 §6。
- `TrackWaterGameTest` 是 MM 履带拨水 GameTest，与高度场/攀爬无调用关系，已从地形迁移测试清单移除；它留在 MM。
- `TerrainGeometry` 实际在 `common/mech/part/TerrainGeometry.java`（不是 `util/terrain/`），是 MM 专用复合形状缓存，不迁。
- `LocalHeightField` 生产路径是半径 3（`7×7=49` 列），不是 11×11；11×11 仅当半径扩大到 5。
- `TrackBeltLayoutTest` 实际 14 个用例（不是旧笔记的 21 个），`BeltPath2DTest` 34 个；这些数量只说明覆盖量，不替代实际测试运行。
- 多体旧能力不是“一个 Bullet 关节集合”：旧 `PhysicsJoints`/`TrackRun*` 是建立在普通刚体+`New6Dof` 上的应用层；真正无法直接替代的是 `articulation.*` 与 `MultiBodyAttachment` 的定制 native 求解行。原文档的汇总表容易把两者混在一起，本轮拆分见 §4/§5。

## 3. 当前基线

### 3.1 Spark-Core（`1.20.1-forge`）

- 基线提交 `89728402 feat(forge): 适配 Minecraft 1.20.1 Forge 物理核心`。本地 Maven 发布配置已能发布 `cn.solarmoon:spark_core:1.20.1-2.0.0` 的 `reobfJar` 运行产物（此前验证）。
- 当前能力：Forge 1.20.1 的常规刚体/碰撞/地形/事件/网络/任务调度/部分动画工具与行为树/MoLang 等；**没有**旧 fork 的整套多体、关节封装、悬挂、履带运行时、精确查询/约束行层。
- 构建：Java 17 toolchain、Kotlin 2.0.0、legacyforge 2.0.91、JUnit Jupiter 5.10.2；`test` 用 JUnit Platform、排除 `performance` 标签；测试运行时通过 `TestNativeExtension` 自动加载 Bullet native。很多动画/粒子/客户端模块仍在 `exclude` 中。
- 测试基线：47 个 JUnit 用例中 46 过，唯一既有失败是 native 版本声明 `23.1.0` 与定制 DLL 自报 `23.1.2` 不一致；`New6DofRotationOrderTest` 已存在并通过，但只验证 rotationOrder 字段映射，不验证动力学。GameTest 12/12 通过，不覆盖关节。
- 桌面优先加载 `bullet_dpmt`（双精度、多求解线程），失败回退 `bullet_dp`；位置有 Dp 接口，但 `New6Dof` 的全部 Java 参数/读取仍是 `Vector3f/Matrix3f/float`。

### 3.2 SuperbWarfare（`superbwarfare`）

- 保留的构建改动：`spark_core_version=1.20.1-2.0.0`；exclusive 仓库只锁旧 `1.20.1-1.4.8`、让新版本走 mavenLocal；`jarJar` 下限改成 `[1.20.1-2.0.0,1.20.2)`。这些改动尚未提交，当前 `compileKotlin` 预期失败（44 个文件、1,610 条错误），是迁移工作面基线而不是本轮回归。
- Java 17、Kotlin 2.0.0；旧 jar 仍在 `libs/maven`，可临时回退。
- 当前 HEAD 已存在一部分**非多体的常规刚体+New6Dof 原型**：`VehicleBody.kt` 的轮式悬架、炮塔/炮管、转向与车轮电机等直接 new `New6Dof` 并调用旧 `PhysicsJoints`。它不能证明完整迁移，但证明新路线在代码形态上可行，且可作为 SBW 适配层的第一批参考。

### 3.3 Machine-Max（`1.21.1`，基础设施来源）

- 分支 `1.21.1`；使用 Spark-Core `1.0.1054` 与 `../Spark-Core`；Java 21 toolchain；JUnit Jupiter 5.10.2；GameTest 用 NeoForge 注解。
- 候选源码、算法说明与测试都在本仓，详见 §6/§7。本轮不修改 Machine-Max；2026-12-22 只读核对时该工作区存在非本轮产生的未提交改动，本文仅引用所读文件当时的内容。

## 4. 旧 fork 与新核心的真实差距

### 4.1 类数量级（沿用 2026-12-21 对旧内嵌 jar 与新发布 jar 的对账）

| 指标 | 旧内嵌 `1.20.1-1.4.8` | 新 `1.20.1-2.0.0` |
| --- | ---: | ---: |
| `cn.solarmoon.spark_core` class 文件（含内部/匿名类） | 337 | 306 |
| 其中 `physics.*` class 文件 | 278 | 115 |
| 两版共有 Spark class 文件 | 75 | 75 |
| 各自独有 Spark class 文件 | 262 | 231 |

数字只用于判断量级；新核心的 115 个 `physics.*` 中很大一部分是 bundled jME/Minie 物理类/地形/查询工具，不等于有 115 个高层应用 API。

### 4.2 旧 fork 额外分层各是什么

| 旧层/代表类 | 旧实现性质 | 新核心现状 | 本路线处理 |
| --- | --- | --- | --- |
| `physics.body.PhysicsJoints` 等关节便利层 | 纯 Kotlin 静态门面：锁/限位/roll motor/成对力等，最终调用普通 `New6Dof`、`SixDofSpringJoint`、`PhysicsRigidBody`；**不依赖定制 native 导出** | 无同名类；raw `New6Dof`、`PhysicsRigidBody` 在 | 不逐 API 复刻；在 Spark-Core 做通用薄封装，车辆/履带专用预设放 SBW |
| `physics.track.TrackRun*` | 旧 fork 的履带链应用层：`TrackRunAssembly` 用普通刚体 + `New6Dof` 创建链，`TrackRunRuntime` 负责调度/快照/限幅；没有 track 专属 native 导出 | 无；SBW main 的运行路径也未使用 `TrackRunRuntime`，仅部分编译校验引用 `TrackRunSpec/TrackRunLinkSpec/TrackRunLinkShape` | 不重建一套 `TrackRunRuntime`；几何用公共层，运行时由 SBW 基于通用关节/刚体改写；校验类型随 SBW 编译面清理 |
| `physics.articulation.*`（`MultiBodyDefinition/InitialState/Queries/Steps/Vector3d/Rotation3d` 等） | 封装 Bullet Featherstone 多体，并由旧 fork 定制 native（`libbulletjme` 定制导出 + `libarticulation_api`）提供初始安装、树检查、步进等 | 无；新核心只有普通 `PhysicsSpace`/bundled 标准 MultiBody 类，但本路线不使用 | 废弃，不移植；由普通刚体 + `New6Dof` 重建拓扑，查询/初态/控制改写 |
| `MultiBodyAttachment`、`GroundDynamicsControl`、`TreeImpulses` 等高级控制 | 注入旧自定义求解器的“加权关节/点行”、摩擦组、接触捕获、弹性行、冲量读取；19 个定制 native 导出 | 无对应物；标准 `New6Dof` 是两刚体间的 typed constraint，不能表达多体坐标加权/共享摩擦预算等 | **不能直接替代**；SBW 必须重做或简化算法（§5.4/§8.6）；公共层不承接这类领域求解器 |
| `physics.constraint.NativeConstraintRows` / `WorldConstraintRows` | 另一套通用耦合约束/接触行实验接口；所需独立 rows adapter 并不随旧 jar 打包，默认路径不可用 | 无 | 不迁移、不视为依赖；除非未来单独立项，本路线不提供该层 |
| 精确地形/查询/插值扩展（`ExactTerrainBox`、`TerrainRegionSnapshot`、`sweepBody` 等） | 旧 fork 的增量地形盒/区域快照/双精度接触读取等 | 新核心有基础 `SectionSnapshot`/`WorldSnapshot`/`QueryBroadphase`，无这些扩展 API | SBW 重写时按需用现有快照/扫掠/普通 Bullet 查询；公共层从 MM 提取的是局部高度场/采样等可移植算法，不复制旧查询 API |

**结论**：旧 fork 的优势主要来自 **自研多体求解器 + 与其耦合的接触/摩擦行**；普通 `PhysicsJoints`/`TrackRun` 本身是标准刚体之上的应用代码，不构成必须兼容 native 的理由。新路线用标准能力换取可维护性，代价是高级行为需 SBW 重新设计。

## 5. SBW 使用面与替代边界

### 5.1 物理代码体量（沿用 2026-12-21 统计）

`src/main/kotlin/com/atsuishio/superbwarfare/physics/` 共 **126 个 Kotlin 文件、44,179 行**（非空 41,237；去注释代码约 35,514）。

| 子系统 | 文件 | 总行数 | 占物理包 | 直接 import Spark 文件 | 当前报错文件 | 编译错误 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `tracked/**`（含 `belt/`、`render/`） | 70 | 25,821 | 58.4% | 28 | 28 | 790 |
| 根目录共享/核心 | 23 | 7,686 | 17.4% | 7 | 7 | 283 |
| `air` | 15 | 4,552 | 10.3% | 4 | 4 | 183 |
| `wheeled` | 4 | 2,231 | 5.0% | 1 | 1 | 188 |
| `ground` | 8 | 1,832 | 4.1% | 0 | 0 | 0 |
| `water` | 4 | 1,331 | 3.0% | 1 | 1 | 81 |
| `turret` | 2 | 726 | 1.6% | 1 | 1 | 77 |
| `physics/` 合计 | **126** | **44,179** | 100% | **42** | **42** | **1,602** |
| 外部直接依赖文件 | 2 | — | — | 2 | 2 | 8 |

- 42/126 = 33.3% 的物理文件直接 import Spark，占物理代码 25,769 行 = 58.3%；其余 84 个无直接 Spark import、本轮无诊断，其中大量独立数学/传动/气动/控制算法应优先复用。
- 44 个直接依赖文件全部报错；1,610 条错误中 1,272（79.0%）是 `Unresolved reference`；前 7 文件占 60.5%，前三为 `AnimatedBeltRuntime.kt` 261、`VehicleBody.kt` 204、`WheeledTreeRuntime.kt` 188；tracked 占 49.1%。
- 物理包外另有 49 个源文件（46 Kotlin + 3 Java）引用 Spark 或 SBW `physics.*`，合计 114 处引用，所在文件约 25,842 行；多数是实体/渲染/网络大文件中的少量调用。测试仅 6 个 JUnit 文件，物理相关 4 个，无 GameTest 源码。

### 5.2 对旧多体/关节能力的直接依赖量

以下为当前 SBW 主源码的词法出现次数（`rg -o`，包含 import/类型引用，不等同实际调用次数）：

| 符号 | 出现次数 | 涉及文件 | 说明 |
| --- | ---: | ---: | --- |
| `MultiBodyAttachment` | 64 | 9 | 真正依赖定制约束行的主要证据 |
| `MultiBodyQueries` | 72 | 13 | `PointState`/`jointPositions`/`response` 等查询 |
| `MultiBodyDefinition` | 69 | 8 | 各运行时/装配 helper 的定义构建 |
| `MultiBodyInitialState` | 10 | 5 | 五个运行时装配初态 |
| `MultiBodySteps` | 1 | 1 | 主要经旧引擎内部步进 |
| `MultiBodySpace` / `MultiBodyCollider` / `MultiBody` | 44 / 30 / 28 | 10 / 9 / 13 | Bullet 多体世界、碰撞体、树对象 |
| `NativeConstraintRows` / `WorldConstraintRows` | 0 | 0 | 主源码未直接使用；不作为依赖 |

现有常规刚体原型侧：`PhysicsJoints` 62 次/4 文件，直接 `New6Dof` 23 次/5 文件（`VehicleBody`、`TrackedClosedBelt`、`TrackedConstraintSpec`、`TrackedJointFactory`、`TrackedSuspensionSprings` 等）。其中 `TrackedJointFactory`/`TrackedClosedBeltDrive`/`TrackedArticulationLayout` 等实体履带旧原型在当前 main 没有完整生产调用者，不应把其中的孤立引用当成新公共层必需能力。

### 5.3 各子系统的旧实现与迁移判断

| 子系统 | 旧实现实际用了什么 | 新实现/边界 |
| --- | --- | --- |
| 轮式（opt-in 多体） | 每轮 `PRISMATIC` 悬架小车，转向轮串 `REVOLUTE`；轮子不物理自转，靠加权点行做驱动/侧偏；`suspension`/`prismaticLimit`/`jointLimit`/`weightedRow`/摩擦组 | 2026-12-22 已定简化路线：刚体轮 + 悬挂 prismatic + 转向 revolute + 轮转 motor + 原生摩擦/接触/外环驱动；不要求重写旧点行轮胎模型保真。两者不可同时叠加 |
| 履带（最大面） | 车体 + 每侧固定导轮、可动负重轮（`FIXED`/`PRISMATIC`），无物理轮转/履带板铰链；大量 `weightedRow`（张力、跨轮峰接触、共享摩擦预算、非对称回弹/缓冲）、`prismaticLimit`、`suspension`；查询 `impulses()` | 2026-12-22 已定可降级：独立轮体/悬挂/导向 + 原生接触 + 普通力/冲量，或更简化的独立轮悬挂/几何动画履带；不要求复现旧加权耦合行，只保接地稳定、可驾驶、无明显抖动/穿模 |
| 炮塔/炮管/后坐（所有载具） | `REVOLUTE` 炮塔 yaw → `REVOLUTE` 俯仰（/安装倾角、配重）→ `PRISMATIC` 后坐；原生 `New6Dof` 可表达每段，但旧实现用自研加权行做有限力矩 PD、限速/限加速、稳像前馈、堵转检测、非对称阻尼弹簧和单侧限位 | 2026-12-22 已定：串链 `New6Dof`（每段单自由度）+ 原生 servo/spring/motor，旧高级稳像/堵转/阻尼可降级；伺服前馈稳定作为游戏性项保留，参考/移植 MM 实现（§11.3），不复刻旧物理稳像器 |
| 起落架（air） | 每轮 prismatic 支柱 + 可选转向 revolute；旧实现用 weighted row 做渐进油气弹簧、非对称阻尼、收起位置伺服、轮胎点行 | 2026-12-22 已定可降级：prismatic + 原生 spring/motor 基线；渐进/非对称阻尼和点行轮胎不再作为保留项 |
| 船体/固定炮台/机身姿态 | 浮力、气动、推进、扶正、防滑等本来就是对根刚体的力/力矩；炮塔/拖轮之外没有复杂多体动力 | 根刚体直接保留；拖轮视觉滚动可用速度积分，未必要独立刚体/关节；炮塔链沿用上述 |
| 独立轮转/档位/传动 | 旧多体热路径没有物理轮转关节，旋转多为视觉；现有常规刚体原型才引入轮转 motor；旧 `TrackRun` 原型另有 `GearJoint` 例子 | 2026-12-22 已定走简化路线：优先标准物理轮转/原生 motor，不要求复刻旧轮胎模型；公共层提供 motor 等通用能力，领域参数留 SBW |

### 5.4 三类“约束”必须分开

1. **真正的双刚体拓扑约束**（固定、转动副、移动副、串联机构）：标准 `New6Dof` 可直接表达；需要公共薄封装与生命周期，不需要新求解器。
2. **辅助非 6DOF 约束**：如 `GearJoint` 的齿轮/传动比耦合，仍由普通 Bullet 约束承担；公共装配层可选择支持登记“其他 `PhysicsJoint`”，但不要把它们说成 `New6Dof` 的特例。
3. **旧求解器内部的高级广义约束/接触行**：`MultiBodyAttachment.weightedRow/updatePointRow/updateJointRow/configureFrictionGroup/setDriveDirection` 等依赖旧多体广义坐标和耦合接触求解。公共层**不应**用同名 API 包装；它们对应的是 SBW 自己的控制/接触算法重写，不能靠换关节类型无损迁移。

## 6. 履带包络与节布局：调研与设计

### 6.1 源码组成、依赖与测试归属

| 文件/层 | 规模/可见性 | 依赖与性质 | 建议归属 |
| --- | --- | --- | --- |
| `util/geometry/Vec2.java` | 95 行，public record | 纯 Java 标准库；双精度、不可变 | Spark-Core 纯几何首批 |
| `util/geometry/Circle2D.java` | 23 行，public record | 纯 Java；有限圆心、半径 ≥0 | 同上 |
| `util/geometry/ConvexHull2D.java` | 115 行，public final | 纯 Java；凸包/圆采样/周长；`EPS=1e-12` | 同上 |
| `util/geometry/BeltPath2D.java` | 1,142 行，public final | 纯 Java；有序非凸闭环：外公切线+凸角圆弧、凹角点接触、两轮退化/包含、凸包回退、弧长/切向/法向采样、四次曲线垂度 `withSag` | 同上 |
| `util/geometry/OrderedBeltSolver.java` | 407 行，**包级私有 final** | 纯 Java；`BeltPath2D` 的公切线图最短路求解后端；`solve`、`BeltPath2D.fromData`、`SegmentStart` 都是包级访问 | 必须与 `BeltPath2D` 同包，原样保留包私有 |
| `client/render/renderer/TrackBeltLayout.java` | 175 行，包级 final | 外层节布局只依赖 `BeltPath2D/Vec2`；但嵌套 `InterpolatedFrame` 依赖 `TrackRenderer.LINK_LENGTH_RATIO=0.92`、轮轴旋转、跨 tick 帧插值 | 第二批：抽 `BeltLinkLayout`；渲染帧插值留 MM 或单独参数化，不进首批 |
| `client/render/renderer/TrackBeltPhase.java` | 60 行，包级 final | 零依赖原始类型；角度展开、输送积分、断带冻结；属视觉输送相位 | 可选第二批 `BeltLinkPhase`，非物理必需 |
| `client/render/renderer/TrackBeltState.java` | 337 行，包级 | 依赖 MC `Mth/Level/AABB`、JOML、MM `SubPart/TrackLink/TrackEnvelope2D` 与渲染常量；负责扫掠余隙/支撑确认/缓存 | 留 MM；若需共享只抽 `sagBlendFactor(seconds)` 等纯函数 |
| `common/mech/vehicle/track/TrackEnvelope2D.java` | 223 行，public | MM 专用适配：`SubPart/TrackLink` 取位姿、JOML 4×4、厚度契约 `radius=碰撞半径-履带厚度`、凸包回退与限速告警 | 留 MM；未来可将其 `buildPoses(List<Matrix4f>, radii, thickness, clockwise)` 抽为可选通用 `BeltEnvelopeBuilder`，但不在首批 |
| `TrackBeltLayoutTest.java` | 14 个用例 | 依赖 `InterpolatedFrame`（L87 用 `TrackRenderer.LINK_LENGTH_RATIO`）、`TrackBeltState.sagBlendFactor`（L41）、`TrackBeltPhase`、`getFirst()`（L150） | 拆分为核心布局/相位测试（迁）与渲染插值回归（留 MM） |
| `TrackEnvelope2DTest` / `TrackLinkPoseTest` / `TrackLinkCountPeriodTest` | 8 / 2 / 1 | 分别依赖 JOML+适配器 / JOML 渲染位姿 / 内容包模板+Gson 校验节数取整 | 均留 MM；`TrackLinkCountPeriodTest` 不是几何单测 |

`BeltPath2DTest` 的 34 个纯 JUnit 用例无 MC/JME/JOML/渲染依赖，覆盖核心包络、两轮、凸包回退、垂度、弧长、轮组随机布局等，可直接换包迁移。

### 6.2 Java 17 兼容点（仅机械替换）

MM 为 Java 21，Spark-Core 为 Java 17。候选源码/测试中实测只发现两类 Java 21 API：

| 位置 | Java 21 用法 | Java 17 等价写法 |
| --- | --- | --- |
| `BeltPath2D.java` L423/489/491/565/570 | `List.getFirst()/getLast()` | `get(0)/get(size()-1)`（原调用点列表均非空） |
| `BeltPath2D.java` L677/703/704/829 | `Math.clamp(double,double,double)` | `Math.min(max, Math.max(value, min))` |
| `TrackBeltLayout.java` L26-27、L124 | `getFirst()/getLast()`、`Math.clamp(float,float,float)` | 同上；`Math.min(1f, Math.max(0f, partialTick))` |
| `TrackBeltLayoutTest.java` L150 | `wheels.getFirst()` | `wheels.get(0)` |
| `TrackBeltState.java`（若抽 `sagBlendFactor`） | L129/134 `getFirst`；L197 `Math.clamp` | 同上，`TICK_SECONDS=0.05` 与 `SAG_SECONDS=0.15` 保持原值 |

在边界有序且有限时，上述 `Math.clamp` 替换与 JDK 21 实现逐位等价（NaN 继续传播，`-0.0` 被标准 clamp 归一为 `+0.0`，不要用会保留 `-0.0` 的三元式替代）。`record`、`var`、`List.of/copyOf`、`Math.fma`、`Stream.toList()` 等在 Java 17 均可用；未发现 switch 模式等更新语法。若以后连 `TrackEnvelope2D`/测试一起复制，还需改 `getFirst`（L144/L177 等）。

### 6.3 推荐设计与边界

**首批：纯几何核心，最小改动复制**

- 包：`cn.solarmoon.spark_core.physics.geometry`，五个文件放同一包，保持类名、公开签名、双精度/容差与行为；`OrderedBeltSolver` 仍包私有。不要放入现有 `util`（`SparkMath.kt` 已依赖 MC/JME/JOML，并非纯数学包），也不要为了“通用”把 `BeltPath2D` 拆分改写。
- 先保留 MM 原副本；Spark-Core 副本在文件头 Javadoc 记录来源提交（MM `e2efdfbd`）和维护约定。两边由同一份 `BeltPath2DTest`（34 个）作为行为契约。等 SBW/MM 都消费公共层后，再让 MM `TrackBeltLayout` 等委托并删除副本（本轮不做）。
- **为什么保留自有 `Vec2`、不换成 MC `Vec2`（2026-12-22 实码复核）**：
  - 测试加载不是障碍也不是理由：Forge 的普通 JUnit classpath 带 Minecraft，仓库已有纯单测直接导入 MC 类；不触碰注册表/Bootstrap 的轻量数据类可以加载（部分类可能因静态初始化牵连更多内容，方块状态/注册表/Level/实体相关仍用 GameTest）。所以“能脱离 MC 跑单测”只是几何/履带包的边界属性，不足以单独证明需要自建向量。
  - 真正的约束是数值与语义：`physics.geometry.Vec2` 是不可变 `record`（double `x()/y()`，自动值相等与 `hashCode`），带 `add/sub/mul/div/dot/cross/length/lengthSquared/distance/normalized/leftNormal/rightNormal/rotate/angle/fromAngle/isFinite`。`BeltPath2D`/`OrderedBeltSolver`/`ConvexHull2D`/`BeltLinkLayout` 直接使用这些运算，且算法里有 `1e-9`、`1e-12` 容差及 `EPS*EPS` 级比较。核对 Spark-Core 实际使用的 1.20.1 `net.minecraft.world.phys.Vec2` 源码：它是公开可变字段的 `float x, y` 普通类，只有 `add/scale(float)/dot/length/lengthSquared/normalized/negated/distanceToSqr` 等 float 运算，缺 `sub/cross/rotate/angle/distance/left/rightNormal/fromAngle/div/mul(double)/isFinite`；`normalized()` 在长度 `< 1e-4F` 就返回 `ZERO`（本类为 `<= 1e-12`）；`equals(Vec2)` 只是重载，没有重写 `equals(Object)/hashCode` 的值语义。float 在 1 米附近的 ULP 约 `1e-7`，分辨不了上述容差。
  - 因此替换不是改 import 或加几个扩展函数，而是把照搬自 MM 的整套几何/履带算法改成 float 重写，会破坏与 MM 的零算法差异和 34 条共享契约。JOML 等可变向量也没有 record 值语义并需同类改写；仅改名如 `Vec2d` 也无必要收益。结论：**保留现有 `Vec2`**；在 Javadoc 明确导入并只把“不依赖 Minecraft”表述为边界属性；SBW 适配层按需在 `geometry.Vec2` 与 MC/JME/JOML 类型间转换。

**第二批：履带策略层（取决于 SBW 复用需求）**

- 包：`cn.solarmoon.spark_core.physics.belt`。
- `BeltLinkLayout`：来自 `TrackBeltLayout` 外层纯采样调度——构造 `(BeltPath2D path, ArcContact contact, int count, double pitch, double entryLabel)`；提供 `count()/isValid()/spacing()/spacing(sample)/sample(index)`。啮合段用固定角步距并返回 `edgeIndex=-1` 的采样，剩余路径按弧长分布；不引用 `TrackRenderer`。
- `BeltLinkPhase`（可选）：来自 `TrackBeltPhase`，零依赖，若 SBW/共享渲染需要再公开；`BeltSagDynamics.blendFactor(seconds)` 仅当共享垂度滤波时才抽，不把渲染器状态搬进公共层。
- `InterpolatedFrame` **不进首批**：它含轮轴方向/视觉自转/半长比例等表现层决定。若 SBW 确实需要同一套跨 tick 插值，另设计纯数值 `BeltFrameInterpolator`，显式传入轮轴符号、`linkLengthRatio`（或只输出米制点/法线/间距，由模组算半长）。
- MM 的 `TrackEnvelope2D`、厚度 `R−t`、`InterpolatedFrame`、具体渲染常量、内容包节数校验留 MM。公共几何只接受调用方给的圆组/半径，不内置 MM 的 `R−t` 或 SBW 的 `R+0.5t`。
- 可选后期通用适配：若 SBW 也要“轮位姿+碰撞半径+厚度→圆组”，再抽 `BeltEnvelopeBuilder`（JOML `Matrix4f` 版），回退策略/告警由调用方传入或返回原因，不把 MM 日志/常量带进公共层。

### 6.4 必须写进公共契约的行为与风险

- **显式绕向**：`build(List,double,boolean clockwise)` 是运行时入口；便利二参 `build` 用二维 Y-up/“下行程优先”的启发式判断，只适合作者侧/常规布局。SBW 持久化的绕向必须显式传入；`reversedFromInput()` 只在两轮规范化时可能为 true。
- **不自动回退凸包**：核心 `validateInput` 对重叠轮（>2）抛普通 `IllegalArgumentException`，相邻轮心重合抛 `DegenerateLayoutException`。适配层只在 `DegenerateLayoutException` 或 `hasOverlappingWheels` 时回退 `convexFallback`；其它几何失败应报告/返回 null，不能吞掉所有 IAE 而抹掉抬轮凹口。
- **单位/模型**：米、弧度、平方米；`withSag` 用四次曲线 `16u²(1-u)²`、32 步、轮盘余隙 0.0005 m、二分容差 0.0002 m；`MAX_SAG_HEIGHT=0.12`。SBW 现有 `TrackedBeltPath`/`ClosedTrackLoopSolver`/`BeltSag` 用不同的半径、`ceil` 节数与抛物线垂度；接入时必须显式选择/标定，不能假设两者外观与节数一致。
- **状态所有权**：基础 `BeltPath2D` 不可变、可共享；`SagBuffer`/`heights[]` 调用方独占且非线程安全；`withSag` 返回的形变路径引用该缓冲，缓冲下次复用后旧路径会变。`withSag` 会原地改写 `heights`：失败/无有效段时清零，但凸包 fallback（`segments` 为空）直接返回 `this` 且不清零；边界用例需测试锁定。`SagBuffer` 整圈校验含端点相交，求解器自交检查只判严格内部相交，两者不同。
- **性能/数值**：公切线图的每跨段可见性为近似 O(n³)，总最坏约 O(n⁴)，另有 O(m²) 自交检查（m 含 1° 弧采样，整圈约 360 点）；当前测试随机最多 7 轮，未测 32 轮/实际帧耗时。`ConvexHull2D` 的绝对 `1e-12` 容差和凸包 128 段采样对极小半径、近整数节数边界敏感；MM 的 `MIN_RADIUS=1e-4` 与告警策略应留在适配层。
- **`BeltLinkLayout` 细节**（第二批）：`spacing()` 有 `max(pitch, ...)` 下限而 `spacing(sample)` 无，包络偏短时两者可能不一致；全圆接触 `rest=0` 时 `isValid=false`；构造函数当前无 `count/pitch/contact` 校验。公共版应补契约/测试后再发布。

### 6.5 验收

- 复制五个几何文件 + `BeltPath2DTest` 到 Spark-Core Java 17；几何/履带源码不引 MC/JME/JOML（边界属性，不是保留 `Vec2` 的理由）；34 个原用例全绿，并补 Java 17 clamp 的 NaN/`-0.0`、`withSag` 缓冲复用/凸包 heights、异常分类、更大随机轮组等缺口。
- 第二批若做：把 `TrackBeltLayoutTest` 14 个按上表拆分，核心布局/相位断言迁 Spark-Core，`InterpolatedFrame`/渲染常量断言留 MM；对同一固定/随机输入做新旧布局逐节对拍，再让 MM 委托。

## 7. 地形攀爬辅助：调研与设计

### 7.1 目标四类与边界

| 类型 | 职责/关键行为 | 依赖 | 现行可见性 | 建议 |
| --- | --- | --- | --- | --- |
| `ClimbRange`（record `bottomY,stepHeight`） | 以 `floor(bottomY-0.1)` 找支撑起点，向上沿连续地表列检查；整列都满足 `top>searchY` 且 `top-bottomY<=stepHeight` 才收集；负 `stepHeight` 禁用；恰好等于步高允许 | MC `BlockPos`、`ToDoubleFunction`、`Set` | 包私有 record/方法 | 公共化首批；保留浮点常量与语义 |
| `ClimbWall`（record `obstacle,normal,penetration,rise,speculative`） | 按 `center+velocity*stepSeconds` 预测，在可爬列旁找超高障碍的虚拟水平法线立面；当前侵入给 `min(currentPenetration,maxPenetration)`，预测接触 `penetration=0`；只描述几何，不改 Bullet 接触 | JME `Vector3f`、MC `BlockPos/Direction`、集合/回调 | record 已 public；`SideFace/find` 包私有 | 公共化 `find` 与 `SideFace`；调用方负责把结果写回接触流 |
| `LocalHeightField` | 半径 R 的 `(2R+1)²` 网格；硬质（镐/斧/基岩）与软质（锹）各自原始/三轮平滑高度场，只降不升、不填洞、硬软隔离；双线性 `getHeight`、中心差分 `getNormal`、最多三次固定点的轮球 `solveContact` | Spark `PhysicsLevel`、MC `BlockState/BlockTags/Blocks/BlockPos`、JME `Vector3f`、`TerrainSamples` | 类 public；`SurfaceType`、`smooth/setColumn/surfaceOf` 包私有 | 首批公共化；保留算法/字段行为 |
| `TerrainSamples`（`ToDoubleFunction<BlockPos>`） | 物理线程读取当前已发布碰撞快照；单区段缓存；完整方块返回共享 `HARD/SOFT` 高 1.0，非完整形状取 `shape.max(Y)` 局部顶高；`applyAsDouble(pos)=pos.y+height`，无表面为 NaN | Spark `PhysicsLevel/PhysicsChunkManager/PhysicsChunkSection`、MC `BlockState/VoxelShape/EmptyBlockGetter` | 类 public；`Surface/sample` 包私有 | 随高度场公共化；作为快照→高度场的版本相关适配环 |

**留 MM 不迁**：`TerrainGeometry`（`common/mech/part/TerrainGeometry.java`，复合形状缓存）、`SubPart` 的 `heightField/climbableBlocks` 与每 100 tick/跨格重建策略、`CollisionHandler` 对 `ManifoldPoints`/摩擦/破坏的改写与 `applyGroundContact/canLiftWheel`、`TrackMath`、履带控制/渲染。`ChassisHeightFieldTest/WheelHandoffTest/ClimbSlabContactTest` 依赖 MM handler/探针，也留 MM；`TrackWaterGameTest` 与地形无关，明确不迁。

### 7.2 1.20.1 可移植性核对

逐项对照 Spark-Core `1.20.1-forge` 源码/字节码与 MC 1.20.1 映射源码后，四个目标类**未发现 API 缺失型阻塞**：

- Spark：`PhysicsLevel.terrainManager`（`lateinit var`，Java 有 `getTerrainManager()`）可用；`PhysicsChunkManager.getSectionForBlockPos(BlockPos)`、`getBlockSnapshotAt(BlockPos)`、`getSectionForBlockPos` 的 CHM/volatile 读；`PhysicsChunkSection.getBlockSnapshot(BlockPos)`、`markRemoved/isRemoved`；`SectionSnapshot.BlockSnapshot.getState()`；`PhysicsLevel.terrainManager` 是物理线程可用入口。
- MC：`BlockState.is(TagKey/Block)`、`getCollisionShape`、`isCollisionShapeFullBlock`、`EmptyBlockGetter.INSTANCE`、`Direction.Axis.Y`、`VoxelShape.isEmpty/max/toAabbs`、`BlockTags.MINEABLE_WITH_PICKAXE/AXE/SHOVEL`、`Blocks.BEDROCK`、`BlockPos.PACKED_Y_LENGTH` 在 1.20.1 存在且名字一致。四个目标类没有 Java 18+ API，Java 17 可直接编译。
- 语义：`shape.max(Y)` 返回非完整方块碰撞形状的局部上界（方块单位，如雪层 8 层为 0.875、半砖 0.5），`applyAsDouble` 再加方块 Y；空形状在 `max` 前已返回 EMPTY。`SectionSnapshot.getRelativePos` 是夹取到 `[0,15]` 而非越界返回 null，缓存区段后不能拿任意邻格乱查。
- 版本行为抽查：1.20.1/1.21.1 的 `mineable/*` 标签仅在 1.21 新增方块/`grass→short_grass` 等重命名上有差异；矮草/蕨/枯灌木/甜浆果丛两版都无碰撞、不会成为高度场地表；雪层碰撞形状与高度一致。无法据此保证所有模组方块/1.21 新方块一致，仍需回归。
- **测试适配**：`ClimbRangeTest` 4、`ClimbWallTest` 6、`LocalHeightFieldTest` 1 均不启动 MC/registry（只 new `BlockPos/Direction/Vector3f` 或直接 `setColumn+smooth`），换包即可在 Spark-Core 纯 JUnit 跑。`TerrainSamplesGameTest` 需从 NeoForge 注解改为 Forge `net.minecraftforge.gametest.*`、holder 改为 `spark_core`、template 改用现行 `empty_platform`（当前只有该 5×3×5 模板，无 `part_foundation`），并改用当前核心的 `physics.terrainManager`/Level 扩展与 `scheduleChunkLoad` 签名；它仍是唯一覆盖真实 snapshot/标签/`markRemoved` 即时可见性的集成测试，建议保留。

### 7.3 推荐设计与 API 草案

**包与语言**：新建子包 `cn.solarmoon.spark_core.physics.terrain.climb`，四个类同包，首批用 Java 17 直接放 `src/main/java`（Java 调用无缝；保留原公式/字段顺序）。现有 `physics.terrain` 继续放区块/区段/快照等底层，不让攀爬规则和低层实现混在一起。Spark-Core 已依赖 MC/JME，首批保留 `BlockPos/Direction/Vector3f`，不为了“纯”引入一套坐标转换层；后续若需脱离 MC 的纯 JVM 核心，再抽 `TerrainColumnSampler`（以 `(x,y,z)` 取世界顶高）与独立的 MC 分类器。

| API（草案） | 说明 |
| --- | --- |
| `public record ClimbRange(float bottomY,float stepHeight)` + `public static int firstBlockY(float)` + `public void collect(int x,int z,ToDoubleFunction<BlockPos>,Set<BlockPos>)` | 与原算法一致；可加共享留量访问器避免 `ClimbWall` 重复写 0.1f，但先保持数值等价 |
| `public record ClimbWall(BlockPos,Vector3f,float,float,boolean)`；`public interface SideFace`；`public static ClimbWall find(...)` | `normal()` 返回可变 `Vector3f`，契约声明只读/调用方不要改；`topAt`/`SideFace` 同步回调，不保留传入坐标/向量。`sideFace` 接收不可变 `BlockPos` |
| `public final class LocalHeightField`；`public enum SurfaceType {HARD,SOFT,NONE}` | `LocalHeightField(int radius)`；`rebuild(PhysicsLevel,centerX,centerZ,baseY)`；`rebuild(TerrainSamples,...)`；`public float getHeight(float,float)`；`public Vector3f getNormal(float,float)`；`public ContactResult solveContact(Vector3f,float,Vector3f)`；`public static boolean isHeightFieldSurface(BlockState)`；`ContactResult` 公共 record。`setColumn/smooth/surfaceOf/sampleColumn` 可保持包私有（同包测试/适配可访问），或仅在确认外部需要时公开 |
| `public final class TerrainSamples implements ToDoubleFunction<BlockPos>`；构造 `TerrainSamples(PhysicsLevel)`；`public double applyAsDouble(BlockPos)`；`sample` 可包私有/公共化按需要 | 仅物理线程使用；一次扫描内实例可复用；作为 `ClimbRange/ClimbWall.topAt` 与 `LocalHeightField.rebuild` 数据源 |
| 可选后续 `TerrainColumnSampler` + `MinecraftSurfaceTypes` | 若要让 `LocalHeightField.rebuild` 在无 registry 下直测，可把采样抽成接口；首批不改算法与调用方时可不引入 |

**契约/行为策略**（边界修复仍需评审确认）：

- **平滑必须在首批保留并生效**：新路线不依赖三角形地形 mesh，不能退回原始方块碰撞。建议首批把平滑一并迁入并保留原数值——`LocalHeightField.smooth` 对硬/软两类各做 3 轮 3×3 邻域加权平滑（轴向权重 1、对角 0.5；只纳入等高或更低的非空邻居，不抬高、不填洞、硬软隔离），`getHeight` 再对平滑场做双线性插值，`getNormal/solveContact` 提供法线/接触。**“先兼容复制”指包含平滑、插值和接触公式原样迁入**；下面列出的边界外推、`radius<1`、NaN、重复 `smooth`、非收敛等问题才留待显式行为变更，不能在复制时静默修改。若公共首发就要修边界，也须单列测试与决策。
- **高度场必须真正被接触/驱动路径消费**：`LocalHeightField`/`TerrainSamples` 只产生高度、法线或侵入量，**不会自动改写 Bullet 对方块的接触**，也不是可渲染/可碰撞的地形 mesh。MM 依赖自己的 `CollisionHandler`（及 `SubPart` 重建策略）实际消费它；这些留在 MM，不在首批迁移范围。新 SBW 若不用旧本地地形 mesh，需明确消费方式：优先在 SBW 车轮/履带适配层用平滑高度场采样计算接地/悬挂/驱动（原型验证）；或另建通用接触修正辅助并把结果写回接触流。只复制四个类、轮子仍直接碰原始方块，则平滑不会生效。另注意当前 `surfaceOf` 只认镐/斧/基岩与锹标签的方块，作为通用可驾驶地面还需核对 SBW 的方块覆盖范围。
- `getHeight` 的边界：实现把索引夹到 `[0,size-2]` 但**不夹 `fx/fz`**，因此首末半格及整个网格外都是线性外推，可能返回有限但虚假/超出原采样的高度；原注释“边界裁剪/权重 [0,1]”与实现不符。半径 0 时 `size=1`，`x0=size-2=-1` 直接数组越界。建议公共构造契约至少要求 `radius>=1`，并决定边界语义（兼容外推 / clamp / 越界 `-INF`）。
- `smoothField` 会把 `rawField` 当乒乓缓冲覆盖；`smooth()` 重复调用不等价于重新对原始采样平滑，且以后若并行化会竞争。当前因每次 `rebuild` 先全格 `setColumn` 重置，生产路径结果正确。可保持为包内实现细节，后续改独立第三缓冲。
- `solveContact` 最多三次固定点、无残差/收敛判据；轮心与初始接触水平距离 ≤1 mm 时跳过迭代。返回 `contact.x,z` 是球面反推点、`y` 为高度场高度，`penetration = radius - (centerY-h)/normalY`；无效时为 `-Infinity`。现有 `LocalHeightFieldTest` 只测平滑/查询，未测真实轮半径的接触收敛，需要补合成坡/台阶/边界用例。
- 负/NaN 输入：`ClimbRange` 对 `NaN stepHeight/bottomY` 会让禁用检查失效或比较恒 false；`ClimbWall.find` 对 `NaN stepHeight/radius/maxPenetration/velocity` 无守卫；`getHeight` 对 NaN 等也无检查。公共 API 建议定义有限值/半径检查，测试 NaN/Inf；这是行为选择，纳入评审。
- `ClimbWall.find` 会接受“当前仍侵入但本步预测已分离”的候选（`predictedPenetration<0`，只因 `best==null` 入选）；现有测试未覆盖。多候选排序为预测侵入最大，再接近速度最大，完全平局取先遍历者（X 先于 Z、负向先于正向、边界/横向/Y 升序）。公共 Javadoc 应说明，并补 Z 轴/预测分离/排序测试。
- 线程与一致性：`LocalHeightField`、`TerrainSamples` 是**物理线程独占的可变对象**，不可跨线程共享；`TerrainSamples` 只缓存最近一个 16³ 区段，跨区段循环会失效重查，每次 miss 分配 `ChunkPos`。`getSectionForBlockPos` 无锁 CHM/volatile 读是安全的，但 `getBlockSnapshot` 检查-解引用存在极小竞态窗口；同一轮 `rebuild`/`find` 多次采样可能跨区段版本混读，不是事务快照。未激活/未构建/纯流体区段 `snapshotForCollision==null` 返回 EMPTY；`markRemoved` 对同一读取器即时生效，物理线程写非同步数组，仅适合物理线程受控调用。不要在公共层加锁到每格热路径。
- 性能：生产 `new LocalHeightField(3)` 为 7×7=49 列；每列最多查 7 层（由 `baseY+4` 到 `baseY-2`），`rebuild` 最多约 343 次 sample + 两场×3 轮平滑（最坏结构估算约 2,352 次邻居访问，未实测）。每零件每步重建的触发策略留 MM/SBW；公共层只提供 `rebuild`。重复 `new TerrainSamples`/每次 `findClimbWall` 新建向量是优化方向，不作为首批契约变化。

### 7.4 验收

- 复制四类源码到 `physics.terrain.climb`，Java 17 编译通过；迁移并跑通 `ClimbRangeTest` 4、`ClimbWallTest` 6、`LocalHeightFieldTest` 1；MM 原码/测试不动。
- 新增纯逻辑测试：半径/NaN 边界契约、`getHeight` 首末半格与网格外的实际行为、硬软交界返回 `-INF`、平滑不抬高/不填洞/重复调用语义、`solveContact` 平地/斜坡/台阶收敛与无效输入、`ClimbWall` Z 轴/预测分离/候选排序。
- 移植并跑通 Forge GameTest：真实半砖/石砖快照下高度、跨高空区段缓存切换、`markRemoved` 同一读取器即时可见、下一物理子步新读取器；再补软/硬混合、雪层/半砖非完整顶高、无碰撞植物/hoe-only 方块分类。验证 `empty_platform` 模板/高度和 hold ticks 是否足够。

## 8. 多体替代设计：常规刚体 + New6Dof

### 8.1 原则与分层

- **一个部件 = 一个普通 `PhysicsRigidBody`**。不复用 `MultiBodyCollider`/自定义 link；碰撞形状、质量、惯量、阻尼、重力、碰撞组/掩码按现有刚体 API 正常设。
- **拓扑 = 标准约束**。连接边用 `New6Dof`；gear 等额外关系可用 `GearJoint` 等标准辅助约束。公共层不写新动力学求解器，不改 Bullet native。
- **固定件能合并就合并**：纯配重/无碰撞刚性附件尽量并入主刚体质量/复合形状，而不是为“固定”付一个 6DOF 约束。需要独立碰撞体时才用固定关节。
- **公共层只做通用原语**：不出现 Vehicle/Turret/Track/Wheel/Engine/Stabilizer 等词；不提供 `weightedRow`、`response`、`captureTangent` 等旧求解器专属语义。

| 层 | 责任 | 不负责 |
| --- | --- | --- |
| L0 raw Minie（已有） | `PhysicsRigidBody`、`New6Dof`、`RotationMotor/TranslationMotor`、`PhysicsSpace.addJoint/removeJoint`、`GearJoint` 等 | 不直接暴露给日常业务拼装 |
| ~~L1 Spark-Core `physics.joint`~~（已撤回） | 原拟承担六轴限位/驱动/弹簧配置、局部 frame、约束生命周期、连接体碰撞排除管理、线程队列与错误回滚；经用户评估公共类型与状态过多，已从 Spark-Core 删除。SBW 直接用原生 `New6Dof`/`PhysicsWorld`；确有重复样板由 SBW 内自建 | 不在 Spark-Core 放关节封装，不实现高级约束行 |
| ~~L1b `JointAssembly`~~（取消） | 原拟登记成员刚体与关节、统一挂入/摘出；随公共关节层撤回一并取消 | 不在 Spark-Core 提供装配框架；SBW 自行管理刚体/关节顺序 |
| L2 SBW 适配层 | 从 `ArticulationSpec/WheelStationSpec/BarrelRecoilSpec/MassPlan` 生成刚体、局部 frame、驱动/弹簧；炮塔控制器、后坐受控力、防倾/悬挂残余、快照/表现映射、重置/重建 | 不把领域参数写进 Spark-Core |
| L3 SBW 领域算法 | 质量计划/几何/地形、传动/发动机、阻力/浮力/气动、稳像规划、接触/轮胎模型 | 不强行下沉公共层；`PhysicsSuspensionSolver/Row` 可留/重写于此 |

### 8.2 New6Dof 已核对语义（设计必须吸收）

| 主题 | 事实 | 对设计的影响 |
| --- | --- | --- |
| 默认与显式配置 | 双端/单端构造默认：旋转三轴 free（lower=1,upper=-1），平移三轴 locked（0,0）。`lower==upper` 锁；`lower>upper` 自由；`lower<upper` 限位 `[lower,upper]`。0..2=平移 X/Y/Z，3..5=旋转 X/Y/Z；角度弧度，位移米 | 封装必须**显式配置六个轴**，不能依赖默认；提供语义化 `Locked/Free/Limited`，隐藏 1/-1 哨兵 |
| 局部性与欧拉 | 约束轴是关节局部 frame；旋转角/限位按 `RotationOrder` 的欧拉分解，不是三个独立 body-local 角；非 XYZ 顺序/大角度/万向锁附近会耦合/奇异 | 用局部 pivot+basis 定义 frame；多轴机构优先每段一个主自由度串链，不把球铰/大角度双轴当独立角坐标 |
| raw motor | 旋转经 `getRotationMotor(i)`、平移经 `getTranslationMotor()`；需 `setMotorEnabled`；`TargetVelocity` + `MaxMotorForce`；默认旋转 force=6、平移 force=0；不自动启用 | 驱动 API 必须同时给 target 与 maxEffort；平移 motor 记得非零 effort；不要混用旧 `RotationalLimitMotor/TranslationalLimitMotor`（只服务旧 `SixDofJoint`） |
| raw servo | 需 `setMotorEnabled` **和** `setServoEnabled`；`ServoTarget` 与 `MaxMotorForce`；`TargetVelocity` 幅值作为朝目标的速度上限（须非零）；旋转目标规范到 `[-π,π)` | 位置伺服是速度层控制器，不是可配 PD；连续多圈/稳像/堵转需 SBW 外环，不把原生 servo 当旧稳像器等价物 |
| spring | `enableSpring(dof,true)`；`setStiffness`/`setDamping`/`setEquilibriumPoint`（可当前/指定值）；`limitIfNeeded` 会按等效质量限幅；`MotorParam.Damping` 文档写比例，但原生实际按阻尼系数使用且可大于 1；刚度/阻尼是系数（线性 N/m、N·s/m；转动对应 N·m/rad、N·m·s/rad），须静沉降实测确认 | 封装明确单位/是否限幅，默认按系数；提供 `SpringSpec(stiffness,damping,equilibrium)`；不承诺独立最大弹簧力、非对称阻尼或单侧预紧——这些留 SBW 外环 |
| 碰撞 | 构造 `New6Dof` 或 `addJoint` 都不会自动关闭相连碰撞；`Constraint.setCollisionBetweenLinkedBodies(false)` 调 `addToIgnoreList` 双向忽略；默认允许碰撞；removeJoint/destroy/world.destroy 都不恢复 ignore | 常规装配让所有部件同 owner、owner 组为零，由 `PhysicsWorld.needsCollision` 早退排除整组自碰撞，不使用 ignore；仅跨 owner/选择性排除例外才用 `setCollisionBetweenLinkedBodies(false)` 并管理 claim（§8.5） |
| 精度 | 刚体位置可 Dp，但 `New6Dof` 参数/计算读取只有 float；单端构造会用 float 保存/临时移动/恢复 body；`newInstance` 用 float 世界变换 | 只做双端局部 frame；禁止在大坐标用 float 世界坐标构造/相减。单端锚定/`newInstance` 不建议用于运行时；世界边界链稳定性需原型验证 |
| 运行时改 pivot | 本机 Libbulletjme glue 的 `setPivotInA/B` 存在两者都写 `frameB` 的缺陷（23.1.0 tag 亦同）；构造时正确给出局部 frame 无此调用 | 首版**不暴露**运行时改 pivot；要换锚点就重建关节 |
| 状态读取 | `getAngles()`（按 rotation order，每次触发 native calculateTransforms）、`getPivotOffset()`（B 相对 A 原点、A frame 基底）、`getAxis()`（物理空间）、`calculatedOriginA/B` 等；无公开 `m_currentLimitError`；各轴独立物理速度不如直接用刚体 ω/v | 常用单自由度输出封装为稳定的 `(q,qdot)`（由相对位姿/速度或实测符号计算）；六 Euler 角不保证独立物理坐标；读取多在物理线程且需缓存，不在渲染线程频繁 native 读取 |
| 质量/惯量 | `setMass()` 会按形状重算惯量；正→正可重算；`setInverseInertiaLocal` 可覆盖但后续 `setMass` 可能再变 | 建体时确定质量/惯量；不要把固定配重丢给空壳约束，尽量显式质量分配/偏移；改质量后核对惯量并重建关节需求 |

### 8.3 推荐公共 API 草案（已撤回，仅作 SBW 自建适配参考）

命名草案，包 `cn.solarmoon.spark_core.physics.joint`；不放在旧 fork 的 `physics.body.PhysicsJoints` 兼容位置，避免误以为要复刻旧 API。实现语言可用 Kotlin（Spark-Core 现有物理层 Kotlin），以下签名仅表达语义，类型可等价替换为 JME `Vector3f/Matrix3f` 的只读包装。

```kotlin
enum class JointAxis(val nativeIndex: Int) { LIN_X(0), LIN_Y(1), LIN_Z(2), ANG_X(3), ANG_Y(4), ANG_Z(5) }

sealed interface AxisLimits {
    data object Locked : AxisLimits
    data object Free : AxisLimits
    data class Limited(val lower: Double, val upper: Double) : AxisLimits
}

/** pivot/basis 都相对所属刚体本地物理帧（质心帧）；变换到世界用双精度刚体位姿。 */
data class JointFrame(val pivotLocal: Vector3f, val basisLocal: Matrix3f)

data class SpringSpec(val stiffness: Double, val damping: Double, val equilibrium: Double? = null /* null=构造时取当前相对坐标 */)

sealed interface DriveCommand {
    data class Velocity(val targetVelocity: Double, val maxEffort: Double) : DriveCommand
    data class Position(val target: Double, val maxEffort: Double, val maxServoVelocity: Double) : DriveCommand
    data object Off : DriveCommand
}

data class SixDofJointSpec(
    val bodyA: PhysicsRigidBody,
    val bodyB: PhysicsRigidBody,
    val frameA: JointFrame,
    val frameB: JointFrame,
    val rotationOrder: RotationOrder = RotationOrder.XYZ,
    val limits: Map<JointAxis, AxisLimits> = JointAxis.entries.associateWith { AxisLimits.Locked },
    val springs: Map<JointAxis, SpringSpec> = emptyMap(),
    // 仅例外使用：跨 owner 或选择性排除；常规同 owner/零 owner 组靠 PhysicsWorld.needsCollision，无需 ignore
    val suppressLinkedCollision: Boolean = false,
    val name: String = "",
)

/** 薄句柄：只托管一个原生 New6Dof，不是新求解器；create/configure/detach 只在物理线程执行。 */
class SixDofJoint internal constructor(/* native handle */) {
    val bodyA: PhysicsRigidBody
    val bodyB: PhysicsRigidBody
    val native: New6Dof                    // 仅高级读取/调参逃逸口，生命周期仍由本层管理
    fun configureLimits(axis: JointAxis, limits: AxisLimits)
    fun configureDrive(axis: JointAxis, command: DriveCommand)
    fun configureSpring(axis: JointAxis, spring: SpringSpec?) // null 关闭弹簧
    fun setEnabled(enabled: Boolean)
    fun wakeUp()
    fun isInWorld(): Boolean
    fun detach()                           // 幂等：摘空间约束/destroy；仅当本句柄创建了例外 ignore 才释放对应 claim
}
```

`JointAssembly`、预设类型化等不作为首版；等 SBW 出现两种以上运行时重复装配/分组/重建需求后再评估。若未来加入，也不参与动力学，不能改变“常规碰撞由 owner 过滤”的结论。

> **撤回注记（2026-12-22，最终）**：曾按本草案落地一个“极薄 `SixDofJoint`”，但最终仍需 `SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec/DriveCommand` 等一整套公共类型，并在内部引入自动唤醒缓存、取消补偿、过期清理与重试状态机、生命周期锁等机制（10 个生产文件、77 条测试）。用户评估后认为使用麻烦、封装过重，决定**整层撤回**：Spark-Core 不提供 `physics.joint` 或 `PhysicsLevel.submitCreateJoint`，相关源码/测试已删除，`PhysicsWorld/PhysicsLevel` 为其增加的联动也已恢复。SBW 直接用原生 `New6Dof`；若确有重复样板，只允许在 SBW 内部按实际需要做自己的薄适配。以下签名仅为历史设计参考，不是现有 API；原生 `New6Dof` 的直接用法与注意点见 §8.2/§8.5/§8.8。

配套纯工具（不依赖旧查询层）：`worldPointOf(body, localPoint)`、`localPointOf(body, worldPoint)`、`pointVelocity(body, localPoint) = v_com + ω × (R·localPoint)`（位置用 Dp 读，速度/ω 为 float 的原生值）；`applyLocalImpulse(body, worldImpulse, localPoint)`（换算相对质心偏移后调用 `applyImpulse`，原生 offset 相对质心）；成对力辅助仅在需要时加，并明确会唤醒刚体。第一版不把 `PhysicsSuspensionSolver`、轮式/履带/炮塔预设放进公共层；`wheelSuspension`、`setRollMotor` 等具体预设由 SBW 用自己的适配器实现。

**关键 API 语义**：

- `JointFrame` 必须明确是各刚体质心/本地物理帧下的 pivot+basis；如需从“世界锚点/轴”构造，由调用方用**双精度绝对位姿**先变换成局部量，再传 float 局部 frame；不要暴露 `newInstance(worldPivot: Vector3f)` 式入口作为大世界推荐路径。
- `SixDofJointSpec.limits` 默认全锁只是安全默认值，调用者可经 preset/custom 显式设定；preset 只是生成六轴表，不是另一套约束类型（Fixed/Prismatic/Revolute/Spherical 分别对应 §8.4 表）。
- 驱动/弹簧参数变更走物理线程队列；`DriveCommand.Off` 明确关闭 motor/servo，`SpringSpec=null` 关闭弹簧并清相关参数，避免残留旧目标。
- 原生句柄 `native` 只给读取/诊断和确需高级调参的场景；调用者自行绕过封装 add/remove/改 pivot 后果自负。`detach()` 后句柄作废，重复 detach 幂等。
- 第一版只做 L1 `SixDofJoint` 薄句柄 + 静态工厂/配置器，不先做 `JointAssembly`/多层框架。句柄只需覆盖原生 `New6Dof` 用起来最易错的共性：明确六轴与驱动配置、物理线程入口、正确的装配/拆除顺序，以及例外 ignore 的 claim/释放；常规装配自碰撞交给 owner 过滤，不在句柄里重复做逐关节 ignore。

### 8.4 六轴配置与机构映射

下表为推荐默认布局；都要求先明确六轴表，再按需加 spring/motor/servo。

| 目标机构 | 平移 X/Y/Z（DOF 0..2） | 旋转 X/Y/Z（DOF 3..5） | 说明 |
| --- | --- | --- | --- |
| Fixed | 全 Locked | 全 Locked | 能合并刚体优先合并；固定约束只用于必须独立碰撞/质量的场景 |
| Revolute（轴 a∈X/Y/Z） | 全 Locked | a：Free 或 Limited(lo,hi)；其余 Locked | 炮塔 yaw、炮管 pitch、转向节；限位用弧度；连续回转可达 ±π 之外时慎用限位/`getAngles` |
| Prismatic（轴 a） | a：Free/Limited(lo,hi)；其余 Locked | 全 Locked | 悬架沿局部轴、后坐沿炮管轴、起落架支柱；travel 单位米 |
| Spherical/球铰 | 三平移 Locked | 三旋转 Free（或自定义受限组合） | 旧 SBW 未用；New6Dof 欧拉限位不等同理想锥形球铰，不列首批承诺；复杂三轴用串链多个关节更可控 |
| Planar/自定义 | 两个平移 Free，一个 Locked | 法向轴 Free，其余 Locked | 由自定义六轴表表达，不一定要单独 preset |
| 轮转（实际滚动） | 若只需绕轴转，三平移 Locked（或按悬挂另设） | 轮轴轴 Free，其余 Locked；`DriveCommand.Velocity` motor | 仅当选择“物理轮转+原生摩擦”路线；旧多体轮子多为视觉旋转，不要混淆 |
| 悬挂+转向复合（现有原型式） | 沿悬挂轴 Limited(travelDown/Up)，另两 Locked | 轮转轴 Free；转向轴 Limited(±angle)；第三轴 Locked | 现有 SBW 常规刚体轮式原型用 `LIN_Y+ANG_X(motor)+ANG_Y(servo)`；单关节多轴转向适用于简单竖直轴/小角度，任意主销倾角/大角度建议拆成滑块+转向节串链 |
| 炮塔 yaw → 炮管 pitch → 后坐 | 独立炮塔/炮管 cradle/后坐体各建普通刚体；每段一个主自由度关节串链 | 安装倾角/偏置通过各段局部 frame 与质量/质心计划表达，不能靠改 Euler 顺序硬凑 | 后坐使用限位+预紧弹簧+阻尼；高级稳像/堵转/非对称阻尼需 SBW 外环/受控力 |
| `GearJoint` 传动 | 非 `New6Dof`；作为独立辅助约束登记/旁路管理 | — | 传动比耦合可用原生 `GearJoint`；公共装配可提供登记或由 SBW 自己 add/remove，不作为 6DOF 预设 |

**映射旧 `MultiBodyDefinition.Joint`**：旧定义实际只用 `FIXED/PRISMATIC/REVOLUTE`；按表映射即可得到树骨架，但旧 `MultiBodyInitialState` 的关节坐标 `q=0`/lower/upper 方向不能直接当作 New6Dof 相对位姿/限位符号，必须逐轴原型验证零位、正方向与弹簧平衡点。

### 8.5 生命周期、线程与碰撞策略

> **实现状态（2026-12-22 最终）**：`physics.joint` 公共层已撤回。本节描述的顺序与约束仍是 SBW **直接使用原生 `New6Dof`**（或在 SBW 内部自建薄适配）时必须遵守的规则；文中“本层/装配层/公共 API/句柄”等历史措辞按 SBW 自己的调用代码理解。Spark-Core 不提供公共关节句柄、claim 登记表、线程门面或自动回滚。

**创建/连接顺序（物理线程）**：
1. 创建刚体并设置全部质量/惯量/形状/组/掩码/阻尼/重力；设置一致的初始世界位姿（整组一起置位，使用 Dp 接口；不要把父体瞬移而子体留在旧处）。
2. 先把所有刚体加入 `PhysicsWorld`（`addCollisionObject`，触发快照登记/事件）。`PhysicsSpace.addJoint` 在某端刚体不在空间时只 WARNING 仍加入，不能依赖它替你排序。
3. 计算/校验局部 frames；用 `new New6Dof(bodyA,bodyB,pivotA,pivotB,rotA,rotB,order)` 创建，配置六轴、motor/servo/spring；常规装配由 owner 过滤负责自碰撞，例外才配置 ignore，再 `world.addJoint(joint)`。
4. 首次步进前确认整组处于预期初态；若创建/配置中途失败，回滚已加的关节与刚体，不留半装配。

**关闭顺序**：
1. `world.removeJoint(joint)`（原生 removeConstraint；不调用 destroy、不恢复 ignore）。
2. `joint.destroy()` / 释放本层句柄（只清 body Java joint 列表；必须在 removeJoint 之后，不能单独当移除空间的替代）。
3. 若本例使用了例外 ignore，才释放本层管理的碰撞排除引用（该 pair 无本层其它 claim 时移除；见下）；走 owner 过滤的常规装配没有这一步。
4. 再把 body 从 `PhysicsWorld` 移除/走 `detachBody`。不要带着 joint 直接 `removeCollisionObject`/`detachBody`。
5. `PhysicsWorld.destroy`/`PhysicsLevel.stopRuntime` 会销毁整空间但不会 destroy joints 或恢复 ignore；装配层关闭/重建时必须主动清自己持有的状态。

**物理线程与任务**：
- `PhysicsLevel.submitImmediateTask` 只是入队；默认多线程模式在物理线程的 `prePhysicsTick/physicsTick` 内 `processTasks` 时执行，不调用 `requestStep`/不步进就不会执行；单线程模式在主线程同步执行。名字里的 “Immediate” 不代表调用线程立即执行。`SparkLevel`/`Level` 上的同名任务属于主线程办公室，别与物理线程队列混用。
- 建议公共 API 的异步入口内部固定提交到 `PhysicsLevel`（并可用 `submitImmediateTaskFuture` 返回 `CompletableFuture` 观察失败/取消）；裸句柄同步方法标物理线程调用并做线程断言。主线程/客户端不得直接调 native motor/force/joint 修改。
- `PhysicsLevel.restart()` 会在下次 `requestStep` 停掉旧 world、销毁并新建 `PhysicsWorld`；**不会自动重挂刚体或重建 joints**，旧 `host.allPhysicsBodies` 仍可能留着旧对象。所有装配句柄必须绑定一个 world 实例/世代；重启后视为失效，由 SBW 用纯值 `Spec` 重建（或未来公共层提供 `onWorldRebuilt` 恢复钩子）。本轮不实现自动恢复。
- 任务提交在 level 关闭后会被取消/拒绝；关闭路径要先于 office 关闭或在物理线程直接清理，不能假设 `submitImmediateTask` 总能成功。`submitImmediateTask` 失败只记日志，需要可靠关闭/观测用 future/同步直调。

**碰撞过滤策略（2026-12-22 确认：优先 owner 过滤）**：
- **常规装配默认靠同 owner 早退，不调用 ignore**：一个载具的所有部件共用同一个 `PhysicsHost` owner，`collideWithOwnerGroups=NONE(0)`。`CollisionSpace.needsCollision` 在 broadphase 对 AABB、碰撞组/掩码检查后调用；`PhysicsWorld.needsCollision` 对“同非空 owner 且 `(A.collideWithOwnerGroups & B.collideWithOwnerGroups)==0`”返回 false，并可在返回前触发 `NeedsCollisionEvent`。结果是同 owner 的所有刚体对（相邻和非相邻）都不产生接触，完全不依赖 native 的 linked-body ignore 状态，也无需在拆关节时恢复。
- **它排除的是整组同 owner 对，不是只排相邻对**：这对“整辆载具关闭自碰撞”的简化路线正合适。若同装配的非相邻件需要碰撞、只希望个别关节对不碰，owner 早退无法只放行部分对；此时才需要拆分 owner / 设计组掩码，或只对指定 pair 使用 ignore。
- **ignore 仅作例外**：相连刚体属于不同 owner、或两端 `owner==null`，或前一条的选择性排除场景。原生 `New6Dof` 不自动关相连碰撞；这时在 `addJoint` 前用 `setCollisionBetweenLinkedBodies(false)`（内部即 `addToIgnoreList`）。ignore 没有引用计数；同一对刚体可能有多根 joint、或已有外部 ignore，因此例外路径才需要按 `(unordered bodyA,bodyB)` 记录 claimCount/原状态，拆到最后一个 claim 才撤销本层加的 ignore，不能顺手 `clearIgnoreList()`。
- **前置条件与验证点**：部件加入/步进前设置稳定且非空的 owner；不要把 `collideWithOwnerGroups` 误设非零，否则 owner 过滤可能放行；确认 `NeedsCollisionEvent` 监听器不会把已判 false 的同 owner 对改回 true；原型里核对 `isOverlapFilterEnabled()` 开启。`WorldSnapshot.needsCollision` 恒 false 只是不处理快照碰撞，与运行时过滤无关。
- 现有 `CollisionGroups` 没有旧 fork 的 `CHASSIS/WHEEL/TRACK_LINK/DRIVABLE` 常量；本路线不要求恢复旧名，SBW 可自行定义碰撞层或由公共层后续提供通用位分配。不要为了“兼容”直接把旧常量塞进核心语义。

**精度/休眠/质量注意**：
- 关节 pivot/basis 用局部 float 小量，刚体绝对位置用 Dp 读写；避免 `newInstance`/单端 float 世界锚点。世界边界大坐标下关节稳定、单端量化误差需原型回归；不要宣称标准 New6Dof 继承了刚体的全双精度。
- 每步用 `applyForce/applyImpulse/...` 会唤醒刚体；原生 spring 静置不依赖每步外力，更适合长期静置支撑。外部力控制器要控制唤醒条件/睡眠阈值，显式 wake 整组后施加冲量；否则要么永远不睡，要么漏唤醒。
- 质量/质心/惯量计划要闭合：旧多体用 `FIXED` 尾配重/配平 link 表达的质心偏移，在新方案应转成主刚体的质量分布/复合形状质心或合理分段质量，不可直接丢掉；`setMass` 会重算惯量，需在建体阶段定稿。

### 8.6 SBW 侧改造重点与不需公共化的内容

- **表面/表现协议尽量不变**：现有服务端输出 `RigidState + VehiclePhysicsRenderState`（含炮塔/后坐视觉、轮/履带状态）；常规刚体后端应继续产出同结构，车辆 JSON 配置字段（`ArticulationEnabled/MassFraction/ServoForce`、`Suspension*`、`BarrelRecoil` 等）继续读取。旧实现的原生多体树没有出现在网络同步包里；存档是否依赖原生树仍需实测，迁移要做存读档/重连回归。
- **删除而非迁移**：`PhysicsVehicle` 是空 marker；新核心不需要。`TrackRunRuntime` 旧运行路径 SBW 已不用，不造替代。孤立旧履带 link/plate 装配（`TrackedArticulationLayout`、`TrackedJointFactory`、`TrackedClosedBeltDrive` 等无生产调用者部分）在 SBW 重写时清掉或降为可选，不把它们变成公共层需求。
- **SBW 保留的领域数学**：质量计划、传动/发动机、阻力/浮力/气动、悬挂/稳定器规划、接触数学等继续在 SBW；`PhysicsSuspensionSolver/PhysicsSuspensionRow/SuspensionRowSpec/State` 是纯标量/弹簧数学，不是多体运行时，可在 SBW 保留/重写，不必放 Spark-Core。`TrackRunSpec` 仅校验引用，按新模型调整/移除。
- **高级行为路线（2026-12-22 已定：全部可降级/简化，游戏性优先）**：
  - 炮塔/炮管/后坐：采用 `hull→turret→cradle→recoil` 每段单自由度 `New6Dof` + 原生 servo/spring/motor；不再以复刻旧有限力矩 PD、限速/限加速、堵转检测、非对称阻尼或后坐特殊限位为目标。需保留伺服前馈稳定的游戏性效果，优先参考/移植 MM 已有前馈实现（§11.3），不要求复刻旧 SBW 物理稳像器。
  - 轮式/起落架：直接采用更简单的标准路线——悬挂 prismatic + 转向 revolute + 物理轮转 motor + 原生摩擦/接触/外环驱动；起落架用 prismatic + 原生 spring/motor。不再为了旧手感重写自研点行轮胎控制器；不要在同一刚体上叠加两套轮胎力模型导致双重计数。
  - 履带：简化为独立轮体/悬挂 + 原生接触 + 普通力/力矩/冲量或几何动画履带；不再要求主动张力、跨轮峰支撑、共享摩擦预算或非对称回弹的保真实现。保留几何包络/布局与视觉节链的已有成果，先保证接地和可驾驶。
  - 降级不等于跳过稳定性验收：每项仍须在目标场景中验证接地、驱动、转向、制动、限位和清理正常，无明显抖动或穿模。
- **实施顺序（由简到繁）**：船体/固定炮台/机身根刚体（纯力/力矩）→ 炮塔/炮管/后坐链 + 前馈稳定原型 → 单轮/单起落架 → 轮式整车 → 履带车。旧 jar 仅作应急回退/问题定位，不再作为行为等价目标；每阶段以可用性底线、测试/GameTest 和实机清单验收。

### 8.7 既有测量证据与限制

`docs/vehicle-physics-measurement.md`（2026-11-30，1.21 时期、DpMt 2 solver、合成夹具、每个夹具 600 样本中位数 p50）要点：

| 夹具（32 车，p50） | 普通刚体 + New6Dof（2 solvers，完整合成基线） | MultiBody（1 solver，matched 简化树） | 备注 |
| --- | ---: | ---: | --- |
| AE86 合成基线（9 刚体/车） | 0.449 ms/步 | 0.389 ms/步 | 普通刚体耗时比 MultiBody 高约 15%；两者轮转/齿轮/接触流不同，不完全可比 |
| M1A2 合成基线（33 刚体/车，含弹簧/齿轮耦合） | 1.950 ms/步 | 3.070 ms/步 | 普通刚体耗时比 MultiBody 低约 36%；但 MultiBody 列来自省略弹簧/齿轮/控制的简化树夹具，不是同一套基线，不能当作同工况 A/B |

- 这些数字来自 1.21 时期、600 样本/轮×3 轮取中位的合成夹具；普通刚体列保留弹簧/齿轮（M1A2），MultiBody 列来自 matched 简化树（省略弹簧、齿轮、控制），因此两张表只作量级/路线可行性参考。**不能得出“普通刚体一定更快”或“MultiBody 一定慢”的结论**；只能说明标准刚体+New6Dof 在 32 辆重载合成夹具下仍具可用性能量级，且路线不依赖定制 native。
- 这些数字不是当前 1.20.1 分支实测；`VehicleCountMeasurementTest`/`MultiBodyVehicleMeasurementTest` 的 `physicsMeasurementTest` sourceSet/task 在当前 build 未配置，需重新接入并适配 native 后才能重复。后续性能验证应在真实 SBW 场景（地形接触、悬挂、履带、炮塔控制、多客户端）做基线。

### 8.8 原生 New6Dof 验证矩阵与临时探针观察（公共关节层已撤回）

纯 JUnit 可直接用 `com.jme3.bullet.PhysicsSpace` + `PhysicsRigidBody` + `New6Dof` 做单线程小场景（`dt=0.01` 对齐运行时、`setEnableSleep(false)`，`try/finally` 内 removeJoint→destroy→space.destroy）；`TestNativeExtension` 已自动加载 native，不要重复 `System.load` 或硬编码版本断言。涉及 `PhysicsWorld`/owner/快照的用真实 Forge GameTest 或轻量环境。

| 组 | 最小用例 | 预期/观测 |
| --- | --- | --- |
| 限位 | 六轴逐一 Locked/Free/Limited；默认参数对照；非 XYZ order | 只有目标轴运动；限位停在边界；记录 `getAngles/getPivotOffset` 与 rotationOrder 影响 |
| 机构 | Fixed；Prismatic；Revolute（含非零初角/限位）；串链 hull→turret→cradle→recoil；单端远坐标对照 | 自由度/符号/零位符合设计；串链无穿模；记录单端/newInstance 的大坐标误差（可能只允许双端） |
| 驱动 | 旋转/平移 motor（max force 0 vs 正常、free/limited）；servo（未开 motor、TargetVelocity=0、达到目标、±π/多圈、限位外目标）；spring（静沉降、回弹、衰减、equilibrium 各重载、limitIfNeeded true/false） | 速度/角度/位移方向与目标一致；实测 spring stiffness/damping 单位与稳定域；禁止把 Javadoc “ratio” 当事实 |
| 碰撞 | 同 owner + 零 owner 组：相邻对与链 A-B-C 的 A-C 均由 `needsCollision` 排除；同 owner 但共享一个非零位时会被放行；不同 owner/owner=null 的相连体默认仍碰，例外 `setCollisionBetweenLinkedBodies(false)` 才排除；同 pair 两 joint/外部已 ignore 的例外引用计数；`clearIgnoreList` 影响 | 用 manifold/相对穿透速度验证；`ignores/isCollisionBetweenLinkedBodies` 查询；`NeedsCollisionEvent` 覆盖顺序；raw `PhysicsSpace` 无 owner 过滤，须用真实 `PhysicsWorld`/GameTest 测 owner 路径 |
| 生命周期 | add body 前/后 joint；重复 add/remove；拆 joint→destroy；带 joint 直接移除 body（记录后果，作为禁止依据）；`setEnabled`；世界销毁/重建后旧句柄 | 管理器幂等、可回滚、无悬挂约束/残留 ignore；旧句柄重启后失效并由新 world 重建 |
| 休眠/精度/性能 | 每步外力 vs 原生 spring 的睡眠；Dp 绝对位姿+局部 float frame 在大坐标（如 3e7）的漂移；不同质量/约束数扫描 | 静置能睡/受控不误睡；记录误差量级；Spring2 稳定边界与每约束行数成本；作为 SBW 调参依据 |

**临时探针观察（2026-12-22；随 `physics.joint` 撤回，测试与封装未保留，以下仅作 SBW 直接用原生 `New6Dof` 的注意点，不是仓库验收测试）**：

- 六轴默认：原生双端构造默认旋转三轴自由、平移三轴锁定；填值用 `MotorParam.LowerLimit/UpperLimit` 等语义，`lower==upper` 锁、`lower>upper` 自由（`(+1,-1)` 哨兵）、`lower<upper` 限位；封装层已撤回，SBW 直接写原生参数时应显式配置全部需要轴，不依赖默认。
- 限位/符号：临时探针观察到平移 `Limited` 在高速/大冲量下是逐步减速的软限位；旋转限位直接停边界；默认 XYZ 顺序小角度下 `getAngles()` 分量方向与物理角速度相反；原生平移 `TargetVelocity` 正→沿轴负方向，旋转 `TargetVelocity` 正→`getAngles()` 分量增大。
- 驱动/弹簧：原生 motor、servo 需显式开对应标志（位置伺服电机+伺服同开），`TargetVelocity` 对伺服是带符号速度上限；`stiffness/damping` 是系数而非阻尼比，`limitIfNeeded=false` 时过大刚度可发散；参数变更不自动唤醒休眠刚体，需 SBW 自己决定何时 `activate(true)`。
- 生命周期/碰撞：先加入刚体再加关节，先 `removeJoint` 再 `destroy` 再移除刚体；原生 `removeJoint/destroy/world.destroy` 不清 ignore；常规自碰撞用同 owner 零组 `needsCollision` 早退，例外才按需手工 `setCollisionBetweenLinkedBodies(false)` 并自行管理恢复。具体原生探针数值与逐项结论不再随 Spark-Core 测试保留。
- 尚待 SBW 原型验证：真实 Forge 多线程 `close()/restart()` 与直接 `world.destroy()` 时序、`NeedsCollisionEvent` 监听器覆盖、大坐标（如 3e7）精度/漂移、长期休眠阈值/性能、以及 SBW 实车接地/驾驶/前馈稳定效果。

## 9. 实施阶段与验收（2026-12-22 更新）

| 阶段 | 工作 | 交付/验收 | 约束 |
| --- | --- | --- | --- |
| Phase 0（已完成） | 记录产品取舍；确认首批范围、地形边界策略等工程默认 | 2026-12-22 已记录产品取舍、owner 碰撞过滤、爬坡辅助照搬（§0.1/§11）；用户确认几何/履带布局/地形/关节一并开工、地形边界先照搬现状并锁定，随后决定关节不设 Spark-Core 公共封装（§11.4/§0.2） | 已完成 |
| Phase 1（已完成，见 §0.2） | MM→Spark-Core 复制 `Vec2/Circle2D/ConvexHull2D/BeltPath2D/OrderedBeltSolver` 到 `physics.geometry`；Java 17 机械替换；迁 `BeltPath2DTest` 34 用例 | 实际：65 JUnit 全绿（原 34+新增 31）；无 MC/JME/JOML import；算法与 MM 零差异；MM 源码/测试未动 | 不改算法/包内访问结构/不自动回退凸包 |
| Phase 2（已完成，见 §0.2） | 抽 `BeltLinkLayout`（外层布局）、`BeltLinkPhase` 与纯函数 `BeltSagDynamics.blendFactor`；拆 `TrackBeltLayoutTest` | 实际：40 JUnit 全绿（含固定/随机输入新旧逐位对拍与构造校验）；`InterpolatedFrame`/渲染常量留 MM；MM 未委托/未删副本 | 渲染插值、`R−t` 厚度/渲染常量未进核心 |
| Phase 3（已完成，见 §0.2） | 复制 `ClimbRange/ClimbWall/LocalHeightField/TerrainSamples` 到 `physics.terrain.climb`；公共化必要 API；迁 4+6+1 JUnit；适配 Forge GameTest | 实际：56 JUnit 全绿（迁移 11+新增 45）；3 条新 GameTest 与 12 条基线共 15/15 通过；算法语义未改、边界现状已锁定；MM 原码保留 | 边界缺陷未修，后续改动另议；SBW 消费路径未接 |
| Phase 4（已撤回，2026-12-22） | 曾尝试在 Spark-Core 建 `physics.joint`（`SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec/DriveCommand/SixDofJoint` + 线程/生命周期/claim/锁逻辑） | 用户评估公共类型多、用法麻烦、内部过重，决定改用原生 `New6Dof`；已删除该包及 77 条测试，并恢复 `PhysicsWorld/PhysicsLevel` 的原改动；SBW 直接用原生 `New6Dof`，需要时在 SBW 内自建薄适配 | Spark-Core 不提供关节封装/`JointAssembly`/旧 API 兼容；常规自碰撞由 owner 过滤，其他注意点见 §8.5/§8.8 |
| Phase 5（已取消） | 原拟在公共关节层上按需做 `JointAssembly`/preset；随 Phase 4 撤回不再开展 | 无公共交付；装配/生命周期由 SBW 自己按实际需要管理 | 不在 Spark-Core 建多层装配框架 |
| Phase 6（SBW 由简到繁重写） | 先纯力子系统/固定炮台/船/机身 → 炮塔+后坐链 + 前馈稳定原型 → 单轮/起落架 → 轮式 → 履带；逐块替换旧 `PhysicsJoints`/旧 API；旧 jar 只作临时回退 | 每阶段 SBW 编译、稳定接地/可驾驶/无明显抖动穿模验收、必要测试/GameTest/实机清单；最终删除旧 jar、清理孤立旧原型与 `TrackRunSpec` 编译依赖 | 高级物理全部可降级；保留伺服前馈稳定的游戏性效果（参考/移植 MM）；不复刻旧 API；不同时叠两套轮胎模型；不改存档协议名 |
| Phase 7（多版本同步/收尾） | 将提取层与测试同步到 `1.21.1-neoforge` 分支；MM 升级依赖后让 `TrackBeltLayout` 等委托/删除本地副本；性能基线回归 | 两分支相同公共 API/测试；MM/SBW 均通过；旧 fork 依赖移除 | 本轮/近期不执行；必须先稳定公共 API，避免两份长期漂移 |

**本轮验证（2026-12-22，JDK 17 + Gradle 8.14.4，实际运行，汇总见 §0.2）**：砍掉 `physics.joint` 后全量 `test --rerun-tasks` = 208 tests，207 通过，1 失败仅为既有 `DoublePrecisionNativeTest` 的 native 自报版本（23.1.2 vs 声明 23.1.0；改动前基线 47 用例中的同一失败）；保留公共层新增 161 条 JUnit 全过；全量 `runGameTestServer --rerun-tasks` = 15/15（原 12 + 新 3）。新增测试没有依赖“已知失败”掩盖新失败；SBW 仍未接入新公共 API，故其编译不在本轮通过范围。

## 10. 风险、已确认决定、待确认工程默认与原型清单

### 10.1 主要风险（按优先级）

| 优先级 | 风险 | 依据/应对 |
| --- | --- | --- |
| P0 | **平滑高度场不等于自动获得平滑接地**：新路线没有现成地形 mesh；MM 四类只计算高度/接触数据，不自动改变 Bullet 对方块的碰撞；若 SBW 不使用旧本地地形 mesh 又不接消费路径，轮/履带仍会顶方块台阶或抖动 | §7.3；保留平滑与插值算法；在 SBW 单轮/履带原型中明确由谁消费（优先适配层力控制/接触采样），验证接地、驱动、跨台阶/半砖；不把 MM `CollisionHandler` 整包下沉，也不能只复制四类就宣称地面已平滑 |
| P0 | **旧高级耦合行无法用标准 New6Dof 等价替代**：履带张力/跨轮峰支撑/共享摩擦预算、轮胎点行、防倾/非对称阻尼、炮塔稳像/堵转等是旧定制求解器能力，不是铰链封装缺失 | 用户已于 2026-12-22 接受全部降级/简化（§11）；风险转为“简化后能否满足接地稳定、可驾驶、无明显抖动/穿模”，并确保伺服前馈稳定这一游戏性项不丢。首批公共层仍不承接高级行，也不为降级项恢复旧求解器 |
| P0 | **不要为公共复用而过度封装**：关节公共层 `physics.joint` 因公共类型多、使用麻烦、内部状态机/锁偏重已被用户决定撤回 | 2026-12-22 最终决定：SBW 直接用原生 `New6Dof`，确有重复样板在 SBW 内部自封装；Spark-Core 只保留 geometry/belt/terrain，不复活 Spec/Frame/AxisLimits 等公共层；出现真实跨模组复用再评估 |
| P0 | **New6Dof 原生动力学只有临时探针观察，未保留为仓库测试**：spring 系数单位/稳定域、motor/servo 符号/多圈/限位/睡眠等已知易错点需 SBW 自己验证 | §8.8 临时探针观察可作注意点，SBW 接入时须在自己的测试/实机场景重验；把 `setPivotInA/B` 缺陷列为禁止运行时改锚点；不把旧代码参数直接当标定值 |
| P1 | **双精度与实际大世界误差**：刚体 Dp 但关节参数 float；单端构造/`newInstance`/世界坐标浮点中转可能量化 | 只做双端局部 frame；大坐标探针验证；SBW 避免 `getPhysicsLocation` float 进行装配定位 |
| P1 | **生命周期/碰撞清理易留悬挂约束**：addJoint 顺序仅警告；remove/destroy 不清 ignore；重启不重挂；错误关闭可能让后续连接失效；同 owner 过滤若被 `collideWithOwnerGroups`/事件误放行也会自碰 | §8.5 正确顺序/回滚/幂等；常规装配用同 owner 零组过滤免 ignore；例外 ignore 由 SBW 自己管理并恢复；SBW 自管 world 世代与重建；在其接入测试中覆盖错误路径与 owner 过滤 |
| P1 | **地形辅助的现有边界缺陷/非线程安全/非事务快照**：`getHeight` 外推、半径 0、NaN、`smooth` 覆盖 raw、`solveContact` 无收敛、采样可能跨版本 | §7.3；公共契约明确；先兼容测试后决定修复；物理线程独占；不要在热点加锁；GameTest 覆盖真实快照 |
| P1 | **初级测试与基准缺口**：公共关节层撤回后无新增关节测试；`physicsMeasurementTest` 未配置；真实 SBW 地形/轮履带/多客户端性能未测 | SBW 直接使用原生 `New6Dof` 时自行补必要测试；重接测量夹具；SBW 实机验证；不要以合成 ms 数承诺游戏帧率 |
| P2 | **副本漂移**：MM 1.21.1 与 Spark-Core 1.20.1 双份源码/工具链（Java21 vs 17） | 同源提交说明+共享测试；稳定后同步 1.21 分支并让 MM 委托/删除副本；不要现在删 MM |
| P2 | **命名/API 细节**：`Vec2` 与 MC `Vec2` 同名；`BeltPath2D` 名称偏履带但与 `physics.geometry` 通用几何同包；record 暴露可变 JME `Vector3f` | `Vec2` 经 2026-12-22 复核**保留**（double/完整 2D 运算/不可变 record 值语义；MC 1.20.1 `Vec2` 是 float 且阈值/运算/值语义不同，替换等于重写算法，§6.3）；不因同名改名，调用方显式导入 `physics.geometry.Vec2`，SBW 适配层按需转换；公共包名评审；JME `Vector3f` 返回副本或文档约定只读 |
| P2 | **测试/环境既有问题**：native 期望 23.1.0 vs 自报 23.1.2 仍使全量 test 46/47；SBW wrapper 镜像损坏独立存在 | 新测试不复制版本断言；报告新增失败与既有失败分开；修复环境另行处理 |

### 10.2 已确认决定（2026-12-22）

| 事项 | 用户决定 | 对计划的约束 |
| --- | --- | --- |
| 旧高级物理特化 | **全部可降级/简化**；游戏性优先于真实性 | 不再要求保真实现履带耦合约束、点行轮胎、炮塔特殊稳像/堵转/阻尼、起落架渐进阻尼等；采用标准刚体 + `New6Dof` + 原生接触/摩擦/弹簧/伺服/电机即可，手感变化甚至提升可接受 |
| 伺服前馈稳定 | **需保留的游戏性项**；MM 已有实现 | 不要求复刻旧 SBW 物理稳像，但简化后仍需保留可用的前馈稳定效果；优先参考/移植 MM 的工程化实现（§11.3），适配 SBW 轴系/限位/步长后实机验证；不放入 Spark-Core 公共层 |
| 验收标准 | **接地稳定、可驾驶、无明显抖动或穿模** | 放弃旧手感/旧数值/旧性能等价要求；不设量化帧耗门槛；以真实载具场景、必要测试/GameTest 和实机结果验收 |
| 旧 API | **接受不复刻** | 不建 `PhysicsJoints`/`TrackRun*`/`MultiBodyAttachment` 等兼容层；SBW 调用点按新公共层重写 |
| 装配内碰撞过滤 | **优先同 owner 的 `needsCollision` 早退**；`ignore` 仅作例外 | 常规装配共用同一 `PhysicsHost` owner + `collideWithOwnerGroups=0`，不默认调用 `setCollisionBetweenLinkedBodies(false)`，不维护 pair 引用计数；仅跨 owner/需选择性排除时用 ignore claim |
| 关节公共层 | **不设 Spark-Core 公共封装（2026-12-22 最终）** | 先试作极薄的 `SixDofJoint` 后，用户评估 `SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec` 等公共类型多、用起来麻烦且内部偏重，决定撤回该包；SBW 直接用原生 `New6Dof`，确有需要由 SBW 自己封装；不提供 `JointAssembly`/预置类型化 |
| `geometry.Vec2` | **保留独立双精度值类型，不替换为 MC `Vec2`**（2026-12-22 复核） | 普通 JUnit 可加载 MC 轻量类，单测加载限制不是保留理由；履带几何依赖 double `1e-9`/`1e-12` 容差、完整 2D 运算与不可变 record 值语义，而 MC 1.20.1 `Vec2` 为 float、运算不全、`normalized()` 零点 `1e-4F`、无值语义 `equals/hashCode`；替换等于 float 重写并偏离 MM 基线。保留作数值层，Javadoc 更正论证，适配层按需转换 |
| 地形攀爬辅助 | **照搬 MM** | `ClimbRange/ClimbWall/LocalHeightField/TerrainSamples` 按 MM 原实现/公式/测试迁入，包含平滑；只做 Java17/1.20.1/包/GTest 适配，不重新设计算法。高度场消费路径仍按 §7.3 在 SBW 原型确认 |

### 10.3 工程默认：已拍板与剩余待定（2026-12-22 更新）

**已拍板（见 §0.2/§11.4）：**

1. **首批范围**：`physics.geometry`、`physics.belt`、`physics.terrain.climb` 三包已落地；用户确认履带布局/相位（Phase 2）与几何、地形、关节一并开工，关节随后被评估为过重并撤回，最终 SBW 直接用原生 `New6Dof`。
2. **地形行为兼容策略**：用户选择先照搬 MM 现状并锁定，不在公共首发修改；`getHeight` 外推、`radius<1`、NaN/重复 `smooth` 等现状见 §0.2 与源码 Javadoc。修复须另立变更并做 SBW/MM 对照。
3. **来源/许可**：用户确认仓库拥有者/合作者允许 MM 代码放入 Spark-Core；保留来源提交与维护约定。

**仍待定：**

4. **多版本同步时点**：何时把提取层/测试前移到 `1.21.1-neoforge` 并让 MM 消费？推荐先让 1.20.1 公共层与 SBW 稳定，再同步；MM 暂留副本不删。
5. **地形平滑消费路径（技术待定）**：确认仍按 §7.3 在 SBW 单轮/履带原型中选型——优先由适配层用平滑高度场算接地/驱动，或做通用接触修正辅助；不改变“平滑必须保留并生效”的要求。
6. **SBW 自己的关节适配边界**：直接用原生 `New6Dof` 后，哪些重复样板（如有）需要在 SBW 内部自封装、生命周期/线程/大坐标如何验证，由 SBW 接入原型决定；不回到 Spark-Core 公共层。

### 10.4 最小原型/验证顺序（建议开工后第一件事）

1. **纯几何**：Spark-Core Java17 复制后跑 34 个迁移测试；几乎无未知。
2. **原生 New6Dof 使用注意点**：原临时探针观察见 §8.8；SBW 直接用原生 `New6Dof` 时在自己的测试里重验限位/驱动/弹簧/生命周期/远坐标等关键行为，不在 Spark-Core 建公共关节封装。
3. **地形四类**：纯 JUnit + Forge GameTest 真实快照；先锁定现状，再讨论边界修复。
4. **SBW 切片原型**：从最简固定炮台/船体/机身根刚体直接用原生 `New6Dof` 与公共 geometry/belt/terrain 验证；随后炮塔+后坐串链 + 前馈稳定（参考 MM 实现）；再单起落架/轮式；最后履带。每阶段按“接地稳定、可驾驶、无明显抖动或穿模”和必要回归测试验收，不以复刻旧手感为目标。

**执行状态（2026-12-22）**：1、3 已落地并验证，2 的临时探针观察见 §8.8（未保留为仓库测试）；4 的 SBW 切片、地形平滑消费路径与前馈稳定接入尚未开始。

## 11. 用户决策记录（2026-12-22）

> 状态：已确认；Phase 0–3 公共层已实施并验证（§0.2/§9），关节公共层已撤回，SBW 接入等仍见 §10.3。

### 11.1 用户原话要点

- “全都可降级。删库跑路的人过于追求真实性而忽视了游戏性。”
- “前馈稳定器涉及游戏性，但是 MM 已经有了。”
- “接地稳定可驾驶，无明显抖动穿模即可。降级后说不定驾驶手感其实能提升，简化了一些复杂度。”
- “接受不复刻旧的 API。”

### 11.2 决策含义

- **D1 真实性让位于游戏性**：旧 fork 为拟真而引入的定制多体约束/接触/轮胎/阻尼/稳像特化不再作为迁移目标；能简化就简化。迁移成功与否看是否稳定、可驾驶、好玩，而不是能否复刻旧的复杂求解器。
- **D2 不要求旧手感等价**：降级允许改变驾驶手感；若简化后手感更好，按正向结果接受，不为了“还原旧版”再增加复杂度。
- **D3 保留伺服前馈稳定**：它是游戏性功能，不能因“全部可降级”而丢失；但实现可改为更简单的标准刚体/关节 + 前馈控制，不必保留旧 SBW 物理稳像器。
- **D4 不复刻旧 API**：接受 SBW 侧按新公共层改写调用点，不建兼容层。
- **D5 验收底线**：接地稳定、可驾驶、无明显抖动或穿模；未规定旧基准性能/数值/外观等价门槛。

### 11.3 伺服前馈稳定的 MM 现有依据

- 2026-12-22 本轮只读抽查确认 MM 已有伺服前馈相关代码（未运行测试）：
  - `common/mech/subsystem/TurretDriverSubsystem.java`：`computeAimCommand` 在物理线程按下一步预测计算本机俯仰/偏航目标角与角速度前馈，稳像轴按世界稳定目标差分，追踪模式前馈只跟随目标方向变化；
  - `common/mech/subsystem/JointDriverSubsystem.java`、`JointFeedforward.java`：在求解前对受控轴施加限幅后的世界力/力矩前馈，两端互为反作用；
  - `common/control/ServoControl.java`：按关节 ERP 计算 Spring2 伺服位置提前步数、单步限幅目标与采样提前量，供弹簧/位置伺服跟随；对应 `ServoControlTest`。
  - `common/mech/signal/RotationSignal.java` 携带目标姿态与角速度前馈；`ViewpointGameTest` 验证稳像前馈相关行为，`JointFeedforwardTest` 验证关节前馈读取与释放。
- **边界**：MM 实现是 MM 自身轴系/目标输入/限位/Spring2 体系下的工程实现，不是 Spark-Core 通用组件，也不是可直接替换 SBW 旧稳像器的即插即用库。SBW 接入时应在自己的适配层对齐炮塔/炮管轴系、世界瞄准输入、限位、物理步长和网络/渲染协议，再以实机验证前馈稳定的游戏性效果。
- **归属**：仍按 §8.1 分层，前馈/稳定属于 SBW 领域控制，不进入 Spark-Core 公共层（且公共 `physics.joint` 已撤回）；Spark-Core 只保留 geometry/belt/terrain。是否从 MM 抽取更底层的纯数学件，等出现第二个独立复用点再评估。

### 11.4 2026-12-22 追加确认

- **包名与范围**：最初确认 `physics.geometry`、`physics.belt`、`physics.terrain.climb`、`physics.joint`，并确认履带布局/相位（Phase 2）与其它三包**一并开工**；最终 `geometry`/`belt`/`terrain.climb` 三包落地，`physics.joint` 被评估过重后撤回（见下）。
- **无 mesh 地形必须平滑**：用户指出新路线没有现成地形 mesh，不能保持“原始方块碰撞、不做平滑”的现状。确认应把平滑列为必须保留项；需要说清的是 MM `LocalHeightField` 已有三轮平滑/双线性插值/接触公式，同时四类只算数据，必须由 SBW 接触/驱动路径消费才会生效（§7.3）。用户随后确认**边界现状先照搬并锁定、不首批修**；平滑消费路径的具体实现仍需 SBW 原型。
- **爬坡辅助照搬 MM**：用户确认照搬 MM 的攀爬辅助四类即可，不重新设计算法；平滑、插值、接触公式都属于照搬内容。只做 Java17/1.20.1 API、包/可见性和 GameTest 适配；与基准值的偏差/边界缺陷修复另议。
- **装配内碰撞优先同 owner 过滤**：用户指出可直接在 `PhysicsWorld.needsCollision` 检测同 owner 早退，无需为关节使用 ignore。核对确认该路径存在（同非空 owner 且 `collideWithOwnerGroups` 无交集则返回 false），适合整装配关闭自碰撞；据此改为默认方案。ignore 只保留给跨 owner、或需选择性排除个别同 owner 对的例外。前提是部件 owner 一致、owner 组为零、事件不覆盖，并用真实 `PhysicsWorld` 原型验证。
- **关节先接受小包装，最终改为直接用原生（2026-12-22 更新）**：用户最初确认“小包装一下也行”，据此试做了 `SixDofJoint`；但看到实际落地后认为仍需 `SixDofJointSpec/JointFrame/JointAxis/AxisLimits/SpringSpec` 等一整套公共类型，使用麻烦、封装很重，明确质疑“真的要这样封装吗”。最终决定**砍掉 Spark-Core 的 `physics.joint` 公共层，SBW 直接用原生 `New6Dof`；真有需要由 SBW 自己封装一个薄适配**。据此已删除该包及测试，并恢复 `PhysicsWorld/PhysicsLevel` 的原实现；`JointAssembly` 一并取消。原生注意点保留在 §8.5/§8.8 供 SBW 参考。
- **`Vec2` 复核后保留（2026-12-22）**：用户指出“就算是单元测试，应该也能加载 Minecraft 类，只要不涉及注册表/Level/实体”；经核对，普通 JUnit 的模组 classpath 确实能加载不触发注册表/Bootstrap 的 MC 轻量类，“纯 Java 才可单测”不能作为保留自有 `Vec2` 的理由。但进一步对照 MC 1.20.1 `Vec2` 源码与 geometry/belt 实际用法后，确定 MC `Vec2` 的 float 精度、运算缺口、`normalized()` 阈值及缺失值语义会使替换变成 float 重写并破坏与 MM 的零差异，因此用户确认**保留 `physics.geometry.Vec2`**，随后更新计划与 Javadoc，并把该理由写入文档（§6.3、§10.2）。该决定不改变三包公共 API、算法或测试。
- **来源/许可确认**：用户确认 MM 代码可以放心放入 Spark-Core，相关仓库均为其拥有/合作者所有；迁移文件保留来源提交 `e2efdfbd` 与维护同步约定，正式发布所需的具体许可声明由仓库所有者决定。
- **实施后补充（同日）**：在撤回到位前曾对关节包装做两轮独立审查并修复取消泄漏、直接销毁判定、关闭窗口清理、自动唤醒/缓存测试与多项文档问题；这些修复随 `physics.joint` 整包撤回，不再作为 Spark-Core 交付。当前实际交付以 §0.2 的 geometry/belt/terrain 三包与测试为准。

## 12. 证据索引（便于复核）

- Spark-Core 物理运行时：`src/main/kotlin/cn/solarmoon/spark_core/physics/level/PhysicsLevel.kt`、`PhysicsWorld.kt`、`WorldSnapshot.kt`；`physics/body/RigidBodyEntity.kt`、`CollisionFuncApplier.kt`、`PhysicsBodyExtension.kt`、`PhysicsBodyState.kt`、`PhysicsBodyEvent.kt`；`physics/terrain/PhysicsChunkManager.kt`、`PhysicsChunkSection.kt`、`SectionSnapshot.kt`；`util/TaskSubmitOffice.kt`、`TaskSubmitState.kt`；`physics/PhysicsHelper.kt`。
- bundled jME/Minie：`src/main/java/com/jme3/bullet/joints/New6Dof.java`、`Constraint.java`、`PhysicsJoint.java`、`NewHinge.java`、`GearJoint.java`；`joints/motors/{MotorParam,RotationMotor,TranslationMotor}.java`；`PhysicsSpace.java`；`collision/PhysicsCollisionObject.java`；`objects/PhysicsRigidBody.java`。
- 旧测量：`docs/vehicle-physics-measurement.md`；`src/physicsMeasurement/java/cn/solarmoon/spark_core/physics/{VehicleCountMeasurementTest,MultiBodyVehicleMeasurementTest}.java`（当前未接 build task）。
- Machine-Max 履带：`src/main/java/io/github/sweetzonzi/machine_max/util/geometry/{Vec2,Circle2D,ConvexHull2D,BeltPath2D,OrderedBeltSolver}.java`；`client/render/renderer/{TrackBeltLayout,TrackBeltPhase,TrackBeltState,TrackRenderer}.java`；`common/mech/vehicle/track/TrackEnvelope2D.java`；`src/test/java/.../util/geometry/BeltPath2DTest.java`、`.../client/render/renderer/TrackBeltLayoutTest.java`、`.../track/{TrackEnvelope2DTest,TrackLinkPoseTest,TrackLinkCountPeriodTest}.java`；`docs/plan/进行中/履带系统-物理实现设计文档.md`。
- Machine-Max 地形：`src/main/java/io/github/sweetzonzi/machine_max/common/mech/part/{ClimbRange,ClimbWall,TerrainGeometry}.java`、`util/terrain/{LocalHeightField,TerrainSamples}.java`、`common/mech/part/collision/CollisionHandler.java`、`common/mech/part/SubPart.java`；测试 `common/mech/part/{ClimbRangeTest,ClimbWallTest}.java`、`util/terrain/{LocalHeightFieldTest,StepHeightField}.java`、`common/gametest/TerrainSamplesGameTest.java`、`common/gametest/TrackWaterGameTest.java`（不迁）、`common/mech/part/collision/{ChassisHeightFieldTest,WheelHandoffTest,ClimbSlabContactTest}.java`（MM 保留）。
- Machine-Max 伺服前馈稳定（2026-12-22 追加核对）：`src/main/java/io/github/sweetzonzi/machine_max/common/mech/subsystem/{TurretDriverSubsystem,JointDriverSubsystem,JointFeedforward}.java`、`common/control/ServoControl.java`、`common/mech/signal/RotationSignal.java`；测试 `src/test/java/io/github/sweetzonzi/machine_max/common/mech/subsystem/JointFeedforwardTest.java`、`common/control/ServoControlTest.java`、`src/main/java/io/github/sweetzonzi/machine_max/common/gametest/ViewpointGameTest.java`。SBW 旧稳像参考：`src/main/kotlin/com/atsuishio/superbwarfare/physics/tracked/{TurretArticulationController,TurretServo}.kt`、`VehicleBody.kt`。
- SBW：`src/main/kotlin/com/atsuishio/superbwarfare/physics/VehicleBody.kt`、`VehicleTreeRuntime.kt`、`tracked/{AnimatedBeltRuntime,TrackedArticulationLayout,GunMountAssembly,TurretArticulationController,TreeImpulses,TrackedContactDrive}.kt`、`wheeled/WheeledTreeRuntime.kt`、`air/{AirVehicleTreeRuntime,LandingGearAssembly}.kt`、`water/ShipTreeRuntime.kt`、`turret/StaticTurretTreeRuntime.kt`、`vehicle/base/VehicleEntity.kt`、`TurretWreckEntity.kt` 等；旧 jar `libs/maven/cn/solarmoon/spark_core/1.20.1-1.4.8/spark_core-1.20.1-1.4.8.jar` 仅作签名对照。
- 本轮新增实现与测试（2026-12-22 最终）：`Spark-Core/src/main/java/cn/solarmoon/spark_core/physics/{geometry,belt,terrain/climb}/`、`src/main/java/cn/solarmoon/spark_core/gametest/SparkTerrainClimbGameTest.java` 与对应 `src/test/java/...`；`physics.joint` 及为其改动的 `PhysicsWorld/PhysicsLevel` 已撤回/恢复；实际验证数字见 §0.2/§9。
- Spark-Core 构建/测试：`build.gradle.kts`（Java17、legacyforge、test excludes、publish 配置）、`src/test/kotlin/.../TestNativeExtension.kt`、`physics/New6DofRotationOrderTest.kt`、`DoublePrecisionNativeTest.kt`、`physics/terrain` 现有源码；`docs/plan/进行中/1.20.1-forge-port.md`。

**核实状态（2026-12-22 最终更新）**：§1–§7、§10–§11 的调研/历史测量对应 2026-12-21 工作区快照（MM 前馈等追加为只读核对）。Spark-Core 最终交付 Phase 0–3 公共层（geometry/belt/terrain.climb）；关节公共层试做后撤回，SBW 将直接用原生 `New6Dof`；`geometry.Vec2` 复核保留并补充论证，随后覆盖发布 Maven Local。撤回到位后实际运行：新增 161 条 JUnit 全部通过，全量 208 条中仅既有 `DoublePrecisionNativeTest` native 版本自报断言失败，GameTest 15/15；SBW 尚未接入新公共 API、MM 未改动，旧副本保留。动态结论以本轮实测为限，原生 `New6Dof` 探针观察仅作参考，真实 SBW 接地/驾驶/前馈稳定、地形平滑消费、大坐标与多客户端性能仍须后续原型验证。
