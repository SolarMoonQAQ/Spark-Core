/**
 * 面向模组作者的 Java 接入入口与调用示例。
 *
 * <h2>在动画姿态上求解挂点 IK</h2>
 * <p>{@index SkeletonInstance} 是 Java 和 Kotlin 共用的骨架运行时。
 * 骨架定义可以共享，运行时和绑定由单个宿主在同一线程使用。
 * {@index IKConstraints} 描述末端需要满足的几何关系和优先级。</p>
 * <p>下面的骨架包含名为 {@code shoulder} 的节点和名为 {@code grip} 的挂点。
 * 创建实例和绑定时分配工作区。目标在 {@code submit} 时复制数值，向量可以反复填写。</p>
 * <pre>{@code
 * import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance;
 * import cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints;
 * import static cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Axis.*;
 * import static cn.solarmoon.spark_core.animation.skeleton.ik.IKConstraints.Plane.XZ;
 * import org.joml.Quaternionf;
 * import org.joml.Vector3f;
 *
 * // 初始化时执行
 * var rig = new SkeletonInstance(skeleton);
 * var reach = rig.bind(skeleton.anchor("grip"), skeleton.index("shoulder"));
 * var point = new Vector3f();
 * var frame = new Quaternionf();
 * var rules = IKConstraints.builder().lock(Y).distance(XZ, 0, .03f)
 *     .then().angle(X, Y, (float) (Math.PI / 2)).build();
 * reach.reserve(rules); // 可选，预留模板工作区
 *
 * // 每个采样步执行
 * rig.beginStep();
 * rig.getBasePose().copyFrom(animatedPose);
 * point.set(x, y, z);
 * rig.submit(reach, rules, point, frame);
 * rig.solve();
 * var pose = rig.getPose();
 * var result = rig.result(reach);
 * boolean located = result.satisfiedPrefix() >= 1;
 * if (result.hasMeasurement()) {
 *     float tiltError = result.angularViolation(1);
 * }
 * }</pre>
 *
 * <p>输入姿态应属于同一份骨架。直接写入 {@code coordinates(node)} 的轴坐标后，
 * 调用 {@code compose(node)} 更新局部变换。目标与挂点全局矩阵使用同一骨架空间。
 * 每步未提交的任务不参与求解。保留输出时要复制姿态或结果数值，实例会复用它们。</p>
 *
 * <h3>几何与优先级</h3>
 * <p>挂点 A 含本地安装变换，B 由本步提交的骨架空间位置和单位四元数定义。
 * 在 B 中测量 A。上例要求 A 位于 B 的 XZ 圆盘内，再令 A 的 X 轴与 B 的 Y 轴垂直。
 * 单轴距离有符号，平面和三维距离是半径。{@code minProjection} 接受 A 系点集。
 * {@code twist} 使用有符号弧度，起点大于终点时区间跨过正负 π。
 * {@index then} 方法降低优先级，同组顺序无关。链间仍须避免写入同一祖先，
 * 同一链在一次求解前重复提交只保留末次目标。模板可共享，求解结果按链复用。</p>
 *
 * <h3>动画与权重</h3>
 * <p>只需要精确目标可用 {@code submitPosition}、{@code submitRotation}、{@code submitPose}。
 * 可选末参 influence 在 [0,1] 内，从本步动画插值到请求，0 撤销任务。
 * 几何约束同样满足时，优先选取相对本步基础动画改动更小的候选。
 * {@code rig.getIkWeights()[node]} 为零时锁定局部姿态，正值 w 以 1/w 计入末级修正代价。
 * 每次 {@code beginStep()} 恢复骨架默认值。直接提供当前动画即可，无需回填上步输出。</p>
 *
 * <p>局部求解有迭代上限，不保证全局最优或跨帧连续。{@code result.getConverged()}
 * 表示所有有效组达标。组号从零开始，读数为扣除数值容差之前的最大违反量。
 * {@code requestedLinearViolation} 与 {@code requestedAngularViolation} 始终相对原请求。
 * 长度沿用骨架单位，角度用弧度。未测量时不要按组查询。扭转无定义时
 * {@code groupDefined} 为 false，角误差为正无穷。</p>
 */
package cn.solarmoon.spark_core.api;
