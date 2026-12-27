package cn.solarmoon.spark_core.physics;

import com.jme3.bullet.PhysicsSpace;
import com.jme3.bullet.SolverMode;
import com.jme3.bullet.collision.ContactPointFlag;
import com.jme3.bullet.collision.ManifoldPoints;
import com.jme3.bullet.collision.PhysicsCollisionObject;
import com.jme3.bullet.collision.shapes.BoxCollisionShape;
import com.jme3.bullet.collision.shapes.SphereCollisionShape;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 用实际刚体速度变化验证方向向量对冲量的贡献，覆盖接触点跨步复用。 */
class ContactFrictionTest {
    private static final int MODE = SolverMode.SIMD | SolverMode.WarmStart | SolverMode.CacheFriendly
            | SolverMode.CacheDirection | SolverMode.ArticulatedWarmStart | SolverMode.Interleave;

    @Test
    void cachedDirectionsControlBothTangentImpulses() {
        System.load(System.getProperty("physicsMeasurementNative"));
        var space = new ContactSpace();
        var floor = new PhysicsRigidBody(new BoxCollisionShape(new Vector3f(10, .5f, 10)), 0);
        var ball = new PhysicsRigidBody(new SphereCollisionShape(.5f), 1);
        floor.setPhysicsLocation(new Vector3f(0, -.5f, 0));
        ball.setPhysicsLocation(new Vector3f(0, .49999f, 0));
        ball.setAngularFactor(0);
        ball.setSleepingThresholds(0, 0);
        space.setGravity(new Vector3f(0, -10, 0));
        space.addCollisionObject(floor);
        space.addCollisionObject(ball);
        try {
            space.getSolverInfo().setMode(MODE);
            for (int i = 0; i < 20; i++) space.update(.01f, 0, false, true, false);
            // 1 kg、μ=1，每步法向冲量 0.1 N·s。沿 X、Z 同时施加超额载荷。
            space.check(ball, 1, 1, .1f, 0);
            space.getSolverInfo().setMode(MODE | SolverMode.Use2Directions);
            space.check(ball, 1, 1, .1f, .1f);
            space.check(ball, .5f, 1, .1f, .05f);
            space.check(ball, 0, 1, .1f, 0);
            // 静止时两轴分别占用 80% 可以完全粘住，合力可越过摩擦圆。
            space.check(ball, 1, .08f, .08f, .08f);
            space.diagonal = true;
            float component = (float) (.1 / Math.sqrt(2));
            space.check(ball, 0, .08f, component, component);
            // 清标志后验证自动方向也能承担斜向的小负载。
            space.automatic = true;
            space.check(ball, 0, .04f, .04f, .04f);
        } finally {
            space.removeCollisionObject(ball);
            space.removeCollisionObject(floor);
            space.destroy();
        }
    }

    private static final class ContactSpace extends PhysicsSpace {
        private float scale;
        private boolean diagonal;
        private boolean automatic;

        private ContactSpace() {
            super(new Vector3f(-100, -100, -100), new Vector3f(100, 100, 100), BroadphaseType.DBVT);
        }

        @Override
        public void onContactProcessed(PhysicsCollisionObject a, PhysicsCollisionObject b, long id) {
            ManifoldPoints.setCombinedFriction(id, 1);
            int flags = ManifoldPoints.getFlags(id);
            if (automatic) {
                ManifoldPoints.setFlags(id, flags & ~ContactPointFlag.LATERAL_FRICTION);
                return;
            }
            float x = diagonal ? (float) Math.sqrt(.5) : 1;
            float z = diagonal ? x : 0;
            ManifoldPoints.setLateralFrictionDir1(id, new Vector3f(x, 0, z));
            ManifoldPoints.setLateralFrictionDir2(id, new Vector3f(-z * scale, 0, x * scale));
            ManifoldPoints.setFlags(id, flags | ContactPointFlag.LATERAL_FRICTION);
        }

        /** 每步从静止施力，速度变化直接给出单位质量的切向冲量。 */
        private void check(PhysicsRigidBody ball, float weight, float demand, float x, float z) {
            scale = weight;
            for (int i = 0; i < 10; i++) {
                ball.setLinearVelocity(new Vector3f());
                ball.applyCentralForce(new Vector3f(100 * demand, 0, 100 * demand));
                update(.01f, 0, false, true, false);
                Vector3f velocity = ball.getLinearVelocity(null);
                assertEquals(x, demand - velocity.x, .0002f);
                assertEquals(z, demand - velocity.z, .0002f);
            }
        }
    }
}
