package cn.solarmoon.spark_core.mixin.compat.jade;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.ryanhcode.sable.companion.SableCompanion;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import snownee.jade.overlay.RayTracing;

/** Jade 使用世界距离计算准星射线长度及方块与实体的遮挡顺序。 */
@Mixin(value = RayTracing.class, remap = false)
public abstract class RayTracingMixin {
    /**
     * 客户端主线程仅将参与测距的 Sable 命中点投影到世界，保留方块交互所需的存储坐标。
     * @param point Jade 读取的方块命中位置，单位为格
     * @param camera 当前视角实体
     * @return 世界空间命中点。普通命中返回输入点，地块已卸载时返回视点
     */
    @ModifyExpressionValue(method = "rayTrace", at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/phys/HitResult;getLocation()Lnet/minecraft/world/phys/Vec3;"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/phys/BlockHitResult;getLocation()Lnet/minecraft/world/phys/Vec3;")
    }, require = 0)
    private Vec3 spark_core$worldHit(Vec3 point, @Local(argsOnly = true) Entity camera) {
        var helper = SableCompanion.INSTANCE;
        if (!helper.isInPlotGrid(camera.level(), point)) return point;
        var ship = helper.getContainingClient(point);
        return ship == null ? camera.getEyePosition() : ship.renderPose().transformPosition(point);
    }
}
