package cn.solarmoon.spark_core.mixin.terrain;

import cn.solarmoon.spark_core.api.SparkLevel;
import cn.solarmoon.spark_core.physics.level.PhysicsLevel;
import cn.solarmoon.spark_core.physics.platform.MovingPlatforms;
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {

    /**
     * 服务端主线程记录方块更新。平台存储区仅刷新平台快照，普通地形跳过完整方块互换。
     *
     * @param pos 方块存储坐标，单位为格
     * @param blockState 更新前的方块状态
     * @param newState 更新后的方块状态
     * @param ci Mixin 回调上下文
     */
    @Inject(method = "onBlockStateChange", at = @At("HEAD"))
    private void onBlockStateChange(BlockPos pos, BlockState blockState, BlockState newState, CallbackInfo ci) {
        ServerLevel server = (ServerLevel) (Object) this;
        if (MovingPlatforms.isStorage(server, pos.getX() >> 4, pos.getZ() >> 4)) {
            MovingPlatforms.invalidate(server, pos);
            return;
        }
        if (blockState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                && newState.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return;
        }
        PhysicsLevel level = SparkLevel.getPhysicsLevel(server);
        PhysicsChunkManager terrainManager = level.getTerrainManager();
        if (terrainManager != null) {
            terrainManager.onBlockUpdated(Set.of(pos));
        }
    }
}
