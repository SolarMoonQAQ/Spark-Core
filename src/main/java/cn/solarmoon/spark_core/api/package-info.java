/**
 * 面向模组作者的 Java 接入入口与调用示例。
 *
 * <h2>在动画姿态上求解挂点 IK</h2>
 * <p>{@index SkeletonInstance} 是 Java 和 Kotlin 共用的骨架运行时。
 * 骨架定义可以共享，运行时和绑定由单个宿主在同一线程使用。
 * {@index IKTarget} 接受位置、朝向或二者的组合。</p>
 * <p>下面的骨架包含名为 {@code shoulder} 的节点和名为 {@code grip} 的挂点。
 * 创建实例和绑定时分配工作区。目标在 {@code submit} 时复制数值，向量可以反复填写。</p>
 * <pre>{@code
 * import cn.solarmoon.spark_core.animation.skeleton.SkeletonInstance;
 * import cn.solarmoon.spark_core.animation.skeleton.ik.IKTarget;
 * import org.joml.Vector3f;
 *
 * // 初始化时执行
 * var rig = new SkeletonInstance(skeleton);
 * var reach = rig.bind(skeleton.anchor("grip"), skeleton.index("shoulder"));
 * var point = new Vector3f();
 * var target = new IKTarget(point);
 *
 * // 每个采样步执行
 * rig.beginStep();
 * rig.getBasePose().copyFrom(animatedPose);
 * point.set(x, y, z);
 * rig.submit(reach, target);
 * rig.solve();
 * var pose = rig.getPose();
 * var result = rig.result(reach);
 * }</pre>
 *
 * <p>输入姿态应属于同一份骨架。直接写入 {@code coordinates(node)} 的轴坐标后，
 * 调用 {@code compose(node)} 更新局部变换。目标与挂点全局矩阵使用同一骨架空间。
 * 每步未提交的任务不参与求解。保留输出时要复制姿态或结果数值，实例会复用它们。</p>
 *
 * <h3>动画与权重</h3>
 * <p>{@code IKTarget} 的权重控制挂点目标的插值。{@code rig.getIkWeights()[node]}
 * 控制节点参与程度，零锁定局部姿态，默认值为 1。每次 {@code beginStep()} 恢复骨架默认值。
 * 在满权重的冗余旋转链上，阻尼最小二乘求解器优先满足有效目标的容差，
 * 再利用剩余自由度减小相对本步动画的旋转修正。直接提供当前动画即可，无需回填上步输出。</p>
 *
 * <p>求解是有迭代上限的局部搜索。{@code result.getConverged()} 表示有效目标达到容差，
 * 不保证全局最优或跨帧连续。位置误差沿用骨架长度单位，角度误差为弧度。
 * 显式弯曲参考点、部分参与权重、可写滑轨等任务可走解析或坐标下降路径。</p>
 */
package cn.solarmoon.spark_core.api;
