# 计划与设计文档索引

本目录存放 Spark-Core 的计划、设计、评估与分析文档，按**实现状态**分为三个子目录。每份文档头部都有一行状态声明（`**状态**`、`状态:` 或 `> 状态：`），与本索引一致；判定依据写在每行的「依据」列，可逐条回代码复核。归档核验日期：2026-12-06。

## 判据

| 子目录 | 含义 | 判定依据 |
| --- | --- | --- |
| `已实现/` | 文档描述的能力已在代码中落地 | 文档里的类/方法/配置/测试入口存在于 `src/`，且入口在运行路径上 |
| `进行中/` | 部分落地，或只到骨架阶段 | 一部分交付项已落地、另一部分明确未做；或只有空壳类/占位实现 |
| `计划中/` | 尚未实现，或为分析提案 | 代码中不存在文档描述的类型或入口 |

三类的划分只看代码现状，与文档的写作完备程度无关。实机画面、标定、基准测量这类运行期验收不进判据，`已实现/` 的文档可在依据里单独标注「实机验收待完成」。文档只要还有未交付的阶段或字段，就留在 `进行中/`。

## 已实现

| 文档 | 依据 |
| --- | --- |
| [基岩版动画的取时与权重混合](已实现/anim_time_update_plan.md) | NeoForge 支持秒数、变速、`anim_time_update`、动态权重与增量混合。Forge 1.20.1 编译通用 MoLang 运行时，保留动画播放器源码与测试。 |
| [刚体接触点的双向摩擦验证](已实现/物理求解-接触点双向摩擦验证.md) | `ContactFrictionTest` 在双精度原生库上验证两行独立限幅、方向长度与自动选轴。 |
| [传播音效的逐波面音速](已实现/传播音效-逐波面音速.md) | `SoundSourcePoint` 冻结音速，定点载荷与动态采样由 `SoundSourcePointTest` 校验。 |
| [particle_camera_distance_plan.md](已实现/particle_camera_distance_plan.md) | NeoForge 已实现发射器和粒子的相机距离查询。Forge 保留源码和测试，粒子模块暂未编译。 |
| [chunk_height_index_plan.md](已实现/chunk_height_index_plan.md) | `ChunkHeightIndex` 提供 `hasSolidInRange` / `computeAndPut` / 增量 `updateSection`；`PhysicsChunkManager` 在 `onChunkLoaded`、`onBlockUpdated` 写入并在 `requestStep()` 消费预约，`SparkLevel` 暴露查询与预约 API，`SparkAttachments.CHUNK_SOLID_INTERVALS` 已存档。Phase 4 消费端在 Machine-Max，Phase 5 单测不在本仓 |
| [section_fluid_index_plan.md](已实现/section_fluid_index_plan.md) | `SectionFluidIndex`、`FluidPhysicsData`、`FluidCollisionUtil` 齐备，流体索引经 `@Volatile fluidIndexRef` 独立于 `snapshotForCollision` 发布；`SparkFluidGameTest` 10 条覆盖纯流体 section、柱底边界与含水方块。Phase 4 的基准测量与可选位打包未做 |
| [physics-thread-optimization-plan.md](已实现/physics-thread-optimization-plan.md) | `startAsyncBuild` / `startAsyncUpdate` 已把 `createPhysicsBody()`、`replaceCollisionSnapshot()` 移到 `terrainBuilderScope` 构建线程，`physicsBody`、`collisionShape`、`snapshotForCollision`、`buildState` 均加 `@Volatile`，物理线程只保留 `addCollisionObject()`（commit `ff09dabc`） |
| [single_thread_physics_mode_plan.md](已实现/single_thread_physics_mode_plan.md) | `SparkCoreConfig.SINGLE_THREAD_PHYSICS` 注册为 COMMON；`PhysicsLevel` 具备 `singleThreadMode` 构造参数、`stepPhysics()` 与同步 `requestStep()` 分支、单线程 `start/close/restart` 路径；服务端与客户端 `PhysicsLevelApplier` 均读取配置（commit `e82fea0f`） |
| [物理流体GameTest车道.md](已实现/物理流体GameTest车道.md) | `build.gradle.kts` 的 `gameTestServer` run 与 `neoforge.enabledGameTestNamespaces` 已接，`SparkFluidGameTest` 有 10 个 `@GameTest`，模板 `empty_platform.nbt` 与生成脚本齐备（commit `08f9ecb4`） |
| [libbulletjme-double-precision-evaluation.md](已实现/libbulletjme-double-precision-evaluation.md) | 资源已切到 `natives/bullet_dpmt`、`natives/bullet_dp`、`natives/bullet_sp/android`，旧投放已删；`NativeLoader#candidatesFor` 按平台给候选表并以 `NativeLibrary` 实测能力；Java 层 `setPhysicsLocationDp` 等与 `PhysicsBodyState#absoluteLocation` 已落地（commit `8403ae04`）。剩 F3+B 手工场景与真机 RAM 验收 |
| [state_machine_unification_plan.md](已实现/state_machine_unification_plan.md) | Phase 1–6 全部落地：`StateNode.autoTransitions/eventTransitions`、`StateGraphController` 的 `children/activeChildren/progress(dt)/reset`、`AnimStateMachine` 继承关系、`OAnimStateMachine.toStateMachineGraph` 与 `AnimController` 只对根调 `progress` 均就位（commit `fe8de9d7`） |
| [state_variable_and_multianim_plan.md](已实现/state_variable_and_multianim_plan.md) | `StateVariableContainer` 已挂 `StateGraphController.variables`（`reset` 按 `ownsVariables` 清理）；`MultiAnimStateMachine`、`PlayAnimAction` 分路、`MoLangCondition` 分支与 `OAnimStateMachineSet.buildRootMultiMachines` 齐备（commit `381a3578`/`cc83b111`） |
| [sub_state_machine_event_broadcast_plan.md](已实现/sub_state_machine_event_broadcast_plan.md) | `StateGraphController.broadcastEvent` 父级优先 DFS、`createStdLibStateMachine(start=false)`、`enterNode/exitNode` 统一生命周期、`ActionEvent.targetNode` 回写均已落地，`AnimController.triggerEvent` 已改走该入口（commit `3f6b1fda`）；`StateGraphControllerTest` 覆盖活跃树与并行子图 |
| [anim_layer_blend_and_state_exit_plan.md](已实现/anim_layer_blend_and_state_exit_plan.md) | A：`AnimStateMachine`/`MultiAnimStateMachine#onExit` 回收动画实例；B：`AnimLayer.blendBone` 改按参与实例权重和归一；C：`AnimGroups.PERSISTENT_BASE` 与 `persistent()`；D：`Level.physicsLevelOrNull`；配套 `AnimLayerBlendTest`、`AnimStateMachineExitRecycleTest`、`PhysicsLevelReadyEntryTest`（commit `0e42ec5c`）。仅剩实机画面验收 |
| [kstatemachine_after_complete_audit.md](已实现/kstatemachine_after_complete_audit.md) | 审计支撑的保守剪枝已实施：`InternalState.needsAfterTransitionComplete` 默认 `true`，`BaseStateImpl` 沿 `javaClass` 探测并缓存、`setParent` 沿祖先链失效；`PseudoStateSemanticsTest` 与 `KStateMachineAfterCompletePruningGuardTest` 守住语义 |
| [lod_system_design.md](已实现/lod_system_design.md) | 变更清单 9 项全部在：`CameraHelper` 的 FOV 修正与服务端分流、`CameraHelperClient`、`ModelIndex.fullDetailDistance`、`AnimController.lodLevel/lodSkipIntervals`、`SparkMolangContext.queryLod/queryCameraDistance`、`isScaleNearZero` 父链短路。仅剩实机远距离观感验收 |
| [molang_migration_plan.md](已实现/molang_migration_plan.md) | `molang/` 已是 Mocha 体系（`MochaEngine`、`MolangCompiler`、`MochaMath`），入口为 `MolangContextRegistry#compile`；全仓无 GraalJS 依赖与 import，commit `9532e560` 移除 GraalJS 与 ShadowJar。计划中「删 `JSMolangValue`」由保留为门面替代，等价效果 |
| [molang_compiled_path_defects_plan.md](已实现/molang_compiled_path_defects_plan.md) | A1：`MolangArithmetic#divide` 被编译与解释两条路径共用；A2：多级左值走 `compileNestedAssignment`；A4：`MolangParserImpl#parseSingle` 先解析函数调用再取负。D3 按文档决定不修，交下游补绑定 |
| [particle_collision_plan.md](已实现/particle_collision_plan.md) | `CollisionResolver` 接管位移积分（`ParticleEmitterInstance` 唯一调用点），`ParticleMotionCollision` 退化为参数写入器，`ParticleCollisionStats` 与 `/spark particle collision-stats` 已接；`CollisionResolverTest` 等与 `collision_test` 内容包齐备。剩客户端 12 场景、4000 并发基准与 `collision_drag` 标定 |
| [pack_diagnostics_plan.md](已实现/pack_diagnostics_plan.md) | `pack/diagnostic/` 下 `PackIssue`、`PackFrame`、`SparkPackIssues`、`PackContentException`、`PackCodec`、`PackIssueNotifier` 与三个加载阶段事件齐备，四个入口已改用四值 `PackLoadContext`。P3 的可选项（JSON dump、服务端 issue 同步）未做，P4 消费方迁移不在本仓 |
| [pack_worldgen_modules_plan.md](已实现/pack_worldgen_modules_plan.md) | `ServerDataRootModule` 的 `WorldgenModule`/`StructureModule`/`TagsModule`/`LootTableModule` 以 `SERVER_LOCAL_ONLY` 实现并注册，由 `SparkPackLoaderApplier` 的 `SERVER_DATA` 分支装配；`ServerDataRootModuleTest`（7 例）与 `SparkWorldgenPackGameTest` 通过。动态注册表与 loot table 的真实服务端生命周期验收待做 |
| [skeleton_ik_plan.md](已实现/skeleton_ik_plan.md) | `SkeletonInstance` 支持手动骨架和模型绑定。单关节、Two-Bone、受限 CCD 共用 `IKSolveContext`。`AnimController` 已接入整姿态处理和标量采样，`IKPoseModifierTest` 与 `AssemblySkeletonTest` 分别覆盖模型和装配入口 |

## 进行中

| 文档 | 依据 |
| --- | --- |
| [Spark-Core 1.20.1 Forge 迁移](进行中/1.20.1-forge-port.md) | 记录上次同步的 NeoForge 提交、Forge 平台差异、停编模块和验收命令。 |
| [physics_query_broadphase_plan.md](进行中/physics_query_broadphase_plan.md) | `WorldSnapshot` 已接入按碰撞组的数组粗筛，Machine-Max 已接入实体扫掠和爆炸判空；BVH 与实时世界粗筛未接入 |
| [地形方块变更热路径优化建议.md](进行中/地形方块变更热路径优化建议.md) | 只有 S0 的等价优化落地（`ChunkHeightIndex.sectionHasSolidBlock` 直接读 section，消除逐 voxel `BlockPos` 分配）；S1 空态缓存、S2 `onBlocksUpdated` 批量入口、S3 字符串键替换均未实施，`PhysicsChunkManager.onBlockUpdated` 仍逐方块建 key 并跑 `contactTest` |
| [kstatemachine_performance_analysis.md](进行中/kstatemachine_performance_analysis.md) | 已落地 §3.1 单遍扫描与 §4.1/§5.2 整树遍历剪枝（`BaseStateImpl.needsAfterTransitionComplete`，commit `a4647f52`）；§3.2–3.4 实测收益为 0 已回退，§5.1/§6 的 `AnimInstance.state` 缓存未做（仍是 `activeStates()` 计算属性） |
| [particle_soa_plan.md](进行中/particle_soa_plan.md) | SoA 主体、双重缓冲、组件体系与内容包注册已落地；Phase 5 未完成（Sodium/Embeddium 的 `ParticleVertexWriter` 是空类，`EMITTER_TRANSFORM_XY/XZ/YZ` 未实现），Phase 7 的 `FirstPersonParticleSystem` 只有骨架且无调用点 |
| [sbw_physics_migration_plan.md](进行中/sbw_physics_migration_plan.md) | Phase 0–3 公共层已落地（2026-12-22）：`physics.geometry`（5 类+`OrderedBeltSolver` 包私有，65 测试）、`physics.belt`（`BeltLinkLayout/BeltLinkPhase/BeltSagDynamics`，40 测试）、`physics.terrain.climb`（四类照搬 MM，含平滑/插值/接触，现状边界已用 Javadoc+测试锁定，56 测试）；新增 161 条 JUnit 全绿（全量 208 条中唯一失败为既有 native 版本自报）、GameTest 15/15。`geometry.Vec2` 经复核**保留为独立双精度值类型**，不替换为 MC `Vec2`：普通 JUnit 能加载 MC 轻量类，单测加载不是保留理由；真正理由是履带几何依赖 double 容差、完整 2D 运算与不可变 record 值语义（MC 1.20.1 `Vec2` 为 float、运算不全、阈值/值语义不同）。关节公共层 `physics.joint`（`SixDofJoint*` 等）试做后因用户评估仍过重已整包撤回并恢复 `PhysicsWorld/PhysicsLevel`；SBW 将直接用原生 `New6Dof`，确有需要在 SBW 内自建薄适配，`JointAssembly` 取消。已覆盖发布 Maven Local：`cn.solarmoon:spark_core:1.20.1-2.0.0`（2026-12-22，jar SHA-256 `B7EB04BB…33EB0`，详见计划 §0.2）。SBW 接入（Phase 6）、多版本同步（Phase 7）、地形平滑消费路径、前馈稳定适配、真实 Forge/大坐标/性能验收未做 |

## 计划中

| 文档 | 依据 |
| --- | --- |
| [sbm_migration_plan.md](计划中/sbm_migration_plan.md) | 未实施：`build.gradle.kts` 无 SimpleBedrockModel 依赖，全仓无 `BakedBedrockModel`/`AnimationRunner` 等类型，模型层仍是自研 `animation/model/`。文中 `SimpleBedrockModel` 字样只是 MoLang 移植文件的 MIT 归属注释 |
| [texture_partial_alpha_query_plan.md](计划中/texture_partial_alpha_query_plan.md) | 未实施：`client/texture/` 目录不存在，全仓搜不到 `PartialAlphaResult`、`TexturePartialAlphaQueries` 等符号；本文是实现契约，不表示 API 已存在 |
## 目录外文档

`docs/` 根目录只保留不属于计划类的文档：

- [glossary.md](../glossary.md) —— 项目术语表。
- [vehicle-physics-measurement.md](../vehicle-physics-measurement.md) —— 载具数量物理实验的运行说明与实测记录。

源码注释里引用计划文档时使用 `docs/plan/<组别>/<文件名>.md` 的完整路径；跨组引用用相对路径（如 `../进行中/particle_soa_plan.md`）。
