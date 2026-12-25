package cn.solarmoon.spark_core.mixin.compat.create;

import cn.solarmoon.spark_core.compat.create.CreateContraptionPhysicsApplier;
import cn.solarmoon.spark_core.physics.PhysicsHost;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Create 装置实体禁用 SparkCore 默认刚体代理，并在每 tick 结束时发布最新运动快照。
 * <p>
 * Create 装置由 {@link cn.solarmoon.spark_core.compat.create.CreateContraptionPhysicsApplier}
 * 自行管理物理刚体，因此不应再附加默认的 "body" 代理，避免碰撞体重复。
 */
@Mixin(AbstractContraptionEntity.class)
public abstract class AbstractContraptionEntityMixin implements PhysicsHost {

    @Override
    public boolean shouldCreateDefaultPhysicsBody() {
        return false;
    }

    /**
     * 在 AbstractContraptionEntity.tick() 返回前同步一次快照与待重建形状。
     * 使用 RETURN 而非 TAIL，确保客户端提前返回分支同样会执行同步。
     */
    @Inject(method = "tick", at = @At("RETURN"))
    private void spark_core$syncCreateContraptionPhysics(CallbackInfo ci) {
        CreateContraptionPhysicsApplier.INSTANCE.onEntityTick((AbstractContraptionEntity) (Object) this);
    }
}
