package cn.solarmoon.spark_core.gametest

import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.ManifoldPoint
import cn.solarmoon.spark_core.physics.platform.*
import cn.solarmoon.spark_core.physics.terrain.BlockMerger
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.PPhase
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.collision.PersistentManifolds
import com.jme3.bullet.objects.PhysicsRigidBody
import com.simsilica.mathd.Vec3d
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import org.joml.Quaterniond
import org.joml.Vector3d

/** 使用真实区块与 Bullet 求解器验证移动平台，世界接触点覆盖超出单精度半格分辨率的坐标。 */
@GameTestHolder("spark_core")
@PrefixGameTestTemplate(false)
object SparkMovingPlatformGameTest {
    /**
     * 主线程检查平台射线和过滤，物理线程检查运动学接触、切向摩擦与反作用。
     * @param helper 当前空场地测试上下文
     */
    @JvmStatic
    @GameTest(template = "empty_platform", batch = "sparkMovingPlatform", timeoutTicks = 200)
    fun movingDeckCarriesDynamicBody(helper: GameTestHelper) {
        val level = helper.level
        val physics = level.physicsLevel
        val block = helper.absolutePos(BlockPos(2, 1, 2))
        helper.setBlock(2, 0, 2, Blocks.GOLD_BLOCK)
        helper.setBlock(2, 1, 2, Blocks.IRON_BLOCK)
        helper.setBlock(2, 2, 2, Blocks.AIR)
        val chunk = level.getChunkAt(block)
        val local = Vec3.atBottomCenterOf(block.above())
        val top = Vec3(13_124_449.5, local.y + 64.0, -13_175_083.5)
        val frame = checkNotNull(PlatformFrame.capture("test", "deck", local.vector(), top.vector(),
            Quaterniond().rotateY(Math.PI / 2), Vector3d(1.0), Vector3d(2.0, 0.0, 0.0), Vector3d()))
        val view = PlatformView(chunk, frame, net.minecraft.world.phys.AABB.ofSize(top, 4.0, 4.0, 4.0)) { x, z -> chunk.takeIf { it.pos.x == x && it.pos.z == z } }
        val start = top.add(0.0, 0.8, 0.0)
        val end = top.add(0.0, -1.8, 0.0)
        val hit = checkNotNull(view.clip(level, start, end) { false })
        check(hit.localHit.blockPos == block && hit.location.distanceTo(top) < 1e-7 && hit.normal.y > 0.999)
        if (java.lang.Boolean.getBoolean("spark_core.testNoPlatforms")) {
            check(!MovingPlatforms.isAvailable()) { "无平台环境意外挂载了适配器" }
        }
        if (!MovingPlatforms.isAvailable()) {
            check(MovingPlatforms.toWorld(level, local) === local)
            check(MovingPlatforms.frameAt(level, block) == null)
            check(MovingPlatforms.clip(level, start, end) == null)
            val miss = BlockHitResult.miss(end, Direction.DOWN, BlockPos.containing(end))
            check(MovingPlatforms.clipBefore(level, start, miss) == null)
            check(frame.refresh(level) == null && hit.resolve(level) == null)
        }
        val through = view.clip(level, start, end) { it.block === Blocks.IRON_BLOCK }
        check(through?.localHit?.blockPos == block.below())
        val pos = SectionPos.of(block)
        val rawSection = chunk.getSection(level.getSectionIndex(block.y))
        val shape = PlatformGeometry(frame.id, pos, level, rawSection, BlockMerger(physics))
        repeat(8) { check(shape.matchesSlice(rawSection)) }
        // 模拟跳过世界通知的直接写节操作，在物理调度前还原测试格。
        val x = block.x and 15
        val y = block.y and 15
        val z = block.z and 15
        val saved = rawSection.setBlockState(x, y, z, Blocks.GOLD_BLOCK.defaultBlockState())
        try {
            check((1..8).any { !shape.matchesSlice(rawSection) }) { "轮询未识别完整方块互换" }
        } finally {
            rawSection.setBlockState(x, y, z, saved)
        }
        val solved = java.util.concurrent.CompletableFuture<Unit>()
        val result = physics.submitImmediateTaskFuture(PPhase.PRE) {
            val deck = PlatformSection(physics, shape, frame)
            deck.move(frame, frame)
            val ball = PhysicsRigidBody(SphereCollisionShape(0.25f), 1f).apply {
                collisionGroup = CollisionGroups.PHYSICS_BODY
                collideWithGroups = CollisionGroups.TERRAIN
                friction = 1f
                setPhysicsLocationDp(top.add(0.0, 0.245, 0.0).toVec3d())
                setLinearVelocityDp(Vec3d(0.0, -1.0, 0.0))
            }
            physics.world.attachBody(deck.body)
            physics.world.attachBody(ball)
            physics.submitImmediateTaskFuture(PPhase.POST) {
                try {
                    val contacts = checkNotNull(physics.platformContacts)
                    val section = checkNotNull(MovingPlatforms.surfaceOf(deck.body))
                    check(MovingPlatforms.surfaceOf(ball) == null)
                    var located = false
                    for (id in physics.world.listManifoldIds()) {
                        val a = PersistentManifolds.getBodyAId(id)
                        val b = PersistentManifolds.getBodyBId(id)
                        val side = when {
                            a == deck.body.nativeId() && b == ball.nativeId() -> 0
                            b == deck.body.nativeId() && a == ball.nativeId() -> 1
                            else -> continue
                        }
                        for (i in 0 until PersistentManifolds.countPoints(id)) {
                            val point = ManifoldPoint(PersistentManifolds.getPointId(id, i), side)
                            if (point.appliedImpulse > 0f && section.contactBlock(point) == block) {
                                check(section.stateAt(point)?.block === Blocks.IRON_BLOCK)
                                located = true
                            }
                        }
                    }
                    check(MovingPlatforms.support(physics, ball) === frame) { "统一支撑查询未识别平台" }
                    check(located) { "平台侧流形点未解析到承托铁块" }
                    // 当前测试独占批次，直接领取求解器写入的模拟冲量，避免 test 维度阻塞外部引擎。
                    val reactions = physics.platformTerrain?.reactions ?: PlatformReactions().also {
                        contacts.afterStep(physics.world, it)
                    }
                    reactions.publish()
                    check(contacts.support(ball) === frame) { "球体未受移动地形承托" }
                    val impulse = reactions.take("test", 0.05).single { it.frame === frame }
                    val speed = ball.getLinearVelocityDp(Vec3d())
                    check(speed.x > 0.0 && impulse.linear.x < 0.0 && impulse.linear.y < 0.0) {
                        "甲板速度或反作用方向异常，球速 $speed，平台冲量 ${impulse.linear}"
                    }
                    check(kotlin.math.abs(speed.x + impulse.linear.x) < 1e-4)
                    check(deck.stateAt(deck.contactBlock(top, hit.normal))?.block === Blocks.IRON_BLOCK)
                    check(deck.getPhysicsBody("moving_terrain") === deck.body && deck.body.isKinematic)
                    deck.move(frame.interpolate(frame, 0.5), frame)
                    check(contacts.support(ball) === frame) { "支撑查询应返回求解时的快照" }
                    contacts.wakeSupported(deck)
                    check(contacts.support(ball) == null) { "地形离开时应清空支撑" }
                } finally {
                    physics.world.detachBody(ball)
                    physics.world.detachBody(deck.body)
                }
            }.whenComplete { _, error ->
                if (error == null) solved.complete(Unit) else solved.completeExceptionally(error)
            }
        }
        helper.succeedWhen {
            helper.assertTrue(result.isDone, "等待平台进入空间")
            result.join()
            helper.assertTrue(solved.isDone, "等待平台接触求解")
            solved.join()
        }
    }
}
