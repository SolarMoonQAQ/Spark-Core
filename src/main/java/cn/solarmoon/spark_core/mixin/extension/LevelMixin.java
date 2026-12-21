package cn.solarmoon.spark_core.mixin.extension;

import cn.solarmoon.spark_core.LevelPatch;
import cn.solarmoon.spark_core.mixin_interface.ILevelMixin;
import cn.solarmoon.spark_core.physics.level.*;
import cn.solarmoon.spark_core.util.PPhase;
import cn.solarmoon.spark_core.util.TaskSubmitOffice;
import cn.solarmoon.spark_core.util.TaskSubmitState;
import com.jme3.bullet.collision.PhysicsCollisionObject;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import java.util.HashMap;
import java.util.Map;

@Mixin(Level.class)
public abstract class LevelMixin implements LevelPatch, ILevelMixin {

    private final Level level = (Level) (Object) this;
    private PhysicsLevel physicsLevel;
    private final HashMap<String, PhysicsCollisionObject> collisionObjects = new HashMap<>();
    private final TaskSubmitState taskState = new TaskSubmitState();

    @Override
    public TaskSubmitState getTaskState() {
        return taskState;
    }

    @Override
    @NotNull
    public PhysicsLevel getPhysicsLevel() {
        if (physicsLevel == null) {
            throw new IllegalStateException("PhysicsLevel is not initialized for level class: " + level.getClass().getName());
        }
        return physicsLevel;
    }

    @Override
    public @Nullable PhysicsLevel getPhysicsLevelOrNull() {
        return physicsLevel;
    }

    @Override
    public int getTickCount() {
        return (int) level.getGameTime();
    }

    @Override
    public @NotNull Map<@NotNull String, PhysicsCollisionObject> getAllPhysicsBodies() {
        return collisionObjects;
    }

    public void setPhysicsLevel(@NotNull PhysicsLevel physicsLevel) {
        if (this.physicsLevel != null) {
            throw new IllegalStateException("PhysicsLevel has already been initialized for level class: " + level.getClass().getName());
        }
        this.physicsLevel = physicsLevel;
    }

}
