# Spark-Core 通用逻辑骨架、程序性姿态与 IK 实施计划

**状态** 已实现。2026-12-20 在 `1.21.1-neoforge-reloadlistener` 分支完成 P0 至 P5。起点为 `ea5c8e40`。§1 至 §8 保留首版设计和验收契约，[§9 的接入示例和验证记录](#9-接入示例和验证记录) 对应实际接口。

## 1. 编码入口和交付边界

目标是让普通模型和运行时组装的机械结构共享一套正向运动学（FK）和逆向运动学（IK）。动画提供基础姿态。调用方给末端目标，骨架自动寻找上游路径，在允许的自由度内修正姿态。内容作者无需列出整条链，也无需选算法。

普通模型从 [IKPoseModifier](../../../src/main/kotlin/cn/solarmoon/spark_core/animation/anim/PoseModifier.kt) 接入。宿主自行构造的骨架从 [SkeletonInstance](../../../src/main/kotlin/cn/solarmoon/spark_core/animation/skeleton/SkeletonInstance.kt) 接入。两条路径共用坐标约定、权重语义和求解器。

第一次动手可从 [ModelSurfaceQueryTest 的模型夹具](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/model/surface/ModelSurfaceQueryTest.kt)、[BonePose 的局部矩阵](../../../src/main/kotlin/cn/solarmoon/spark_core/animation/model/BonePose.kt) 和 [ModelPose 的挂点查询](../../../src/main/kotlin/cn/solarmoon/spark_core/animation/model/ModelPose.kt) 开始。P0 固定现有参考结果，P1 再用新骨架与之比较。[AnimController 的运行时接线](../../../src/main/kotlin/cn/solarmoon/spark_core/animation/anim/AnimController.kt) 放到 P4。

| 归属 | 交付内容 |
| --- | --- |
| Spark-Core 数学层 | 可由程序构建的骨架森林、姿态、挂点、FK、关节自由度与限位、自动提链、单关节解析解、Two-Bone、受限 CCD、求解结果 |
| Spark-Core 动画层 | 从 `OModel` 提取骨架，按实例绑定，混合关节权重和命名标量曲线，提供整姿态处理入口、纯程序目标和模型回写 |
| Machine-Max 后续接入 | 解析 `SubPart` 连接图、装配方向和可驱动轴，绑定各部件的动画，换算 Bullet 关节坐标，消费最终目标并处理接管与释放 |
| ARMS-Core 后续接入 | 确定身体参考根、参与范围、弯曲方向、落脚和瞄准目标，协调站高、接地与角色控制 |

本轮只在 Spark-Core 实现前两行。不得引入对下游仓库的编译或运行依赖。质量、肌肉、刚度、阻尼、伺服力矩、接触查询和移动平台锁脚都由调用方处理。IK 只产生期望姿态，永远不直接改刚体。

多求解器用同一小接口和绑定时选择器即可。首版交付三种内置策略，保留现有 Caliko。FABRIK 适配、Jacobian / DLS、全身多目标联合优化、闭环机构、内容包求解器注册表、编辑器和可视调试工具留作后续独立任务。

### 1.1 实施前的源码基线

下表以 `src/main/kotlin/cn/solarmoon/spark_core/` 为基准。测试以 `src/test/kotlin/cn/solarmoon/spark_core/` 为基准。下表的说明对应实施前的 `ea5c8e40`。

| 源码与符号 | 需要保留或处理的行为 |
| --- | --- |
| `animation/model/origin/OModel.kt#ORIGINS`、`OBone.kt#getParent`、`OLocator.kt#bone` | 原始资源可共享。父骨骼依赖所属模型。locator 直接引用拥有它的骨骼。可借鉴 `OModel.surfaceGeometry` 的按资源惰性提取 |
| `pack/modules/ModelModule.kt#read` | 解码后做坐标、角度、单位转换，又构造一次 `OBone`。新字段必须传过第二次构造 |
| `animation/model/ModelInstance.kt#origin`、`ModelPose.kt#sourceOrigin` | 前者按索引动态取资源，后者记录建姿态时的资源。相同索引重载后两者可能不同 |
| `animation/model/BonePose.kt#getLocalTransformMatrix`、`ModelPose.kt#getSpaceBoneLocatorMatrix` | 现有模型空间变换的对照实现。普通矩阵查询读主线程插值样本 |
| `animation/model/ModelPose.kt#getPhysicsLocalTransform`、`copyPhysicsAnimationFrom` | 同一物理子步读取的是局部动画增量。固定骨骼和源模型缺失骨骼会清除旧增量 |
| `animation/anim/AnimController.kt#physTick`、`tick` | 无活跃动画时提前返回。推进片段后可能因 LOD 跳过混合。整姿态 TODO 在骨骼循环末尾。主线程逐骨发布并回调 `onBoneUpdate` |
| `animation/anim/AnimLayer.kt#getBoneWeight`、`blendBone` | 已有权重表达动画片段的混合贡献，两处目前都依赖骨骼条目是否存在 |
| `animation/anim/origin/OBoneAnimation.kt`、`OAnimation.kt`、`OKeyFrame.kt`、`pack/modules/AnimationModule.kt#read` | 骨骼轨道目前只有位置、旋转、缩放。时间线承载事件。片段采样时间来自 `AnimInstance.typedTime` |
| `src/main/java/au/edu/federation/caliko/FabrikChain3D.java#solveForTarget`、`FabrikJoint3D.java#JointType` | 现有库提供球锥和全局、局部铰链。默认距离阈值为 1，最小改进为 0.01，不能直接用于米级肢体 |

## 2. 两种来源，一套骨架

建议在 `cn.solarmoon.spark_core.animation.skeleton` 放只依赖 Kotlin/JDK 与 JOML 的运动学类型，求解器放其 `ik` 子包。模型适配放 `animation.model`，动画调度放 `animation.anim`。数学层可在没有世界、模型、NeoForge 事件和原生库的情况下创建与测试。

### 2.1 数据所有权

| 对象 | 生命周期与内容 |
| --- | --- |
| `Skeleton` | 构建后只读的森林。包含父索引、父先子后顺序、两侧安装帧、参考姿态、关节定义、默认参与权重、挂点和名字到索引的映射 |
| `SkeletonNode` | 一个局部坐标系及其入边。父索引为 −1 表示根。节点可以有多个子节点，节点本身没有唯一的骨长 |
| `SkeletonAnchor` | 所属节点索引和节点内局部位姿。握点、枪口等可偏离关节中心，无需虚构一个可动关节 |
| `SkeletonPose` | 按节点索引保存局部平移、归一化四元数、缩放和可重算的骨架空间变换。受限关节可另存连续轴坐标以避免反复分解 |
| `SkeletonInstance` | 每个宿主独占。持有 `basePose`、工作及最终 `pose`、本步关节权重、贡献标记、已绑定任务和可复用工作区 |
| `IKChain` | 绑定时提取的节点路径、可用自由度、末端偏移、根边界和策略。索引引用所属骨架，姿态不在此复制 |
| `IKTarget` | 本步的位置、朝向、各自权重和可选 pole 点。pole 是用于指定肘膝弯曲一侧的空间参考点。移动目标只更新数据，不重建拓扑 |

提供 Java 可调用的构建、绑定、输入局部姿态、提交目标、求解和读取结果入口。普通模型可按名称绑定。程序生成骨架允许用稳定索引直接绑定，同名子件由调用方用实例路径区分。构建时复制传入的可变矩阵、向量和数组，防止调用方复用临时对象破坏共享定义。迭代时只用索引和实例工作区。

构建时检验父索引、环、重名、非法挂点、有限值、轴长和限位。输入顺序允许子在父前，另建拓扑顺序。允许多个根、空模型、固定子树及同枢轴的辅助骨。失败要能定位到节点或挂点。装配图含闭环时由调用方选树并明确残余约束的处理，求解器不猜断开哪条边。

### 2.2 坐标与 FK

使用列向量，式中右端先作用。长度沿用 Spark 内部模型单位，装配调用方以米提供数据。角度统一为弧度。所有求解输入在同一个骨架参考空间，世界目标由调用方先换基。远离原点时先以高精度减参考原点，再转单精度。位置、方向、朝向分别按点、向量、旋转转换。

```text
G[parent] = 当前父节点在骨架空间的变换
P         = 父侧安装坐标系在父节点内的位姿
C         = 子侧安装坐标系在子节点内的位姿
Q         = 子侧安装坐标系相对父侧的本步变换
G[child]  = G[parent] · P · Q · inverse(C)
G[anchor] = G[node] · anchor.local
```

根的虚拟父变换由宿主传入，省略时取单位变换。反向经过同一机械连接时交换 P、C，并对完整 Q 求逆。平移和旋转同时存在时，逐项取负不能代替求逆。物理引擎的角符号、旋转序和反向限位映射留在绑定侧。

骨长从本步相邻有效枢轴、末端挂点的几何求得。固定偏移和动画位移仍影响 FK。缩放只来自基础动画，IK 不主动拉伸骨骼。首版支持刚性和正均匀缩放链的 IK。完整 FK 保留原仿射变换，遇到链上零缩放、镜像、非均匀缩放造成求解假设失效时，保留该链输入并报告原因，其他独立链继续工作。

### 2.3 普通模型的精确换算

按 `OModel` 实例惰性提取并共享定义。每个启用此功能的 `ModelInstance` 独占运行时状态。遍历原始骨骼的父关系，保留所有中间坐标系。以枢轴为节点原点，设当前位置增量为 d、旋转增量为 r、缩放为 s、模型枢轴为 p、初始欧拉角为 b。

```text
P = T(p − p_parent)                 根的 p_parent = 0
C = I
Q = T(d) · Rzyx(b + r) · S(s)        Rzyx(v) = Rz(v.z) · Ry(v.y) · Rx(v.x)
骨骼枢轴挂点 = I
locator.local = T(locator.offset − p) · Rzyx(locator.rotation)
原模型骨骼矩阵 = G[node] · T(−p)
```

这个约定应与 `BonePose.getLocalTransformMatrix` 从根到叶累乘一致。加载过的 `OBone` 已换轴、除以 16 并转弧度。初始旋转和动画欧拉角在现有模型中逐分量相加，直接相乘两份四元数会改变复合旋转。回写只处理确实改动的通道，分解到同一 ZYX 约定、选靠近输入的等价角，再减去 b。比较时看变换和挂点，允许四元数正负等价。不要把 `SparkMath.kt` 中的 `Vector3f.toQuaternionf()` 的 XYZ 顺序直接套在这里。

默认有旋转能力的模型骨骼可用自由球关节描述，动画中的位移和缩放作为已知输入。允许绑定方覆盖关节定义、禁用辅助骨的可写自由度。枢轴与具名 locator 分开寻址，零件名、骨名和挂点名不靠后缀猜测。以骨骼枢轴为纯位置目标时，该骨骼自身绕该点的转动无法移动目标。求解朝向或带偏移挂点时仍可能需要这根骨骼。

## 3. 绑定、更新与结果契约

### 3.1 关节和提链

关节统一描述其参考坐标系、支持的运动、硬限位与本次能写的轴。支持固定、单轴旋转、单轴平移、自由球关节以及按明确顺序组合的受限旋转轴、平移轴。用同一套变换组合与限位投影供 FK、解析解和 CCD 调用。角度区间、周期自由轴、固定值和不可控轴要能区分。角度跨 ±π 时保持连续，不能先强制折回再误夹到对侧。

绑定只要求末端挂点，可选最高参与节点 `root`。沿父索引从末端向上追溯，显式 root 包含该节点的入关节。未指定时到该分量根或绑定方标明的边界。若只希望移动肩肘，就以肩为最高参与关节，胸部仍给出参考变换。拒绝非祖先 root 和跨分量任务。固定节点、只读节点、零权重关节都保留在路径中，允许更上游关节带动它们。

- 在绑定时区分空间枢轴、自由度数和节点数。连续同枢轴旋转可形成同一关节中心，不能计为多段有效长度，也不能直接丢弃其扭转自由度。
- 策略依赖结构、硬约束和绑定时声明的任务能力。默认绑定支持位置和朝向，允许只请求位置的调用方显式缩小范围。权重过零、目标移动和动画切换都不重建路径。单步退化走绑定策略内的保护分支。
- 多根和同一固定底座上的独立两臂可同时求解。首版支持互不影响的任务。若两项同时改同一关节，或一项会改变另一项的参考链，按稳定的显式提交顺序只执行先到者，另一项返回冲突。共享只读祖先不构成冲突。禁用任务不占用路径。

### 3.2 接口形状

以下为调用示意。绑定结果可长期复用，目标输入只在本步有效。调用方能在不构造模型的情况下跑完整流程。

```kotlin
val rig = SkeletonInstance(skeleton)
val reach = rig.bind(effector = grip, root = shoulder)

// 每个求解步
rig.beginStep()
binding.readBasePose(rig.basePose, rig.ikWeights)
rig.submit(reach, target)
rig.solve()
binding.consume(rig.pose, rig.result(reach))
```

`binding` 代表宿主侧读写逻辑，首版无需为此设计注册系统。`beginStep` 清空上步临时目标、贡献标记和结果，恢复参考姿态与默认权重。读取本步动画后冻结 `basePose`，工作姿态从它初始化。允许缓存上一帧的有效弯曲平面、连续角和临时数组。上次解不得覆盖下一步的动画输入。解除绑定、换模型、换拓扑和宿主销毁时释放旧引用。

提交时对存在的目标分量默认使用权重 1。朝向是挂点在骨架空间的完整姿态，只有瞄准方向时由调用方补齐扭转参考。同一绑定在一个子步内重复提交只保留最后一份数据，求解一次。丢失目标时停止提交，下一步自然解除。非有限输入、零长度目标四元数和过期绑定均须在修改工作姿态前拒绝。

内部求解器只消费路径与当步输入。上下文负责评分、恢复最佳姿态和更新每个绑定的结果。

```kotlin
internal fun interface IKSolver {
    fun solve(chain: IKChain, step: IKSolveContext)
}
```

上下文暴露只读基础姿态、工作姿态、目标、权重、容差、迭代预算和实例独占暂存区。求解器只改有写权限的自由度。选择器允许测试代码显式替换策略，内容包继续使用自动策略。任何求解器私有的工作数组、Caliko 对象都不出现在公共骨架 API。

`IKSolveResult` 至少能表达以下信息。

- 实际策略、迭代轮数、是否达到容差、位置误差和朝向角误差。未请求的分量用缺省值表示。调试时可取得相对原始目标的误差。
- 区分成功、未提交或关闭、无可写自由度、任务冲突、无效输入、不支持的变换、停滞、达到预算。仅在有几何证明时标为不可达。
- 对合法候选做限位投影后重新执行 FK，以**最终挂点**计算误差和收敛。工作区的中间点、未约束的解析解都不能用来宣告成功。失败时保留评分最好的有限合法候选。无合法结果时保持基础姿态并标记本任务无贡献。
- 独立报告本步基础动画贡献和程序性目标接管的轴。结果恰好等于基础姿态时，仍可有有效的程序性目标。纯标量轨道、无任务或已失效的任务不能凭空产生姿态贡献。

## 4. 动画权重和内容数据

### 4.1 三个不同的问题

| 控制量 | 谁提供 | 约定 |
| --- | --- | --- |
| 片段混合权重 | `AnimInstance.currentWeight`、动画层 | 决定片段在各自有数据的通道上贡献多少 |
| 关节参与权重 | 模型默认值、动画轨道、宿主临时遮罩 | 决定该关节允许偏离本步基础姿态的程度。零值锁定局部姿态，仍随父节点运动 |
| 末端目标权重 | 调用方提交的 `positionWeight`、`rotationWeight` | 分别控制目标位置和朝向的介入。零值关闭对应任务分量。可取自动画曲线乘以外部目标有效度 |

硬限位和轴可写性始终优先。关节权重为零不停止原动画播放，也不指示物理驱动松手。降低目标权重与降低机械刚度互相独立。

### 4.2 模型和动画数据

模型 `minecraft:geometry[].bones[]` 中增加可选的 `ik_weight`，缺省为 1。以下分别是模型骨骼条目和一个动画片段对象。示例中省去与权重无关的模型几何和外层资源键。

```json
{
  "name": "UpperBody",
  "parent": "Body",
  "pivot": [0, 12, 0],
  "ik_weight": 0.15
}
```

```json
{
  "loop": true,
  "animation_length": 1.0,
  "bones": {
    "UpperBody": { "ik_weight": 0.7 },
    "LeftArm": { "ik_weight": { "0.0": 0.1, "0.35": 1.0, "1.0": 0.1 } }
  },
  "curves": {
    "left_foot_plant": { "0.0": 1.0, "0.15": 0.0, "0.65": 0.0, "0.8": 1.0, "1.0": 1.0 }
  }
}
```

- `OBone.ikWeight` 给出静态默认值。同步修改模型 Codec、流编解码和 `ModelModule.read` 的第二次构造。静态值校验为有限的 [0,1]。
- `OBoneAnimation.ikWeight` 为可缺省的标量轨道。`OAnimation.curves` 为独立的命名标量轨道表。曲线名由业务代码解释。Spark-Core 不认识足底或肌肉，也不从曲线名自动创建目标。
- 共用标量轨道解析与采样。首版支持数字、MoLang 表达式、按秒标记的关键帧，关键帧值支持单值和 `pre` / `post`。至少支持线性插值。按数值时间排序，拒绝非有限、重复等价时间和不支持的插值模式。保持首尾值、精确命中取 pre、越过分离帧取 post 起步。沿用 `AnimInstance.typedTime`，单帧表达式也按步求值。复用 `JSMolangValue` 求值，标量不做角度、坐标变换。
- 读到非有限的动态值时忽略该样本并提供限频诊断，禁止 NaN 进入混合。参与权重与目标权重钳制到 [0,1]。通用曲线允许其他有限值。曲线查询要能区分本步缺失和显式零，供调用方指定默认值。
- 旧 JSON 缺省字段可直接加载。保持原 Java 构造器签名可用，尤其是七参 `OBone`、三参 `OBoneAnimation`、四参 `OAnimation`。仅追加 Kotlin 默认参数不足以保留 Java 调用。测试普通 Codec 和 StreamCodec 往返，尤其是表达式与多时间点。核对实际网络消费路径，格式变化若进入线上载荷，按当前协议机制处理版本兼容。不要承诺未验证的跨版本二进制兼容。

### 4.3 混合规则

对每个标量通道单独计算。层内只统计声明该通道且当前片段权重大于零的样本。令 `S = Σ wᵢ`。若 S 为零，直接继承下层，否则取 `v = Σ(wᵢ × vᵢ) / S`，输出 `lerp(下层值, v, min(S, 1))`。按现有层顺序执行。关节底值取模型默认值，命名曲线取调用方默认值。首版将权重视作绝对标量，变换为 ADDITIVE 的层也按该规则覆盖标量。片段退出后自然回到下层。

同步修正 `AnimLayer` 的骨名缓存、层权重计算和层内变换分母。只有 `ik_weight` 的骨骼条目不参与位置、旋转、缩放混合。保留旧资源中没有新增字段的空骨骼条目原有行为，特别是 `AnimLayerBlendTest` 的覆盖。反过来，只有旋转的片段不得稀释关节权重。提供显式的变换贡献查询给下游，避免用 `bones.containsKey` 猜测。

例子中 `UpperBody` 的默认值 0.15，覆盖片段以 0.5 权重给出 0.7，混合结果应为 0.425。将覆盖值换成显式 0 时得到 0.075。删除轨道后回到 0.15。

## 5. 求解器选择与数值行为

### 5.1 共用输入和评价方式

先用本步基础姿态做 FK。位置目标按 `lerp(基础挂点位置, 请求位置, positionWeight)` 生成有效目标，朝向按最短弧 `slerp` 生成。省略或零权重的分量不施加约束。两者均关闭时该任务不接管任何轴。若所有任务都关闭，原样输出本步基础姿态，不投影、不修改动画。报告的收敛误差以有效目标为准。中间权重的目标也可能落在工作空间外，例如单铰链圆弧的弦上。

关节中间权重表达**偏离基础姿态的代价**。禁止只把每轮 CCD 修正量乘以权重，增加迭代次数会逐渐抵消这种做法。也不要在完整求解后逐关节乘一次权重，末端会偏离已解出的目标。首版可采用下面的无量纲评分作为实现起点。

```text
E = 位置误差平方 / L² + 朝向最短角误差平方 / π² + Σ λ(wᵢ) · Dᵢ²
λ(w) = k · (1 − w) / max(w, ε)        0 < w ≤ 1
```

L 取本步有效链长并设正下界。平移偏离量按 L 归一，旋转偏离量取相对基础姿态的最短角除以 π。对显式受限轴用其合法连续坐标算差。只加入启用的任务分量。零参与权重直接冻结局部自由度。k 为求解器内部的姿态偏好系数，先用冗余链测试选定并记录，无需暴露给内容作者。评分用于比较候选，成功与否仍看最终 FK 的位置和角度容差。无冗余的链可能需要在姿态偏好与末端精度间折中。

每次求解都要把合法基础姿态纳入候选，解析解和迭代解按相同规则比较。存在中间权重时，解析解也需与基础姿态及受限修正候选比较。可写轴先投影到合法区间，固定或冻结轴不由 IK 改写。若宿主给出的冻结值本身违反硬约束，返回输入无效，交由宿主修正。候选在容差内同分时优先符合显式 pole 的分支，再选更接近本步基础姿态的连续解。避免用上一帧的成功结果掩盖本步失败。

### 5.2 默认策略

| 结构或任务 | 内部处理 |
| --- | --- |
| 单个有效旋转轴或平移轴 | 轴向解析解。自由球关节单点指向可用最短弧并保留动画扭转 |
| 两段非零定长，近端可定向，中间关节能在给定平面内弯曲 | Two-Bone 解析解。若两侧都可行，以 pole、动画和上一有效弯曲平面决定连续分支 |
| 两段几何成立，实际约束更复杂 | Two-Bone 提供候选，恢复到实际关节坐标并投影，再用受限 CCD 修正。保留从基础姿态起步的候选 |
| 混合滑轨、多段受限链、末端朝向与位置联动 | 首版使用受限 CCD。自由长链也先走此路径 |
| 只要求朝向 | 使用挂点的完整局部旋转。可直接定向的末端优先解析，否则按朝向误差逐轴修正 |

以上策略在绑定时组合。已绑定的 Two-Bone 策略可包含受限修正步骤。若本步冻结了肩关节、某段瞬间缩为零或平面退化，只在允许的轴上做修正。求解器身份和已绑定路径保持稳定。需要指定肘膝弯曲一侧时提供 pole 点，不能借骨骼名称判断人体左右。

### 5.3 计算要点

1. **单轴。** 将枢轴指向末端与目标的向量投影到垂直于单位旋转轴 a 的平面上，记为 u、v。取 `atan2(a · (u × v), u · v)`。求落在合法区间内的等价角并比较端点。任一投影近零时，位置任务对该轴无信息。滑轨使用位置误差沿轴的投影，并按安装坐标的尺度换回局部位移。
2. **Two-Bone。** 以本步根、肘、末端挂点求长 a、b 和根到目标的距离 d。几何构造将 d 限在 `[|a−b|, a+b]`，最终误差仍对有效目标计算。余弦夹到 [−1,1]，平方根处理舍入，d 近零单独处理。显式 pole 有效时优先，退化时沿用上一有效平面，再取本步动画弯曲方向或确定性的正交轴。检查两侧候选的合法性。用相对基础姿态的最小摆动恢复旋转，保留未受约束的扭转。
3. **CCD。** 从末端向根逐自由度更新，按关节声明的旋转序重算每根轴在当前空间的方向与作用点。更新后再算下一个轴，禁止一轮内使用过期 FK。完整朝向目标要计入挂点旋转和绕骨长的扭转。可在单轴解析候选、朝向候选、区间端点与当前值之间做有界一维搜索，按 §5.1 比较。对有软偏好的轴要考虑区间内部折中值，仅缩小每轮步长不能实现持续偏好。
4. **停机和退化。** 容差、最大轮数、最小改进分别设置。先用米级样例的 1 mm、0.5°、最多 24 轮建立测试基准，后续据测量调整，不能把不同单位共用一个阈值。共线、反向、目标等于关节中心、不可达、限位卡死都要有限结束。每轮检查数值，保留最佳合法姿态。相同输入和初始状态可重复，避免随机扰动造成抖动。

### 5.4 将来接入 FABRIK 的条件

仅在有自由长链需求、并有同案对照时增加适配器。先确认 Caliko 的距离单位、上次目标缓存、退化向量归一化、每轮分配、根的移动和每步动画初值。相同末端目标配合新的基础姿态、pole 或权重也需要重新求解。位置解还原旋转时保留动画扭转，实际约束投影后再算 FK。适配器不支持的逐轴限位和滑轨继续交给已有策略。现有 `FabrikChain3D` 不作为 `Skeleton` 的存储结构。

## 6. 动画接入和线程约定

### 6.1 普通模型

在 `AnimController` 增加默认空的整姿态处理入口，例如 `PoseModifier`。每次读取到同一模型、同一代资源和同一子步的完整姿态后调用一次。IK 是该入口的一种使用方式，默认无需新建处理器链或事件总线。

```text
物理子步   推进各片段一次 → 混合各层变换和标量 → 得到本步完整基础姿态
           → 整姿态处理器 → FK / IK → 只写被修改的通道 → 发布完成的物理样本
主线程     读取最近的完整样本 → BonePose.setChanged → onBoneUpdate → 渲染插值
```

- IK 读本步局部动画增量。用 §2.3 组合初始旋转。不能拿上一主线程样本、渲染插值矩阵、上次 IK 输出作本步基础动画。已在上游做过一次的动画时间推进、关键帧表达式求值不能重复。
- 基线 `physTick` 先逐骨 `updateInternal` 再到 TODO。启用处理器时应先在实例工作区完成混合与求解，再提供一致的完整结果。主线程在发布期间读到的应当是同一代整帧。可采用有安全复用协议的整帧缓冲或短临界区，禁止持锁运行求解器和用户回调。物理侧的 `getPhysicsLocalTransform` 同步得到本步结果。
- `isPlayingAnim == false` 时仍允许纯程序目标。无片段时普通模型用绑定姿态，显式外部输入可替代它。最后一个目标撤销、权重归零或处理器解绑后，下个子步必须恢复干净基础姿态一次，随后才可早退。不要因无人播放让最后一帧修正永久残留。
- `CameraHelper.getLodLevel` 在服务端返回 0。客户端视觉任务可随现有 LOD 降频，但跳帧期间不能将上次 IK 结果再次累加。宿主若要求物理级更新，须能显式要求本步混合和目标处理，不依赖相机远近。保留时间推进、退出和 `speedChangeTime` 行为。
- 核对 `ModelPose.copyPhysicsAnimationFrom`、`copy` 和 `BonePose.copy`。复制基础动画与复制最终姿态的调用语义应写清。按名共享动画时保持固定骨和缺失骨清除规则。不要让同一目标被两边重复求解。若复用 `ModelPose.copy()`，先验证复制后 `bonePoses` 与 `bonePoseList` 的同名引用一致，基线实现只替换了映射。
- 模型更换、同索引资源重载、动画集替换时检查绑定身份。姿态与原始模型代际不匹配时跳过旧任务，按已有生命周期重新绑定。不能把运行时数据写入共享 `OBone`，也不能跨实例借用 `OBone.tmpM4` 作为求解工作区。
- 未启用处理器且无标量消费者的对象保持现有快路径，避免逐帧构建骨架、扫描全局目标、创建新集合。对外暴露按索引读取本步权重、查询命名曲线和变换贡献的轻量入口。装配方只读这些值也无需建立每个部件的 IK 实例。

### 6.2 装配宿主

Spark-Core 只提供手动构造和单步求解入口。独立部件先完成本步动画混合。装配宿主等所有部件就绪，按绑定将混合后的局部动画转换到逻辑关节，执行一次整机求解。最后各驱动读取同一份最终关节目标。不要在每个部件的 `PoseModifier` 中重解整机，也不用将求解结果反算回多个模型再采样一遍。

程序输入和求解工作区由同一物理线程拥有。跨线程更新目标使用宿主已有任务投递或不可变快照，绑定时复制参数。热路径只缓存当前实例的链、索引和工作区。不得在共享骨架定义里缓存上一角色的弯曲方向。

## 7. 下游接入参照与可移植样例

下列路径只供核对契约。Machine-Max 的 Java 包根为 `../Machine-Max/src/main/java/io/github/sweetzonzi/machine_max/`，ARMS-Core 的为 `../ARMS-Core/src/main/java/io/github/sweetzonzi/arms_core/`。Spark-Core 的测试使用内联小骨架和数值，不读取相邻仓库文件。

| 下游入口 | 后续接入要点 |
| --- | --- |
| MM `common/mech/subsystem/JointTargetSampler.java#locatorBoneChain`、`animatedLocator`、`sample` | 只取驱动端起始骨以内的动画，保留缩放、质心和安装帧换基。取 `locator.bone` 的混合后权重，不再向上找一层。锚点几何由实际安装决定 |
| MM `common/mech/subsystem/JointDriverSubsystem.java#onPostAnimationPhysicsTick`、`hasAnimationContribution` | 分离目标采集和最终执行。绑定可写轴看执行器配置和当前授权，纯动画弹簧也能驱动。仅有普通速度电机、未安装或已断开的轴不能自动获得 IK 权限。改用实际的姿态贡献与程序目标标记，保留既有片段退出和恢复预设语义 |
| MM `common/mech/vehicle/VehicleCore.java#prePhysicsTick`、AC `common/ArmsCore.java#prePhysicsTick` | 所有部件完成 `onPrePhysicsTick` 后、`postAnimationPhysicsTick` 前统一求解。增拆部件、断开、重新连接、换根时重建绑定，旧目标和缓存不得作用在新关节上 |
| AC `common/control/LocomotionAssembly.java#enqueue`、`JointTargetPose.java#compose` | 从任意端经过同一关节，找到实际持有目标的高级连接器。先对照现有目标 FK 的站高结果，再接足底修正。站高和锁脚互相依赖时明确根参考的采样时刻，避免同一步反复反馈 |

常规型左臂的装配路径为 `torso.chest → arm.upper_arm → arm.forearm → 握点`。肩驱动读取躯干部件的 `LeftArm`，肘驱动读取手臂部件的 `LeftForeArm`。两者可以共享模型资源但拥有独立姿态。肩骨初始角 −18° 与 socket 的 +18° 补偿不能省略。`LeftHandLocator` 是空骨骼名，使用其枢轴作为握点。模型里有手骨不意味着装配体有可驱动腕关节。

### 7.1 确定性的两段平面样例

数据来自 `../ARMS-Core/src/main/resources/spark_modules/arms_core.builtin/arms_core/` 下的 `models/part/regular.json`、`parts/regular_arm.json`、`connectors/ragdoll_left_shoulder.json` 和 `connectors/ragdoll_left_elbow.json`。只抽取骨长与 XR 数值构造二维测试。这个简化样例不代替真实的三轴安装帧测试。

- 在 XY 平面，肩位于原点，零角指向 −Y，正角朝 +X 转，旋转轴为 +Z。肘角是相对上臂的角。测试入口把下表的度转弧度。
- 上臂长 `a = (31.71208 − 25.77935) × 0.7 / 16 = 0.2595569375 m`，前臂至握点长 `b = (25.77935 − 19) × 0.7 / 16 = 0.2965965625 m`。
- 肩初值 22.7444°，范围 [−50°, 165°]。肘初值 65°，范围 [−3°, 145°]。两个参与权重和位置目标权重均为 1，不启用朝向目标。
- 参考 FK 为 `x = a sin(q₁) + b sin(q₁ + q₂)`，`y = −a cos(q₁) − b cos(q₁ + q₂)`。

| 目标 (x, y)，m | 可行肩角 | 可行肘角 | 检查重点 |
| --- | ---: | ---: | --- |
| (0.31, −0.20) | 4.26390° | 97.17828° | 正常前伸，最终 FK 命中 |
| (−0.18, 0.21) | 153.51427° | 120.80062° | 大幅转向，避免选中越限的另一支 |
| (0.10, −0.40) | −31.69585° | 84.53605° | 逐轴贪心迭代可能停在肘 −3°，存在合法解 |

默认组合策略须在三个样例中都满足 1 mm 且不越限，核对最终 FK 即可。单测中单独强制基础 CCD 时，第三例允许停滞，但不得虚报成功或几何不可达。若改进后的 CCD 能命中，也视为通过。另加独立三轴样例，肘轴依次取 XR [−3°, 145°]、YR [−80°, 85°]、ZR [−12°, 12°]，覆盖非共面目标、关节扭转和末端旋转偏置。

## 8. 实施顺序和验收

P0 至 P5 的交付情况见下表。实际测试入口、工作区的版本差异和未覆盖项见 §9.3。

| 阶段 | 工作范围 | 完成条件 |
| --- | --- | --- |
| [x] P0 基线与坐标 | 跑现有动画测试。写小型骨架和原模型对照夹具，记录坐标与旧 API 调用方式 | 可独立重算 §7.1 三组答案。非零父子枢轴、非零初始旋转、偏置 locator 和动画增量有参考结果 |
| [x] P1 骨架与 FK | `Skeleton` 构建、姿态、挂点、两侧 Frame、模型提取与索引 | `SkeletonFkTest`、`ModelSkeletonBindingTest` 通过。覆盖乱序输入、多根、同枢轴、分支、环拒绝、安装正反向、模型 FK 等价、两个实例互不影响 |
| [x] P2 任务与求解器 | 自动提链、关节约束、单关节、Two-Bone、CCD、统一结果、自动策略、权重与贡献 | `IKChainTest`、`IKSolverTest`、`IKWeightTest` 通过。覆盖 §7.1、旋转和滑移、朝向与位置联动、pole 连续性、预算及退化、独立双臂和冲突 |
| [x] P3 标量轨道 | 模型默认值、骨骼权重、命名曲线、Codec、层内及层间混合、旧构造器 | `IKChannelSamplingTest`、`IKChannelBlendTest` 及 Java 调用测试通过。覆盖 §4、真实模型加载路径、缺省、显式零、单帧表达式、时间排序、提前采样、循环接缝、交叉淡化和往返 |
| [x] P4 动画运行时 | 可空整姿态处理器、模型读写、纯程序更新、资源换代、跨线程发布 | `IKPoseModifierTest` 通过。用真实 `AnimController` 入口或其抽出的同一路径证明每步一次、无漂移、无上一代姿态泄漏。无 IK 模型保留原行为 |
| [x] P5 端到端交接 | 普通模型、独立装配输入各一条可运行用例，完整回归，记录接入方式和边界 | 普通模型从关键帧到最终 locator 可核验。Java 测试在无 `OModel` 的条件下构造带两侧安装帧的骨架、读入两处模拟部件姿态、求解并读取最终关节目标。只依赖本仓 |

### 8.1 必须覆盖的边界

- **FK 与坐标。** 比对原模型发布后的 `getSpaceBonePivotMatrix`、`getSpaceBoneLocatorMatrix`，在小型测试几何下，挂点位置误差控制在 1e−5 个模型单位内。增加非零旋转、平移共存的反向安装，以及大世界坐标先转局部的案例。禁用 IK 时原动画增量不做分解再编码。
- **退化与限位。** 完全伸直向内够、目标在根或肘、近 180° 反向、超最大长度和小于最小半径、无可写轴、空链、不合法变换、非有限目标。所有有效输出必须有限且满足约束。用预设合法关节姿态做 FK 再产生目标，避免靠求解器自身判定可达。
- **权重。** 同一关节在不同动作间变化，权重为零时局部姿态不变、子链仍可移动。用冗余链验证降低参与权重可减少该关节偏离基础姿态的量，增加迭代预算不应消除这种偏好。目标从 0 到 1 再到 0，验证落脚、摆腿和目标撤销。仅写权重的片段不得改变下层位置、旋转或缩放。
- **时序。** 同一目标重复多个子步无累积漂移。换基础姿态但目标不变必须重算。片段退出、无片段、纯程序驱动、处理器解绑、视觉 LOD 跳帧后恢复、物理级更新、同 ID 资源重载均无旧目标残留。用可控的两线程交错检查主线程看到的骨骼来自同一提交。
- **回归。** 保留 `AnimLayerBlendTest`、`OBoneAnimationSamplingTest`、`AnimControllerConcurrencyTest`、`AnimStateMachineExitRecycleTest` 及模型表面和贴花用例。可复用 `animation/anim/AnimTestSupport.kt` 的 `StubAnimatable`，其 `animLevel` 为 null。现有 `physTick` 的 LOD 分支会解引用世界，测试应抽取同一条可控调度路径或使用合适的有世界测试。

### 8.2 验证命令与交接

从 Spark-Core 根目录执行。先记录当前分支、工作区和基线。只运行本阶段已存在的测试过滤器。完整运行前查看 `build.gradle.kts` 的实际任务定义，默认 `test` 排除了 performance 标签。

```powershell
git status --short
.\gradlew.bat --offline test --tests "cn.solarmoon.spark_core.animation.*"
.\gradlew.bat --offline test --tests "cn.solarmoon.spark_core.animation.skeleton.*"
.\gradlew.bat --offline test
git diff --check
```

交接报告给出阶段、代码入口、通过和失败的命令、未验证项、三组样例的最终误差、未启用时的额外开销检查，以及一份 Kotlin 普通模型和一份 Java 手动骨架的用法。若遇基线故障，保留复现命令并区分本次变更影响。验收不要求发布 Maven Local、替换原生库或修改下游内容包。

按 [计划索引](../README.md) 的实现状态维护归档。部分能力进入实际路径后移至“进行中”，首版全部交付后移至“已实现”。同步修改文件头、相对链接与索引依据。§5.4 和下游独立任务不计入首版完成条件。

## 9. 接入示例和验证记录

### 9.1 普通模型

模型上有 `upper`、`lower` 两根骨骼和名为 `grip` 的 locator。把目标先换到模型空间。用例中的曲线 `plant` 缺省为 0，权重为零时由关键帧决定握点。绑定回调每次换模型、换动画集或换处理器时重建，内层回调只负责本次采样。

```kotlin
controller.poseModifier = IKPoseModifier { rig ->
    val hand = rig.bind(rig.skeleton.anchor("grip"), rig.skeleton.index("upper"))
    IKPoseModifier.Targets { frame ->
        rig.submit(hand, IKTarget(
            position = Vector3f(1.25f, 1f, 0f),
            positionWeight = frame.scalars.curve("plant"),
            pole = Vector3f(1f, 0f, 0f)
        ))
    }
}
```

- [端到端模型样例](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/anim/IKPoseModifierTest.kt) 包括动画 JSON、物理步、主线程发布和最终挂点断言。宿主已有 `physTick()` 和 `tick()` 时无需额外推进动画。需要逐物理步更新时设置 `controller.requireFullPose = true`。
- 提交时可查 `rig.basePose.anchor(hand.effector)` 获取本步混合后的原始挂点。此时基础 FK 已更新。处理器自动调用求解和回写，物理线程在 `physTick()` 返回后用 `model.pose.getPhysicsLocalTransform(name)` 读最终增量。`copyPhysicsAnimationFrom` 复制这份最终结果。
- 停止提交某个目标即可在下一次采样时撤销。将 `controller.poseModifier` 设为 `null` 时，即便无片段也会恢复一次基础姿态。`controller.hasTransformContribution(name)` 与 `controller.ikContribution(name)` 分别查询片段和 IK 的贡献。
- 模型默认用自由球关节。给 `IKPoseModifier` 传入按骨名索引的 `JointDefinition` 可以覆盖关节。模型覆盖支持带符号的主轴，旋转按 ZYX 顺序声明，限位针对初始角与动画增量之和。未声明的分量继续读动画。任意轴和其他旋转顺序使用手动骨架。

### 9.2 多部件宿主

[Java 装配示例](../../../src/test/java/cn/solarmoon/spark_core/animation/skeleton/ik/AssemblySkeletonTest.java) 不依赖模型和世界。下面的两个关节有各自的父侧和子侧安装帧。构造骨架和绑定任务只需做一次。

```java
var z = new Vector3f(0, 0, 1);
var shoulder = JointDefinition.of(new JointAxis(z, true, -1, 2));
var elbow = JointDefinition.of(new JointAxis(z, true, 0, 2.6f));
var skeleton = new Skeleton(List.of(
    new SkeletonNode("chest", -1, JointDefinition.FIXED),
    new SkeletonNode("arm", 0, shoulder,
        new Matrix4f().translation(.25f, 1, 0), new Matrix4f().translation(0, .1f, 0)),
    new SkeletonNode("forearm", 1, elbow,
        new Matrix4f().translation(0, -.2f, 0), new Matrix4f().translation(0, .15f, 0))
));
var rig = new SkeletonInstance(skeleton);
var grip = new SkeletonAnchor(2, new Matrix4f().translation(0, -.15f, 0));
var task = rig.bind(grip, skeleton.index("arm"));

// 每个物理子步，由宿主汇总两个部件的动画角度。
rig.beginStep();
var base = rig.getBasePose();
base.coordinates(1)[0] = -.2f;
base.compose(1);
base.coordinates(2)[0] = .8f;
base.compose(2);
rig.submit(task, new IKTarget(new Vector3f(.55f, .7f, 0)));
rig.solve();
var result = rig.result(task);
float elbowTarget = rig.getPose().coordinates(2)[0];
```

- 宿主按连接拓扑构造一棵或多棵树。各部件完成关键帧混合后，可用 `controller.ikWeight(locatorBoneName)` 取得含模型默认值的本步权重，填入 `rig.getIkWeights()[node]`。取目标权重时读 `controller.getScalars().curve(name)`。这两项均可单独使用。
- 上例求解后的肩、肘角分别约为 0 和 π/2。`rig.contributedAxes(node)` 的位 0 至 2 为局部 XYZ 平移，位 3 至 5 为局部 XYZ 旋转。斜轴会标记其非零分量。实际驱动读取连续坐标，并由宿主决定执行规则及释放时机。
- 结果复用到下次 `beginStep()`。先看 `result.getStatus()`，再查有效目标与原始目标各自的误差。停滞或用完预算时保留最佳合法姿态，调用方可以决定是否接受。多任务按提交次序检查写入及祖先依赖冲突。

### 9.3 验收记录

2026-12-20 从 Spark-Core 根目录离线运行。动画基线为 49 项。测试入口包括 [骨架 FK](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/skeleton/SkeletonFkTest.kt)、[模型换算](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/model/ModelSkeletonBindingTest.kt)、[求解](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/skeleton/ik/IKSolverTest.kt)、[权重](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/skeleton/ik/IKWeightTest.kt) 和 [标量轨道](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/anim/IKChannelSamplingTest.kt)。

| 命令或案例 | 结果 |
| --- | --- |
| `.\gradlew.bat --offline test --tests "cn.solarmoon.spark_core.animation.skeleton.*"` | 23 项通过，含 Java 手动装配 |
| `.\gradlew.bat --offline test --tests "cn.solarmoon.spark_core.animation.*"` | 95 项通过，含模型表面、贴花、状态机和并发回归 |
| `.\gradlew.bat --offline test check` | 306 项通过，无跳过。此次 Windows 多线程 DLL 解压到临时目录失败，加载器回退到了单线程 `bullet_dp` 23.1.0 |
| 首轮 `.\gradlew.bat --offline test` | 加载 `bullet_dpmt` 23.1.2，唯一失败为 `DoublePrecisionNativeTest` 第 38 行，Java 声明期望 23.1.0。工作区与基线提交的多线程 DLL 均含 23.1.2 标识。未改动原生库、版本声明或测试断言 |
| §7.1 三组肩肘位置样例 | 按表中顺序，最终 FK 误差各约 0.000033 mm，满足硬限位。三组都由 Two-Bone 候选命中，未消耗 CCD 轮次 |
| 三个球关节和偏移 0.2 m 的握点 | 固定握点在 (1, 1, 0) m，朝向绕 Z 从 1° 起每隔 3° 采样。120 项均满足 1 mm、0.5° 的联合容差，预算 24 轮 |

关节偏好系数 `k = 1`。冗余滑轨在 24 和 96 轮预算下都保留对基础姿态的偏好。混合位置与朝向或带软偏好的坐标更新使用黄金分割搜索细化角度。默认策略在绑定时选定。原有 Caliko 未接入首版。

未启用时按代码路径与回归用例检查开销。无片段且没有处理器和待释放工作区时直接返回。普通片段继续逐骨混合，不创建 IK 工作区。只有显式查询标量或安装处理器才采样标量。主线程统一发布后再回调。尚未测量实机帧耗或分配量。

保留旧 JSON 缺省行为与 Java 构造器。直接二进制流增加了权重和曲线字段，同版本往返已验证。当前包同步传递原始文件，未验证不同版本的直接流互读。未在游戏中接入 Machine-Max 或 ARMS-Core 的部件图、Bullet 电机和步态控制。

## 10. 逐链热启动试验

2026-12-20，以 `906aced1`（1.0.1052）为基线。实验改动独立于上述发布提交。继续由骨架所属线程同步求解，默认关闭热启动。

```kotlin
val hand = rig.bind(grip, shoulder)
hand.warmStart = true
// 瞬移、跟踪对象替换等不连续事件发生时调用 hand.clearHistory()
// 每步求解后可读 rig.result(hand).warmStarted
```

### 10.1 初值与失效

- `IKCorrections` 在首次需要记录修正时为绑定路径分配缓存。显式连续轴保存 `d = q解 − q动画`，自由球关节保存 `D = Q解 · inverse(Q动画)`。下一步用 `q新动画 + d` 或 `D · Q新动画` 重建候选。显式轴连续跟踪时另试一次 `2 d上步 − d前步`。基础动画、目标混合权重和迭代预算保持本步输入。
- 先比较基础姿态和几何候选。仍需迭代时才试热启动。重新投影限位、重算 FK，以 `sqrt((位置误差 / 链长)² + (角误差 / π)²)` 比较启用的任务分量。上步修正的当前误差范数大于 0.1 时放弃预测。入选初值的误差须小于 0.05 且低于当前最佳值的一半。阈值只用于初值筛选，最终达标仍按独立的位置及角度容差。
- 单关节策略、显式 pole、有中间参与权重的可动关节继续走原路径。任务中断、位置或旋转分量开关变化、可写轴变化都会阻止复用。任务中断也会让旧弯曲面失效。关闭开关丢弃关节修正，`clearHistory()` 同时清除弯曲面。
- 一次冷启动的合法候选即使尚未达标也可以尝试一次热启动。若热启动后仍未达标，下步重新从当前动画搜索。持续复用未收敛的结果曾在受限肘关节上将位置误差积累到约 25 mm。

### 10.2 对照结果

2026-12-20，Ryzen 9 7940HX、JDK 21.0.8、24 节点、重复使用绑定，单线程离线测量。除注明外预算均为 24 轮，容差 1 mm 和 0.5°。每组循环 128 步，在相同目标与基础动画上分别关闭和开启热启动。下表列第二圈达标数及预热后墙钟耗时，斜线左侧为关闭、右侧为开启。包含整份骨架的初始化、求解和 FK，未包含 Bullet 与碰撞查询。

| 场景 | 达标数 | 中位耗时 µs | P95 耗时 µs |
| --- | ---: | ---: | ---: |
| 肩肘 XYZ 六轴，连续追踪位置和朝向 | 51 / 128 | 248.8 / 28.3 | 296.2 / 69.6 |
| 同上，基础动画与目标只差几个度 | 128 / 128 | 87.7 / 9.0 | 133.9 / 12.1 |
| 六轴，只追位置 | 113 / 128 | 38.2 / 10.5 | 67.5 / 37.9 |
| 三球关节，带偏置的握点跟踪位置和朝向 | 128 / 128 | 127.7 / 53.6 | 173.3 / 74.2 |
| 2 条平面链加 2 条六轴链，共 512 次任务 | 358 / 512 | 482.9 / 59.4 | 554.1 / 125.5 |
| 六轴，每次跳过近半圈 | 51 / 51 | 248.3 / 253.5 | 275.1 / 305.4 |

六轴连续轨迹的平均迭代数从 21.67 降到 2.02。相同轨迹将预算降为 8 轮后，热启动组第一圈只命中 7 个，第二圈 68 个，故仍保留原预算。[自动化回归](../../../src/test/kotlin/cn/solarmoon/spark_core/animation/skeleton/ik/IKWarmStartTest.kt) 同时检查本步动画、硬限位、球关节扭转、失效条件和错误恢复，不断言具体墙钟时间。

扩大验证使用两批固定随机种子 447、29341，每批 9 组，每组 24 条轨迹，各 128 步。包括快慢、近远、动画变化、目标淡入淡出、随机跳变和只求位置。总计 55,296 对样本，关闭时达标 31,882 次，开启后 41,546 次。平均迭代约 15.92 / 8.37。新增命中 9,683 个，另有 19 个冷启动达标的样本在开启后失准，最大位置误差约 7.8 mm。热启动会改变受限关节选择的姿态分支，迭代预算内不保证逐个样本优于原解。优先试用连续跟踪场景，精确瞄准与频繁跳变场景保留关闭，按目标机体复测。
