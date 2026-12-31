package cn.solarmoon.spark_core.mixin.compat.vs;

import cn.solarmoon.spark_core.physics.body.RigidBodyEntity;
import org.spongepowered.asm.mixin.Mixin;

/** VS 的实体拖拽接口由 Entity 提供。主线程仅读取已发布的主刚体接管状态。 */
@Mixin(RigidBodyEntity.class)
public abstract class RigidBodyEntityMixin {
    /**
     * 主线程查询是否叠加舰船位移。
     * @return 仅在 Spark 接管该实体主刚体的移动地形碰撞时返回 false
     */
    public boolean vs$shouldDrag() {
        return !((RigidBodyEntity) (Object) this).isMovingTerrainControlled();
    }
}
