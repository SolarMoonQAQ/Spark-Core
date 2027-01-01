package cn.solarmoon.spark_core.gametest

import cn.solarmoon.spark_core.api.physicsLevel
import cn.solarmoon.spark_core.api.isChunkTerrainReady
import cn.solarmoon.spark_core.api.scheduleChunkLoad
import cn.solarmoon.spark_core.physics.body.CollisionGroups
import cn.solarmoon.spark_core.physics.body.ManifoldPoint
import cn.solarmoon.spark_core.physics.body.onCollideSolved
import cn.solarmoon.spark_core.physics.body.onPostPhysicsTick
import cn.solarmoon.spark_core.physics.body.owner
import cn.solarmoon.spark_core.physics.platform.*
import cn.solarmoon.spark_core.physics.terrain.BlockMerger
import cn.solarmoon.spark_core.physics.terrain.PhysicsChunkSection
import cn.solarmoon.spark_core.physics.toVec3d
import cn.solarmoon.spark_core.util.PPhase
import com.jme3.bullet.collision.shapes.SphereCollisionShape
import com.jme3.bullet.objects.PhysicsRigidBody
import com.jme3.math.Vector3f
import com.simsilica.mathd.Vec3d
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.ChunkPos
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
     * 主线程加载石质地面，物理线程让球先落地，再同时撞击地面和平台侧壁。
     * @param helper 当前空场地测试上下文
     */
    @JvmStatic
    @GameTest(template = "empty_platform", batch = "sparkSolvedTerrain", timeoutTicks = 200)
    fun solvedTerrainContacts(helper: GameTestHelper) {
        val level = helper.level
        val physics = level.physicsLevel
        val block = helper.absolutePos(BlockPos(2, 1, 2))
        helper.setBlock(2, 1, 2, Blocks.STONE)
        helper.setBlock(2, 2, 2, Blocks.AIR)
        val chunk = ChunkPos(block)
        val y = block.y.toDouble()
        level.scheduleChunkLoad(chunk, y, y, 0, 2000)
        helper.startSequence().thenWaitUntil {
            helper.assertTrue(level.isChunkTerrainReady(chunk, y, y), "等待普通地形刚体")
        }.thenExecute {
            val top = Vec3.atBottomCenterOf(block.above())
            // 以同一石块的顶面为侧壁，旋转整节使其外法线沿 -X，避免平坦世界的邻块遮住侧面。
            val frame = checkNotNull(PlatformFrame.capture("test", "wall", top.vector(),
                top.add(0.245, 0.245, 0.0).vector(), Quaterniond().rotateZ(Math.PI / 2),
                Vector3d(1.0), Vector3d(), Vector3d()))
            val section = level.getChunkAt(block).getSection(level.getSectionIndex(block.y))
            val geometry = PlatformGeometry(frame.id, SectionPos.of(block), level, section, BlockMerger(physics))
            val done = java.util.concurrent.CompletableFuture<Unit>()
            val start = physics.submitImmediateTaskFuture(PPhase.PRE) {
                val wall = PlatformSection(physics, geometry, frame)
                val ball = PhysicsRigidBody(SphereCollisionShape(0.25f), 1f).apply {
                    collisionGroup = CollisionGroups.PHYSICS_BODY
                    collideWithGroups = CollisionGroups.TERRAIN
                    setProtectGravity(true)
                    setGravity(Vector3f.ZERO)
                    setPhysicsLocationDp(top.add(0.0, 0.245, 0.0).toVec3d())
                    setLinearVelocityDp(Vec3d(0.0, -1.0, 0.0))
                }
                physics.world.attachBody(ball)
                var ground = 0.0
                var side = 0.0
                var firstImpulse = 0.0
                var firstSpeed = 0.0
                var readOnly = false
                var calls = 0
                var steps = 0
                var replayed = false
                var wallSupported = false
                // PRE 任务中给已经入世的球注册，首步没有任何移动接触面。
                lateinit var once: cn.solarmoon.spark_core.util.Subscription
                once = ball.onCollideSolved {
                    calls++
                    physics.submitImmediateTask(PPhase.POST) { once.dispose() }
                }
                ball.onCollideSolved { event ->
                    if (!ball.isActive) replayed = true
                    val point = event.otherPoint
                    val normal = event.getNormalOnSelf()
                    if (event.o2.owner is PhysicsChunkSection && normal.y > 0.99f) {
                        if (steps < 2) ground += point.appliedImpulse
                        if (steps == 0) readOnly = runCatching { (point as ManifoldPoint).setDistance(point.distance) }
                            .exceptionOrNull() is IllegalStateException
                    }
                    if (event.o2 === wall.body && normal.x < -0.99f) side += point.appliedImpulse
                }
                ball.onPostPhysicsTick {
                    if (steps++ == 0) {
                        firstImpulse = ground
                        firstSpeed = ball.getLinearVelocityDp(Vec3d()).y
                        ground = 0.0
                    }
                }
                // 与平台采样相同，在 Bullet 保存运动学状态后的 PRE 写入侧壁位姿和速度。
                physics.submitDelayedTask(PPhase.PRE, 1) {
                    wall.move(frame, frame)
                    physics.world.attachBody(wall.body)
                    ball.setLinearVelocityDp(Vec3d(1.0, -1.0, 0.0))
                }
                physics.submitDelayedTask(PPhase.POST, 1) {
                    wallSupported = MovingPlatforms.support(physics, ball) != null
                    physics.world.detachBody(wall.body)
                    physics.platformTerrain?.reactions?.apply {
                        publish()
                        take("test", 0.05)
                    }
                    // 球留在石面上，让 Bullet 在接下来几个子步内将其休眠。
                    ball.setLinearVelocityDp(Vec3d())
                    ball.setAngularVelocityDp(Vec3d())
                    ball.deactivationTime = 5f
                }
                physics.submitDelayedTaskFuture(PPhase.POST, 5) {
                    try {
                        check(firstImpulse > 0.0 && kotlin.math.abs(firstSpeed + 1.0 - firstImpulse) < 1e-4) {
                            "首步地面冲量与球体动量变化不符，冲量=$firstImpulse 速度=$firstSpeed"
                        }
                        check(readOnly && calls == 1) { "接触点可写或退订失效，回调次数=$calls" }
                        check(ground > 0.0 && side > 0.0) { "混合接触缺失，地面=$ground 侧壁=$side" }
                        check(!wallSupported) { "侧壁被误判为支撑" }
                        check(!ball.isActive && !replayed) { "球未休眠或回放了休眠接触" }
                    } finally {
                        physics.world.detachBody(ball)
                    }
                }.whenComplete { _, error ->
                    if (error == null) done.complete(Unit) else done.completeExceptionally(error)
                }
            }
            helper.startSequence().thenWaitUntil {
                helper.assertTrue(start.isDone, "等待球体入世")
                start.join()
                helper.assertTrue(done.isDone, "等待普通地形和平台侧壁求解")
                done.join()
            }.thenSucceed()
        }
    }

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
            val bounds = net.minecraft.world.phys.AABB.ofSize(top, 4.0, 4.0, 4.0)
            val ticket = MovingPlatforms.prepareTerrain(level, bounds, 10)
            check(ticket.isReady())
            ticket.release()
            check(!ticket.isReady() && !ticket.renew(10))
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
            val feedback = physics.platformTerrain?.reactions
            val reactions = feedback ?: PlatformReactions()
            val simulated = if (feedback == null) PlatformContacts() else null
            var located = false
            var normalImpulse = 0.0
            var oppositeImpulse = 0.0
            val ballImpulse = Vector3f()
            val deckImpulse = Vector3f()
            val scratch = Vector3f()
            deck.body.onCollideSolved { event ->
                if (event.o1 === deck.body && event.o2 === ball) {
                    val point = event.selfPoint
                    oppositeImpulse += event.normalImpulse
                    deckImpulse.addLocal(event.getImpulseOnSelf(scratch))
                    // 关闭自动反馈的环境使用独立累加器校验反作用方向。
                    simulated?.read(deck, ball, point.index == 0, point.nativeId, reactions)
                }
            }
            ball.onCollideSolved { event ->
                val surface = event.otherSurface ?: return@onCollideSolved
                val point = event.otherPoint
                normalImpulse += event.normalImpulse
                ballImpulse.addLocal(event.getImpulseOnSelf(scratch))
                if (event.o1 === ball && surface === deck && point.appliedImpulse > 0f &&
                    surface.contactBlock(point) == block && surface.stateAt(point)?.block === Blocks.IRON_BLOCK) {
                    located = true
                }
            }
            physics.world.attachBody(deck.body)
            physics.world.attachBody(ball)
            physics.submitImmediateTaskFuture(PPhase.POST) {
                try {
                    val contacts = checkNotNull(physics.platformContacts)
                    check(MovingPlatforms.surfaceOf(ball) == null)
                    val area = net.minecraft.world.phys.AABB.ofSize(top, 0.25, 0.25, 0.25)
                    check(MovingPlatforms.surfacesIn(physics, area).single() === deck)
                    check(deck.collisionTop(local.x, block.y, local.z) == local.y)
                    check(deck.collisionTop(local.x, block.y - 1, local.z) == local.y - 1.0)
                    check(deck.collisionTop(Double.NaN, block.y, local.z).isNaN())
                    check(normalImpulse > 0.0 && normalImpulse == oppositeImpulse) { "甲板与球体收到的法向冲量不一致" }
                    check(MovingPlatforms.support(physics, ball) === frame) { "统一支撑查询未识别平台" }
                    check(located) { "平台侧流形点未解析到承托铁块" }
                    // 当前测试独占批次，直接领取求解器写入的模拟冲量，避免 test 维度阻塞外部引擎。
                    reactions.publish()
                    check(contacts.support(ball) === frame) { "球体未受移动地形承托" }
                    val impulse = reactions.take("test", 0.05).single { it.frame === frame }
                    check(kotlin.math.abs(normalImpulse + impulse.linear.y) < 1e-4) { "接触事件与甲板反作用冲量不符" }
                    val speed = ball.getLinearVelocityDp(Vec3d())
                    check(speed.x > 0.0 && impulse.linear.x < 0.0 && impulse.linear.y < 0.0) {
                        "甲板速度或反作用方向异常，球速 $speed，平台冲量 ${impulse.linear}"
                    }
                    check(kotlin.math.abs(speed.x + impulse.linear.x) < 1e-4)
                    check(ballImpulse.add(deckImpulse).lengthSquared() < 1e-8f) { "同一点两侧的完整冲量没有抵消" }
                    check(kotlin.math.abs(ballImpulse.x - speed.x) < 1e-4 &&
                        kotlin.math.abs(ballImpulse.y - speed.y - 1.0) < 1e-4 &&
                        kotlin.math.abs(ballImpulse.z - speed.z) < 1e-4) {
                        "订阅方冲量与质量为 1 kg 的球体实测动量变化不符 $ballImpulse $speed"
                    }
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
