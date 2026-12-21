package cn.solarmoon.spark_core.mixin.extension;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.PhysicsHost;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import com.jme3.bullet.collision.PhysicsCollisionObject;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 1.20.1 核心迁移中的轻量 Entity 物理宿主注入。
 *
 * 1.21.1 分支通过接口注入让所有 Entity 实现 EntityPatch；在 Forge 1.20.1 上先用这个
 * 最小 mixin 提供 PhysicsHost（物理体归属表 + 所在 Level 的 PhysicsLevel），
 * 让默认实体刚体、CollisionObjectEntity 的 owner 索引与 SparkLevel API 正常工作。
 * 动画/状态机/能力等其它接口等对应模块迁移后再恢复。
 */
@Mixin(Entity.class)
public abstract class PhysicsEntityMixin implements PhysicsHost {

    @Shadow
    private Level level;

    private final ConcurrentHashMap<String, PhysicsCollisionObject> sparkCorePhysicsBodies =
            new ConcurrentHashMap<>();

    @Override
    public @NotNull PhysicsLevel getPhysicsLevel() {
        return SparkLevel.getPhysicsLevel(level);
    }

    @Override
    public @NotNull Map<String, PhysicsCollisionObject> getAllPhysicsBodies() {
        return sparkCorePhysicsBodies;
    }
}
