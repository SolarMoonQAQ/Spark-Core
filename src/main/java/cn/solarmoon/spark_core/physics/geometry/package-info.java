/**
 * 履带与轮组纯二维几何（Spark-Core 公共物理基础设施，Phase 1 首批）。
 *
 * <p>本包包含五个来自 Machine-Max {@code util/geometry} 的类（基线提交 {@code e2efdfbd}）：
 * {@link cn.solarmoon.spark_core.physics.geometry.Vec2}、{@link cn.solarmoon.spark_core.physics.geometry.Circle2D}、
 * {@link cn.solarmoon.spark_core.physics.geometry.ConvexHull2D}、{@link cn.solarmoon.spark_core.physics.geometry.BeltPath2D}
 * 以及包私有的 {@link cn.solarmoon.spark_core.physics.geometry.OrderedBeltSolver}。本副本只做包名与 Java 17
 * 机械替换，算法、公开 API、容差、异常语义与包内可见性保持不变；不依赖 Minecraft、JME、JOML 或任何
 * 渲染、日志、配置设施，服务端物理与客户端渲染可共用。</p>
 *
 * <p><b>“不依赖 Minecraft”只是边界与数值属性，不是测试加载限制：</b>普通 JUnit 使用模组测试
 * classpath，可以实例化不触发注册表/Bootstrap 的 Minecraft 轻量数据类。独立 {@code Vec2} 经
 * 2026-12-22 复核保留，原因是履带几何依赖双精度、完整二维运算和不可变 record 值语义；Minecraft
 * 1.20.1 的 {@code Vec2} 是 float 且缺少这些运算与值语义（详见 {@code Vec2} 类注释）。不要用
 * MC/JME/JOML 向量替换本包类型；模组适配层按需转换。</p>
 *
 * <h2>维护约定</h2>
 * <ul>
 *   <li>MM 原副本保留；Machine-Max 与 Spark-Core 共享 34 个原用例的 {@code BeltPath2DTest} 作为行为
 *       契约，修改算法或容差时请同步核对 MM，避免漂移。Spark-Core 新增的契约/随机轮组/Java17 等
 *       补充测试仅存在于 Spark-Core，不随迁到 MM，也不改变这 34 个原用例的共享基线。待 SBW/MM 都
 *       消费本公共层后再委托并删除 MM 副本。</li>
 *   <li>不要拆分或重写 {@code BeltPath2D}/{@code OrderedBeltSolver}，也不要把 {@code OrderedBeltSolver}
 *       提升为 public；它通过包级入口 {@code BeltPath2D.fromData} 与路径组装协作。</li>
 *   <li>通用几何只接收调用方给出的圆组/半径，不内置 Machine-Max 的“碰撞半径减履带厚度”或任何模组常量；
 *       轮半径下限、告警、垂度参数与渲染常量由适配层负责。</li>
 * </ul>
 *
 * <h2>单位、绕向与模型</h2>
 * <ul>
 *   <li>坐标、圆心、半径、弧长、垂度使用米；角度、转角、扫角使用弧度；面积使用平方米。坐标按 Y 轴
 *       向上解释；正值有向面积与正扫角表示逆时针，负值表示顺时针。</li>
 *   <li>{@code BeltPath2D.build(List, double, boolean)} 是运行时入口，显式接收并保存 {@code clockwise}；
 *       便利重载对两轮规范化为逆时针，对三轮及以上使用“下行程优先”的 Y-up 启发式，仅适合作者侧或
 *       常规布局。{@code reversedFromInput()} 只在两轮规范化时可能为 {@code true}。</li>
 *   <li>有序带路由公切线可见图最短路、凸角圆弧与凹角/共线点接触组成；两轮允许重叠或包含并退化为
 *       外轮廓/stadium；三轮及以上要求圆盘不重叠。凸包不是有序带路的替代品。</li>
 * </ul>
 *
 * <h2>异常与回退</h2>
 * <ul>
 *   <li>输入非法（{@code null}/少于 2 轮、{@code turnEpsilon <= 0} 或 NaN、半径 {@code <= 1e-9}、
 *       三轮及以上圆盘重叠）抛普通 {@link java.lang.IllegalArgumentException}。</li>
 *   <li>相邻轮心重合而在拓扑构建阶段暴露时抛 {@link cn.solarmoon.spark_core.physics.geometry.BeltPath2D.DegenerateLayoutException}；
 *       求解器的其它几何失败（无可见跨段、无法包围、接触环自交、包围迭代不收敛）抛普通
 *       {@link java.lang.IllegalArgumentException}。</li>
 *   <li><b>不自动回退凸包</b>：只有适配层在 {@code DegenerateLayoutException} 或
 *       {@code hasOverlappingWheels} 为真时才调用 {@code convexFallback}；其它几何失败应报告或返回
 *       {@code null}，不能吞掉所有 {@code IllegalArgumentException}，否则抬轮凹口会被凸包抹平。</li>
 * </ul>
 *
 * <h2>不可变性与缓冲所有权</h2>
 * <ul>
 *   <li>{@code Vec2}、{@code Circle2D} 与各接触/采样记录不可变；{@code BeltPath2D} 的基础路径构建后
 *       不可变，公开集合均为不可变快照，可跨线程只读共享。</li>
 *   <li>{@code BeltPath2D.SagBuffer}、{@code heights[]} 由调用方独占且非线程安全。{@code withSag}
 *       返回的形变路径引用该缓冲，缓冲下次被复用后旧形变路径的采样/查询会变化（详见
 *       {@code BeltPath2D.withSag}）；{@code withSag} 会原地改写 {@code heights}，失败时清零，但凸包
 *       回退（{@code segments()} 为空）立即返回 {@code this} 且不读取/不清零 {@code heights}。</li>
 *   <li>{@code BeltPath2D.SagBuffer} 的整圈自交校验把端点接触/共线重叠也算相交；{@code OrderedBeltSolver}
 *       的求解自交检查只拒绝严格内部相交，两者语义不同。</li>
 * </ul>
 *
 * <h2>性能提示</h2>
 * <p>公切线可见图每跨段约 {@code O(n³)}、整轮最坏约 {@code O(n⁴)}，另有 {@code O(m²)} 自交检查
 * （弧采样约每 1° 一点）。凸包采样固定段数且使用绝对容差，对极小半径与近整数节数边界敏感。
 * 大轮组（如 32 轮）或逐帧调用的耗时应先在实际场景中基准测试；本包不缓存任何求解结果。</p>
 */
package cn.solarmoon.spark_core.physics.geometry;
