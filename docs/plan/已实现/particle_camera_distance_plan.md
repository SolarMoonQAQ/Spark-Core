# 粒子与发射器的相机距离查询

**状态**　NeoForge 已实现。Forge 1.20.1 保留源码和测试，粒子和动画 MoLang 绑定层暂未编译。下文的客户端及构建验收均在 NeoForge 上完成。

## 目标与契约

为 MoLang 作者提供按距离控制出生率、尺寸和透明度的读数。距离取主相机到目标的世界空间直线距离，单位为格。查询可用 `query.` 或 `q.`，不做 FOV 修正。

| 查询 | 上下文和取值 |
| --- | --- |
| `query.distance_from_camera` | 遵循[基岩版发射器根节点语义](https://learn.microsoft.com/en-us/minecraft/creator/reference/content/molangreference/examples/molangconcepts/queryfunctions/query_distance_from_camera?view=minecraft-bedrock-stable)。普通动画上下文使用动画体位置，粒子上下文使用当前发射器原点。 |
| `query.particle_distance_from_camera` | Spark 扩展。在粒子出生和逐粒更新时取该粒子当前世界坐标，发射器级表达式没有当前粒子，返回 0。 |
| `query.camera_distance` | 已有动画查询保持兼容。 |

无客户端世界时返回 0。世界空间粒子脱离发射器，局部粒子随当前发射器位姿变换。出生阶段尚未转换到世界空间时使用该粒子的出生变换，含旋转、非均匀缩放和位移。查询在粒子 tick 求值，渲染帧不重算。

## 交付步骤

1. 在动画体和粒子上下文注册查询，使用公共相机快照。发射器持有自身上下文，每轮绑定位姿，每颗粒子求值期间绑定坐标来源，结束后释放。仅在表达式读取时计算距离。
2. 使用 MoLang 的数组颜色第四分量控制 `particles_blend`，例如 `math.clamp((q.particle_distance_from_camera - 0.5) / 2.5, 0, 1)`。不切换材质，不引入全局淡化，Cutout、加法混合和深度策略由材质决定。
3. 覆盖长短查询名、相机移动、世界和局部坐标、粒子间隔离、生命周期、无客户端和旧查询。先跑 Spark-Core 测试，再发布 2.1.4 到 Maven Local，供 Machine-Max 的地表扬尘联调。

## 验收结果

2.1.4 的 `build` 通过，448 项单测与 20 项服务端 GameTest 全部通过。`ParticleCameraDistanceTest` 中 5 项用例覆盖查询名、插值出生所用的局部变换、粒子槽位作用域、相机移动、零客户端世界与着色器输入。

在 Machine-Max 的开发客户端中，将发射器置于距相机 3 格处，沿同一方向给粒子 2 格局部偏移并施加两倍缩放。出生时两种空间的粒子距离均为 7 格。将发射器移至距相机 10 格处，根节点读数为 10，世界粒子读数约 7，局部粒子读数约 14。
