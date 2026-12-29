# Libbulletjme 双精度构建、旋转约束与 compound 接触容差

Spark-Core 随包提供 8 份单线程 Dp 库。基础版本为 Libbulletjme 23.2.0
（`f06cb29c87745558de04482e716a4aff7238807d`）。Windows、Linux、Android 和 macOS 使用
[Spark 分支 spark/23.2.0](https://github.com/Sweetzonzi/Libbulletjme/tree/spark/23.2.0)，
构建输入锁定在 [libbulletjme.commit](libbulletjme.commit)。发布资源只从
`src/main/resources/natives/bullet_dp/` 加载。缺少架构或 JNI 实测为单精度会中止加载。
Android 与 Pojav 先按 Android 宿主识别，再选 NDK ABI，避免把自报 Linux 的 OpenJDK 引向 glibc 库。
临时缓存按平台、架构与库内容的 SHA-256 分目录。不同游戏进程可以同时加载同名、不同内容的 Bullet DLL。

| 平台 | 架构 | 来源 | 验证 |
| --- | --- | --- | --- |
| Windows | x86_64 | MSVC，接触补丁和旋转 ABI 2 | JDK 21 两项物理回归 |
| Linux | x86_64 | Clang 18，接触补丁和旋转 ABI 2 | glibc 2.28 加载和 Ubuntu 24.04 JDK 21 两项物理回归 |
| Linux | arm64 | 同一工具链交叉编译，接触补丁和旋转 ABI 2 | QEMU 用户态加载，尚未真机运行 |
| Android | arm64-v8a、armeabi-v7a、x86_64 | NDK r30，接触补丁和旋转 ABI 2 | JNI 导出和精度函数静态检查，尚未真机运行 |
| macOS | x86_64、arm64 | Intel 用 Apple Clang，ARM64 用 Zig 交叉编译。均含接触补丁和旋转 ABI 2 | Intel 在原生 JVM 通过两项物理回归。ARM64 通过 Mach-O、签名页及 QEMU 指令检查，待 Apple Silicon 实测 |

[清单](bullet-dp.sha256)以资源目录为基准，记录全部 8 个文件的 SHA-256。普通 Gradle 构建复用随包库。
本地重建时用同级的 Libbulletjme 仓库或设置 `LBJ_ROOT`。Windows 和 WSL 构建脚本用 `git archive` 提取固定提交，
该提交已包含[接触补丁](libbulletjme-compound-contact-tolerance.patch)，无需再应用。
在 Libbulletjme 仓库用 `git fetch https://github.com/Sweetzonzi/Libbulletjme.git refs/heads/spark/23.2.0`
获取该分支，再用 `git cat-file -e <锁定的提交>` 确认对象存在。本地重建 Windows、Linux、Android 库时无需切换分支。

## 在 WSL2 或 Linux 重建

编译宿主为 x86-64 Linux。本机用 Ubuntu 24.04。临时源码目录在脚本退出时清理。
从 Spark-Core 根目录打开 PowerShell，按需要选一条。直接在 Linux 运行时去掉 `wsl.exe -d Ubuntu --`。

~~~powershell
wsl.exe -d Ubuntu -- bash tools/native/build-bullet-dp.sh linux
wsl.exe -d Ubuntu -- bash tools/native/build-bullet-dp.sh android
wsl.exe -d Ubuntu -- bash tools/native/build-bullet-dp.sh all --install
.\gradlew.bat --offline check
~~~

- `linux` 构建两个服务器架构。可只选 `linux-x86_64` 或 `linux-arm64`。`all` 构建 Linux 和 Android 共五份库。
- 不带 `--install` 只写入 `build/bullet-dp/`，可用 `OUT_DIR` 指定其他暂存目录。带此参数会在本次所有目标通过检查后更新相应资源、许可文件和清单的对应行。不会发布 Maven 制品。提交前检查二进制与清单的差异。
- 需 Bash、git、tar、curl、dpkg-deb、readelf 及 GNU 命令行工具。Ubuntu 24.04 缺少编译器、JDK 头文件、unzip 或 QEMU 时，脚本按本机 APT 索引下载缺少的包并核对哈希。其他发行版请先备好工具。默认并行度为 6，可设 `JOBS`。
- [Linux 工具链](linux-sysroot.sh)将 [Debian 10.13 归档](https://www.debian.org/distrib/archive)的 7 个包按架构解到独立 sysroot。版本与 SHA-256 见[清单](linux-buster.sha256)。使用 Clang、LLD、glibc 2.28 和 GCC 8 的 C++ 头文件及运行库。旧版库只在构建和加载验证中使用，服务器继续使用自己的系统库。
- Linux 的[加载检查](check-linux.c)使用目标的 glibc 2.28 动态加载器，立即解析动态符号并检查双精度与单线程标志。ARM64 在 QEMU 下执行。当前 Linux 两份文件的最高依赖为 GLIBC_2.17、GLIBCXX_3.4.22 和 CXXABI_1.3.11。验收下限取实际加载过的 glibc 2.28。尚未验证 glibc 2.17 和 musl。
- Android 固定 NDK 30.0.16248370、API 24、Release、静态 libc++。优先用 `ANDROID_NDK_ROOT` 或 `ANDROID_HOME/ndk/30.0.16248370`。未提供时下载并校验 Linux 版 NDK r30。默认 WSL 缓存在 `~/.cache/spark-core/`，含 Linux 工具和 NDK 压缩包约 859 MiB。无需 sudo。Android 的 64 位构件 LOAD 段对齐为 16 KiB。
- 脚本校验五份 ELF 的 1068 个 JNI 导出名，其中 1064 个来自上游，4 个来自旋转图。Android 还逐 ABI 检查精度查询的返回常量。发布前应在真机验证 Pojav 装载、双精度位置往返、接触回调和台阶场景。Clang 对上游 btCollisionWorld.cpp 第 1139 行的 m_callbacks 初始化发出警告，接触补丁未改该处。

## 回归检查

`checkBulletNatives` 校验成品 JAR 的平台集合和逐文件哈希。`checkBulletContact` 验证版本、精度、求解线程模式、近接触支撑和分离阈值。`checkBulletRotary` 验证拆装、跨岛故障隔离、单轮接触反拖、双流、多源汇合、独立制动和限矩。三项均接入 `check`。物理回归在 Windows x86-64、Linux x86-64 与 ARM64、macOS Intel 与 Apple Silicon 宿主上以独立 JVM 执行。

## 旋转约束的 Java 接口

[RotaryGraph](../../src/main/java/com/jme3/bullet/RotaryGraph.java) 属于物理线程。先检查
`RotaryGraph.isSupported(space)`。只有带扩展的单线程双精度顺序冲量求解器支持安装。
使用同一求解岛内的动态刚体，角系数均为 1。滚动轴必须自由，关闭该轴的电机、弹簧和限位。

```java
var rotor = new RotaryGraph.Rotor(0.30, 0.0);
var b = new RotaryGraph.Builder();
var engine = b.absoluteRotor(rotor, chassis);
var l = b.axle(leftJoint, 0, 1);
var r = b.axle(rightJoint, 0, 1);
var clutch = b.clutch(engine.times(1), l.times(-0.5), r.times(-0.5));
var graph = b.attach(space);
graph.ratio(clutch, 4);
// 每个 prePhysicsTick 写入本子步控制量
graph.torque(engine, 100);
graph.capacity(clutch, 380);
// physicsTick 收到本子步结果
if (graph.status() == RotaryGraph.Status.SOLVED) {
    double transmitted = graph.multiplier(clutch);
    double leftImpulse = graph.impulse(l);
    double angularVelocity = graph.omega(engine);
}
```

速比持续生效，源矩和容量每步默认零。给定速度行 C 和行冲量 p，图对端口交付 `−Cᵀp`。
`Rotor(inertia, angularVelocity)` 接收极转动惯量（kg·m²）和带符号绝对角速度（rad/s）。
旋转 ABI 2 的输入和输出均传递角速度。`absoluteOmega()` 返回本体角速度，`momentum()` 和
`kineticEnergy()` 按需计算。每步可用 `inertia × Δω = torque × dt + graph.impulse(engine)` 核算冲量。

- `absoluteRotor(rotor, chassis)` 直接以绝对轴速参与约束。刚体用于选择求解岛和唤醒，源轴冲量只改变转子速度。
- `rotor(rotor, housing, x, y, z)` 使用安装体局部单位轴。端速扣除安装体在该轴的角速度，源矩和端口冲量均给安装体等大反作用。
- `axle(joint, axis, sign)` 取关节两端的相对角速度，向两侧刚体施加反向冲量。

图在首轮接触前给出驱动冲量，每轮接触后更新累计解，按差值施加。迭代次数有限时需要同时观察地面滑移与行残差。
每图最多 128 个端口、128 行。用 `RotaryGraph.replace` 批量拆分或合并，并把同一 `Rotor` 交给后继图。
单图可用 `close()` 注销。读取非成功结果会抛异常。完整可执行示例见 [RotaryGraphRepro.java](RotaryGraphRepro.java)。

## 问题

Bullet 的 compound 碰撞算法在调用任何窄相算法之前，先逐对检查子形状 AABB。凸形体的 AABB
紧贴几何（球的 margin 就是半径，盒的 margin 计入核心尺寸），所以这道检查的容差恰好是零：
只要两个子形状的 AABB 分开哪怕 1 µm，整对子形状就被跳过，既不会创建 manifold，也不会执行
窄相。外层 broadphase 与 `btCollisionDispatcher::getNewManifold` 接受的近接触范围更大，
与这道内层检查不一致，于是外层已经接受的近接触会被内层提前排除。

这个不一致在「轻轮 + 大静载」的载具上会被放大：轮子（球 + 柱 compound）与地形 section
（方块 compound）两侧都是 compound，任何正间隙都会丢掉支撑。台架实测（50 kg 轮、12.5 kN
预载、10 ms 子步、摩擦与恢复系数为 0）：裸球在 1 µm 间隙下仍有一个接触点、129.9 N·s 支撑
冲量，轮子几乎不动；把同一颗球包进 compound，同一间隙下接触点变成 0、冲量 0，轮子整个子步
自由落体，步末速度 −2.5981 m/s。

一次空档的代价是「这一步的支撑全部消失」，而不是此后连续自由落体：间隙重新落进窄相接受的
窗口，接触就恢复，只是那一步已经积了 2.5981 m/s。以 40 mm 起跳为例，第二个子步带着
189.71 N·s 冲量落地，步末速度从 −2.5981 回升到 −1.4019。

## 接触容差不是 2 cm

`gContactBreakingThreshold`（0.02）只是全局基准，成对阈值由
`btCollisionDispatcher::getNewManifold` 按形状缩放，`btCollisionShape::getContactBreakingThreshold`
即该缩放的实现：

```
getContactBreakingThreshold(default) = getAngularMotionDisc() * default
contactBreakingThreshold            = min(shape0->getContactBreakingThreshold(gContactBreakingThreshold),
                                          shape1->getContactBreakingThreshold(gContactBreakingThreshold))
disc(shape)                         = 形状包围球半径 + 球心偏移（btCollisionShape::getAngularMotionDisc）
```

`btCollisionDispatcher` 的构造函数里这段以 `CD_USE_RELATIVE_CONTACT_BREAKING_THRESHOLD` 为条件，
该 flag 属于 `m_dispatcherFlags` 的默认值，因此默认启用。

对这颗半径 0.84375 m 的轮胎球，AABB 是 2r 立方体，包围球半径取对角线的一半：

```
disc = 0.84375 × √3 = 1.461 m  →  阈值 = 1.461 × 0.02 = 29.2 mm
```

成对阈值取参与接触的两个**物体级**形状（整个 compound，而不是它的某个子形状）的 disc 最小值。
地形 section 的 compound 比这颗球大得多，`min` 取到球的 1.461，所以成对阈值就是 29.2 mm。
按固定 2 cm 加扩展仍会漏掉 20～29.2 mm 这一段：裸球在这一段有接触、能传 24.9 N·s 的支撑
冲量，compound 一个点都没有。**补丁因此按物体级形状计算成对阈值，而不是用全局常量。**

按子形状计算会把窗口压到 17.3 mm（`min(球的 1.461, 1 m 方块的 0.866) × 0.02`），20～29.2 mm
这一段照样丢。地表由许多小方块拼成时（真实地形就是），子形状与物体级形状的差别会实际出现，
台架用「256 个 1 m 方块拼成的地面」复现过。

## 补丁内容

[libbulletjme-compound-contact-tolerance.patch](libbulletjme-compound-contact-tolerance.patch)
改动两个文件、六处 culling 点：

| 文件 | 位置 | 用途 |
| --- | --- | --- |
| `btCompoundCollisionAlgorithm.cpp` | `ProcessChildShape` | 单个子形状对另一刚体的 AABB 检查 |
| 同上 | `processCollision` 的树裁剪 | 按 compound 局部空间整体裁剪子形状 |
| 同上 | `processCollision` 的清理循环 | AABB 分离即销毁子算法（连带释放 manifold） |
| `btCompoundCompoundCollisionAlgorithm.cpp` | `btCompoundCompoundLeafCallback::Process` | 子形状对子形状的 AABB 检查 |
| 同上 | `MycollideTT` 调用 | DBVT 树遍历阈值 |
| 同上 | `processCollision` 的清理循环 | 同上，成对销毁 |

共同写法是把额外扩展从 `m_resultOut->m_closestPointDistanceThreshold` 改成
`m_resultOut->m_closestPointDistanceThreshold + btPairContactTolerance(shapeA, shapeB)`，
`btPairContactTolerance` 就是上面那条成对阈值公式，与窄相接受的接触容差一致。

在单层 compound 布局下，六处传入的 `shapeA` / `shapeB` 都是**物体级**根形状：本侧是根
compound（`compoundShape`、`m_compoundColObjWrap->getCollisionShape()`），对方是根形状；
compound-compound 路径是两侧的根 compound。传子形状会把窗口压到 17.3 mm，见上一节。嵌套
compound 时 wrapper 的 `getCollisionShape()` 可能是子 compound，补丁不保证这一情形。

它不能改用 `m_resultOut->getPersistentManifold()->getContactBreakingThreshold()`：
`btCompoundCollisionAlgorithm` 自身不持有 manifold（`m_sharedManifold` 通常为空，manifold
由子算法各自持有）；`resultOut` 在第一个子形状处理前通常没有 manifold，处理过其他子形状后则
可能还挂着上一对的 manifold，因此不能保证拿到当前子形状对的有效阈值。退回全局常量 2 cm
同样会漏掉 20–29.2 mm。

`m_closestPointDistanceThreshold` 本身保持为 0：它大于 0 时两个 compound 算法都会切到
`BT_CLOSEST_POINT_ALGORITHMS` 并在每步结束后销毁子算法与 manifold，缓存生命周期随之改变。
补丁只加扩展量，不动这个开关。

## Windows 构建

```powershell
.\tools\native\build-bullet-dp.ps1
.\tools\native\build-bullet-dp.ps1 -Install
.\gradlew.bat --offline check
```

在 Spark-Core 根目录运行，设置 JDK 21 的 `JAVA_HOME`。无参数时只在 `build/bullet-dp/` 下构建并运行两项物理回归。
`-Install` 在验证通过后写入 Windows 资源和哈希。底层编译由 `build-libbulletjme-dp.bat` 执行。

（同目录的 `build-libbulletjme-dpmt.bat` 保留供参考；因上游 Libbulletjme `DpMt` 在
`jmeFilterCallback::needBroadphaseCollision` 中无锁读写共享 `m_pAttachEnv` 存在 OpenMP JNI 竞态，
当前 `NativeLoader` 在 Windows / Linux 上统一加载单线程 `bullet_dp`。）

脚本用 `VsDevCmd.bat` 启动一个带 MSVC 环境的 shell，再直驱 `javac -h` / `cl` / `link`。
官方指南里的 `./gradlew build` 走 Gradle 的 `cpp` 插件，该插件靠 `vswhere.exe` 或 VS 注册表
定位工具链；目标机器上两者都不存在，因此改走这条不依赖 Gradle 探测的路径。在工具链能被
Gradle 正常定位的机器上，`./gradlew -Ptarget=Windows64 -Pflavor=Dp -Pbt=Release
bulletjmeWindows64ReleaseDpSharedLibrary` 与脚本等价。

物理热点测量用的 Quickprof 构建在命令末尾加 `quickprof`（定义 `BT_ENABLE_PROFILE`）。它是
临时实验构件，建议输出到 `tools/native/quickprof/`：该目录已加入 `.gitignore`，不在任何
sourceSet 或打包资源内，`physicsMeasurementTest` 默认从这里加载
`windows/x86_64/bulletjme.dll`；也可以用 `-PphysicsMeasurementNative=<路径>` 指向 `build/`
等其他位置。**不要**用它覆盖下文安装章节里的发布 DLL。发布 DLL 的版本、字节数与 SHA256
以[随包清单](bullet-dp.sha256)为准。

手工构建 Quickprof 时，将包含接触和旋转求解代码的固定提交解包到独立目录，传给批处理。
正式构建使用 PowerShell 脚本从同一提交提取源码。

| 参数 | 值 | 理由 |
| --- | --- | --- |
| `/MT` | 静态 CRT | 单线程 `Dp` DLL 只导入 `WS2_32`、`KERNEL32`；`/MD` 会额外引入 `MSVCP140`/`VCRUNTIME140` |
| `/O2 /Ob3` | Release | 与 `build.gradle` 的 Release 分支一致 |
| `/D BT_USE_DOUBLE_PRECISION` | 双精度 | Dp flavor（不传 `/openmp`、`/D BT_THREADSAFE`、`/D BT_USE_OPENMP`） |
| `javac -h` | 生成 JNI 头 | `src/main/native/glue` 依赖 `com_jme3_bullet_*.h` |

## 更新与退场

升级 Libbulletjme 时，在分支合入上游修订并保留旋转求解扩展，同步 Java 声明和 JNI 头，
更新固定提交，分平台重建。上游合入等价接触修正后，先用独立探针复验所有平台，
确认阈值、支撑和跨步接触均符合预期，再去掉本地接触补丁。保留成品清单和两项物理回归。

## 消费方必须配合的部分

原生只保证「近接触不会被提前排除」。游戏层若在回调里按高度场判据否决这些点，原生补丁的
效果会被整个抵消：球面与地面相差 1 µm 时，高度场读数就已经是「未侵入」，而支撑力正是靠这段
近接触间隙传递的。实测（同一颗球、12.5 kN 预载、10 ms 子步）：

| 1 微米间隙 | 第一步支撑冲量 | 第一步末向下速度 | 下一步冲量 |
| --- | ---: | ---: | ---: |
| 原生补丁直接求解 | 129.9 N·s | 0.0001 m/s | 129.9 N·s |
| 加上「高度场未侵入即拒绝」 | **0** | **2.5981 m/s** | **285.79 N·s** |
| 加上「未侵入即禁用（distance1=5000）」 | **0** | **2.5981 m/s** | **285.79 N·s** |

承载面（法线竖直分量 ≥ 0.7）一律保留，只有台阶立面、墙这类竖直面允许被丢弃；上表后两行丢掉的正是
承载面。

### 分离点会带着棱上的法线进来

补丁把子形状的窗口放开到成对阈值之后，进入窄相的不只是贴着的点，还有一批 `distance1 > 0` 的未接触
点。它们的法线来自窄相找到的那一对最近特征：地形由盒拼成，球压过邻块棱线时，最近点落在盒子的**棱**
上而不是面内，「棱→球心」就是法线方向，于是平地接缝上也会读到一条几乎竖直、却带 0.38 横向分量的
法线（`|n.y| ≈ 0.92`）。两侧柱顶等高时这是幻觉——真实的最近特征在盒面内部，法线本该竖直。Bullet
自带 `btInternalEdgeUtility` 处理三角网上的同一件事（法线换成面法线、接触点挪进面内），盒拼出来的
地形没有对应工具。

求解器不跳过这些点，支撑力正是靠它们穿过间隙传出去：速度约束对正距离点扣掉的容许接近量是
`distance1 / dt`（8 mm 间隙、10 ms 子步约 0.8 m/s），更快的接近速度照样被抵消。同一条性质也让歪
法线有了后果——约束算的是**接触点**的速度 `v + ω × r`，作用点落在棱线上、离形心 5–12 cm 时，
`ω × r` 有沿法线的分量：自转 176 rad/s 时是 9–21 m/s。求解器把这个并不存在的接近速度当真，沿法线
给冲量，轮子被弹起来。

处置分两种，取决于对方刚体会不会自转：

| 对方刚体 | 处置 | 实测（最坏相位） |
| --- | --- | --- |
| 锁转（ω = 0） | 法线改竖直，距离与接触点不动 | 6 m/s 抬升 0.0426 → 0.0024 m；24 m/s 抬升 0.5622 → 0.0000 m |
| 自转 176 rad/s | 法线改竖直，分离点的作用点挪到形心正下方 | 单子步竖直速度 +28.2 → +0.155 m/s；实机突增 36 → 0 |

自转那一行的实机读数取自中位车速 58.8 m/s、598 次跨缝的一轮：单子步竖直速度的突增（`Δv_y > 6 m/s`）
36 次 → 0 次，峰值 +15.96 → +0.097 m/s。

锁转体的 `ω × r` 恒为零，力臂进不了求解器，换法线就够。有自转时 `ω × r` 的竖直分量就是被弹起来的
那一份，作用点必须一起挪到形心——两侧等高时这等效于把那张平面当成无限平面取接触点，法向约束与承
载都保留。

消费方要记住两条：

1. **朝上又带着正距离的法线先当可疑。** 实测的斜法线在 `|n.y| ≈ 0.92`，不要拿它算坡度、攀爬面或
   承载判据；方块地形的真实面接触，法线贴着世界轴。
2. **不要整条丢掉。** 丢掉等于把那段间隙的支撑一起丢掉（上面的实测表后两行：那颗球第一步即 0 冲量、
   2.5981 m/s 向下速度；接缝处实测沉降 26 mm）。保留距离、只换法线是安全的下限；只有对方会自转时，
   才需要同时挪作用点。

只在两侧等高时归轴：台阶与悬崖两侧不同高，那里的斜法线是真实几何，归轴会把它抹掉，攀爬与落地都要
靠它。

这些点是窄相与 dispatcher 阈值的产物，补丁只决定它们能不能走到窄相：上游修好 culling 之后，盒拼
的地形照样会在 29.2 mm 以内报出正距离点。因此这一节属于长期约束，不随补丁退场。

## 验证

下表是成对阈值两侧的读数（接触点数与第一步支撑冲量），第一列是初始间隙：

| 初始间隙 | 裸形状 | 任一侧 compound（固定 2 cm 扩展） | 任一侧 compound（按形状计算） |
| ---: | --- | --- | --- |
| −1 µm | 1 点，129.9 | 1 点，129.9 | 1 点，129.9 |
| 0 | 1 点，129.9 | 1 点，129.9 | 1 点，129.9 |
| +1 µm | 1 点，129.9 | 1 点，129.9 | 1 点，129.9 |
| +10 mm | 1 点，79.9 | 1 点，79.9 | 1 点，79.9 |
| +20 mm | 1 点，29.9 | **0 点，无 manifold** | 1 点，29.9 |
| +21 mm | 1 点，24.9 | **0 点** | 1 点，24.9 |
| +25 mm | 1 点，4.9 | **0 点** | 1 点，4.9 |
| +29 mm | 1 点，0.0（有接触无载荷） | **0 点** | 1 点，0.0 |
| +35 mm | 0 点 | 0 点 | 0 点 |
| +40 mm | 0 点 | 0 点 | 0 点 |

表中的单点读数对应整块盒形地面。验证轮子是否受包装影响时，必须在同一种地面上比较。
当前台架的球心正对 4 个小盒的接缝。Linux x86-64 实测，1 µm 时整块地面有 1 点、129.90 N·s，
拼块地面有 4 点、121.53 N·s。两种地面各自的裸轮和复合轮读数一致。25 mm 时拼块仍可有接触点而支撑为零。

[NearContactRepro.java](NearContactRepro.java) 是独立探针，只依赖 Libbulletjme，
不依赖模组、Gradle 或测试框架（需要 JDK 17+，代码用了 record）。它把「裸球 / compound 球」与
「单盒地面 / 256 个小盒拼成的地面」两两组合各扫一遍，`-Dmm.native=<path>` 指定要测的构件：

```bash
javac -cp Libbulletjme.jar NearContactRepro.java
java -cp "Libbulletjme.jar;." -Dmm.native=C:\path\to\bulletjme.dll NearContactRepro   # Windows
java -cp "Libbulletjme.jar:." -Dmm.native=/path/to/libbulletjme.so  NearContactRepro   # Linux, macOS
```

出厂构件与打过本补丁的构件各跑一次，就能看到 `+1 µm` 那一行从「0 点、−2.5981 m/s」变成
「1 点、129.9 N·s、−0.0001 m/s」。两份构件都如实报出自己那一组读数，所以这同时是「当前加载的是
哪一份二进制」的判据。

## 上游

[upstream-issue.md](upstream-issue.md) 是给 Libbulletjme 的 issue 草稿，含最小复现与数值表；
补丁正文以折叠块嵌在「建议修法」一节，整篇可以直接贴进 issue，不需要外链。
草稿里的建议修法与本地补丁等价。

## macOS 构建

推送 `spark/23.2.0` 分支时，[专用工作流](https://github.com/Sweetzonzi/Libbulletjme/blob/403e4001f0debab1e2c3807c08cf52d28cffe026/.github/workflows/spark-macos.yml)
分别在 Apple Silicon 和 Intel 宿主执行[构建脚本](https://github.com/Sweetzonzi/Libbulletjme/blob/403e4001f0debab1e2c3807c08cf52d28cffe026/spark/macos/build.sh)。
每台主机用 Xcode、JDK 21 和本机架构编译单线程双精度动态库，部署目标为 macOS 11.0。
脚本执行 ad hoc 签名并验证签名、架构和全部 1068 个 JNI 导出名，再运行近接触与旋转约束回归。
每个通过测试的任务保存一份构件，内含动态库、提交号与 SHA-256，有效期 14 天。

更新原生库时，先确认分支内 `spark/macos/` 的两份 Java 台架与本目录同名文件一致。
将 [libbulletjme.commit](libbulletjme.commit) 锁定到已验证的提交。在 Spark-Core 根目录用已登录的
GitHub CLI 和 PowerShell 运行[导入脚本](import-macos-dp.ps1)。下例使用[本次构建](https://github.com/Sweetzonzi/Libbulletjme/actions/runs/52511686507)。

~~~powershell
.\tools\native\import-macos-dp.ps1 -RunId 52511686507 -Architecture x86_64 -Install
.\gradlew.bat --offline check
~~~

脚本核对仓库、分支、工作流、提交、任务结果、Mach-O 架构与校验和。默认校验两份构件，全部通过才写盘。
可用 `-Architecture arm64` 或 `-Architecture x86_64` 单独导入已验证的架构。
省略 `-Install` 时仅暂存到 `build/bullet-dp/`。导入时仅更新所选架构的 `macos/<arch>/libbulletjme.dylib` 和清单对应行。
在 Mac 上复现构建时，检出锁定的 Libbulletjme 提交，执行 `bash spark/macos/build.sh`。
产物在 `build/spark-macos/<arch>/`。Spark-Core 的 `./gradlew --offline check` 校验随包库。

### Apple Silicon 的交叉构件

本次 macOS ARM64 任务因 GitHub 宿主容量不足，排队超时。随包 ARM64 库取自相同源码，
使用 Zig 0.14.1 和 JDK 21 头文件在 Linux x86_64 上交叉编译，目标 `aarch64-macos.11.0`，
静态链接 libc++。两次编译得到相同的 SHA-256。已检查 Mach-O、全部 JNI 导出与 ad hoc 签名的 213 个代码页。
在 QEMU 中用最小测试对象执行该库的 ARM64 指令，验证版本、双精度、单线程、ABI 0 和 2 及 JNI 空参数处理。
直接调用 `Graph::update` 的 512 组三转子双约束用例通过解析解、能量与收敛检查。
仍需在 Apple Silicon 上验证 dyld 加载、JVM 对接以及完整的接触与动力图回归。

在 Ubuntu 24.04 x86_64 或 WSL2，从 Spark-Core 根目录执行[交叉构建脚本](build-macos-arm64.sh)。
需安装前文 Linux 构建的基础工具、Python 3 和 xz。首次构建将 Zig 下载到用户缓存并验证 SHA-256。

~~~bash
bash tools/native/build-macos-arm64.sh
bash tools/native/build-macos-arm64.sh --install
~~~

首条命令只写入 `build/bullet-dp/`。带 `--install` 时，[静态检查](check-macos-arm64.py)通过后，
脚本安装 ARM64 动态库、对应校验和与 [macOS-arm64-NOTICE.txt](../../src/main/resources/META-INF/licenses/macOS-arm64-NOTICE.txt)。
脚本不运行 QEMU 或 macOS 回归。QEMU 指令测试针对本次构件，代码布局随链接结果变化。
原生任务通过后，用上文导入脚本和该次运行编号指定 `-Architecture arm64 -Install`，
再执行 `check`。原生构件使用系统 libc++，导入脚本保留交叉构建的许可说明。
