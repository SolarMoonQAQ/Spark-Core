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
| [基岩版动画的取时与权重混合](已实现/anim_time_update_plan.md) | `AnimationClockTest`、`TrackTimeTest` 与 `DynamicBlendTest` 覆盖秒数、变速、`anim_time_update`、动态权重与增量混合。 |
| [刚体接触点的双向摩擦验证](已实现/物理求解-接触点双向摩擦验证.md) | `ContactFrictionTest` 在双精度原生库上验证两行独立限幅、方向长度与自动选轴。 |
| [传播音效的逐波面音速](已实现/传播音效-逐波面音速.md) | `SoundSourcePoint` 冻结音速，定点载荷与动态采样由 `SoundSourcePointTest` 校验。 |
| [particle_camera_distance_plan.md](已实现/particle_camera_distance_plan.md) | Spark-Core 2.1.4 由 ParticleMolangContext 读取发射器和粒子的相机距离。ParticleCameraDistanceTest 覆盖坐标、上下文隔离与着色表达式。 |
| [chunk_height_index_plan.md](已实现/chunk_height_index_plan.md) | `ChunkHeightIndex` 提供 `hasSolidInRange` / `computeAndPut` / 增量 `updateSection`；`PhysicsChunkManager` 在 `onChunkLoaded`、`onBlockUpdated` 写入并在 `requestStep()` 消费预约，`SparkLevel` 暴露查询与预约 API，`SparkAttachments.CHUNK_SOLID_INTERVALS` 已存档。Phase 4 消费端在 Machine-Max，Phase 5 单测不在本仓 |
| [section_fluid_index_plan.md](已实现/section_fluid_index_plan.md) | `SectionFluidIndex`、`FluidPhysicsData`、`FluidCollisionUtil` 齐备，流体索引经 `@Volatile fluidIndexRef` 独立于 `snapshotForCollision` 发布；`SparkFluidGameTest` 10 条覆盖纯流体 section、柱底边界与含水方块。Phase 4 的基准测量与可选位打包未做 |
| [physics-thread-optimization-plan.md](已实现/physics-thread-optimization-plan.md) | `startAsyncBuild` / `startAsyncUpdate` 已把 `createPhysicsBody()`、`replaceCollisionSnapshot()` 移到 `terrainBuilderScope` 构建线程，`physicsBody`、`collisionShape`、`snapshotForCollision`、`buildState` 均加 `@Volatile`，物理线程只保留 `addCollisionObject()`（commit `ff09dabc`） |
| [single_thread_physics_mode_plan.md](已实现/single_thread_physics_mode_plan.md) | `SparkCoreConfig.SINGLE_THREAD_PHYSICS` 注册为 COMMON；`PhysicsLevel` 具备 `singleThreadMode` 构造参数、`stepPhysics()` 与同步 `requestStep()` 分支、单线程 `start/close/restart` 路径；服务端与客户端 `PhysicsLevelApplier` 均读取配置（commit `e82fea0f`） |
| [物理流体GameTest车道.md](已实现/物理流体GameTest车道.md) | `build.gradle.kts` 的 `gameTestServer` run 与 `neoforge.enabledGameTestNamespaces` 已接，`SparkFluidGameTest` 有 10 个 `@GameTest`，模板 `empty_platform.nbt` 与生成脚本齐备（commit `08f9ecb4`） |
| [libbulletjme-double-precision-evaluation.md](已实现/libbulletjme-double-precision-evaluation.md) | 各平台仅投放单线程 `bullet_dp`，加载器要求 JNI 实测双精度。Windows、Linux、Android 使用 compound 接触补丁。现行构建流程见[原生库说明](../../tools/native/README.md)。Android 尚待真机验收。 |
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
| [分层几何约束 IK](进行中/ik_constraints_plan.md) | 模板、分组求解与三库调用已接入。实机转身的退让与连续性、导数对拍、吞吐测试仍待完善。 |
| [physics_query_broadphase_plan.md](进行中/physics_query_broadphase_plan.md) | `WorldSnapshot` 已接入按碰撞组的数组粗筛，Machine-Max 已接入实体扫掠和爆炸判空；BVH 与实时世界粗筛未接入 |
| [地形方块变更热路径优化建议.md](进行中/地形方块变更热路径优化建议.md) | 只有 S0 的等价优化落地（`ChunkHeightIndex.sectionHasSolidBlock` 直接读 section，消除逐 voxel `BlockPos` 分配）；S1 空态缓存、S2 `onBlocksUpdated` 批量入口、S3 字符串键替换均未实施，`PhysicsChunkManager.onBlockUpdated` 仍逐方块建 key 并跑 `contactTest` |
| [kstatemachine_performance_analysis.md](进行中/kstatemachine_performance_analysis.md) | 已落地 §3.1 单遍扫描与 §4.1/§5.2 整树遍历剪枝（`BaseStateImpl.needsAfterTransitionComplete`，commit `a4647f52`）；§3.2–3.4 实测收益为 0 已回退，§5.1/§6 的 `AnimInstance.state` 缓存未做（仍是 `activeStates()` 计算属性） |
| [particle_soa_plan.md](进行中/particle_soa_plan.md) | SoA 主体、双重缓冲、组件体系与内容包注册已落地；Phase 5 未完成（Sodium/Embeddium 的 `ParticleVertexWriter` 是空类，`EMITTER_TRANSFORM_XY/XZ/YZ` 未实现），Phase 7 的 `FirstPersonParticleSystem` 只有骨架且无调用点 |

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
