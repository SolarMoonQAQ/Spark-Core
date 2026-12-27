package cn.solarmoon.spark_core.physics.level

import cn.solarmoon.spark_core.SparkCoreConfig
import net.minecraft.gametest.framework.GameTestServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity

class ServerPhysicsLevel(
    override val mcLevel: ServerLevel,
    baseStep : Int,
    singleThreadMode: Boolean = false,
) : PhysicsLevel("Server PhysicsThread", mcLevel, baseStep, singleThreadMode) {

    override val lockstep = mcLevel.server is GameTestServer && SparkCoreConfig.BLOCKING_GAME_TEST_PHYSICS.get()

    init {
        // 测试服不按 20 TPS 限速。将自适应步数的下限固定到额定值，避免负载改变仿真时间。
        if (lockstep) minStep = baseStep
    }

    override fun requestEntities(): List<Entity> {
        return mcLevel.allEntities.toList()
    }

}
