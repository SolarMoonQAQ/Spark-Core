package cn.solarmoon.spark_core.physics;

import com.jme3.bullet.CollisionConfiguration;
import com.jme3.bullet.PhysicsSpace;
import com.jme3.bullet.RotationOrder;
import com.jme3.bullet.SolverMode;
import com.jme3.bullet.collision.shapes.BoxCollisionShape;
import com.jme3.bullet.collision.shapes.CollisionShape;
import com.jme3.bullet.collision.shapes.CompoundCollisionShape;
import com.jme3.bullet.collision.shapes.CylinderCollisionShape;
import com.jme3.bullet.joints.GearJoint;
import com.jme3.bullet.joints.New6Dof;
import com.jme3.bullet.joints.motors.MotorParam;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.bullet.util.NativeLibrary;
import com.jme3.math.Matrix3f;
import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Synthetic rigid-body baseline sized from first-party Machine-Max assemblies. */
class VehicleCountMeasurementTest {
    private static final float STEP = 0.01f;
    private static final int WARMUP = 300;
    private static final int SAMPLES = 600;
    private static final int[] COUNTS = {1, 4, 8, 16, 32};
    private static final int FIXED = -1;

    // M1A2: 26 internal pairs + 6 explicit connections; intact tracks add 2 * (9 - 1) gears.
    private enum Rig {
        AE86(9, 8, 0), M1A2(33, 32, 16);

        final int bodies;
        final int connectors;
        final int gears;

        Rig(int bodies, int connectors, int gears) {
            this.bodies = bodies;
            this.connectors = connectors;
            this.gears = gears;
        }
    }

    @Test
    void measureVehicleCount() {
        Logger.getLogger("com.jme3.bullet").setLevel(Level.WARNING);
        String nativePath = System.getProperty("physicsMeasurementNative");
        System.load(nativePath);
        int solvers = NativeLibrary.countThreads();
        boolean quickprof = NativeLibrary.isQuickprof();
        System.out.printf(Locale.ROOT,
                "NATIVE %s%nversion=%s dp=%b threadsafe=%b debug=%b quickprof=%b solvers=%d%n",
                nativePath, NativeLibrary.versionNumber(), NativeLibrary.isDoublePrecision(),
                NativeLibrary.isThreadSafe(), NativeLibrary.isDebug(), quickprof, solvers);
        System.out.printf("Warmup=%d, sample=%d, physics=100Hz; all vehicle bodies stay awake%n", WARMUP, SAMPLES);
        List<Scenario> cases = new ArrayList<>();
        cases.add(new Scenario(Rig.AE86, 0));
        for (int count : COUNTS) {
            for (Rig rig : Rig.values()) {
                cases.add(new Scenario(rig, count));
            }
        }
        for (int round = 0; round < 3; round++) {
            for (int index = 0; index < cases.size(); index++) {
                Scenario scenario = cases.get(round == 1 ? cases.size() - index - 1 : index);
                measure(scenario, solvers, quickprof, round);
            }
        }
    }

    private record Scenario(Rig rig, int vehicles) {}
    private record Body(PhysicsRigidBody rigidBody, Vector3f origin) {}

    private static void measure(Scenario scenario, int solvers, boolean quickprof, int round) {
        Rig rig = scenario.rig();
        int vehicles = scenario.vehicles();
        PhysicsSpace space = new PhysicsSpace(new Vector3f(-1000, -1000, -1000),
                new Vector3f(1000, 1000, 1000), PhysicsSpace.BroadphaseType.DBVT,
                solvers, new CollisionConfiguration(8192, 1));
        try {
            space.setGravity(new Vector3f(0, -9.81f, 0));
            space.getSolverInfo().setMode(SolverMode.SIMD | SolverMode.WarmStart
                    | SolverMode.CacheFriendly | SolverMode.CacheDirection
                    | SolverMode.ArticulatedWarmStart | SolverMode.Interleave);
            PhysicsRigidBody ground = new PhysicsRigidBody(new BoxCollisionShape(100, 0.5f, 100), 0);
            ground.setPhysicsLocation(new Vector3f(0, -0.5f, 0));
            space.addCollisionObject(ground);
            for (int i = 0; i < vehicles; i++) {
                addVehicle(space, rig, (i % 8 - 4) * 16f, (i / 8 - 2) * 16f);
            }
            assertEquals(1 + vehicles * rig.bodies, space.countRigidBodies(), "rig + ground");
            assertEquals(vehicles * (rig.connectors + rig.gears), space.countJoints(), "fixture constraints");
            for (int i = 0; i < WARMUP; i++) {
                space.update(STEP, 0);
            }

            long[] nanos = new long[SAMPLES];
            // Native stdout is buffered independently of JUnit output. Dump one known case per run.
            boolean profileThisCase = quickprof && round == 1 && rig == Rig.M1A2
                    && vehicles == COUNTS[COUNTS.length - 1];
            if (profileThisCase) {
                NativeLibrary.resetQuickprof();
            }
            for (int i = 0; i < SAMPLES; i++) {
                long start = System.nanoTime();
                space.update(STEP, 0);
                nanos[i] = System.nanoTime() - start;
            }
            if (profileThisCase) {
                System.out.printf("QUICKPROF rig=%s vehicles=%d%n", rig, vehicles);
                System.out.flush();
                int frames = NativeLibrary.dumpQuickprof();
                System.out.printf("QUICKPROF_FRAMES %d%n", frames);
            }

            Arrays.sort(nanos);
            long active = space.getRigidBodyList().stream().filter(b -> !b.isStatic() && b.isActive()).count();
            System.out.printf(Locale.ROOT,
                    "MEASURE round=%d rig=%s vehicles=%d bodies=%d joints=%d active=%d manifolds=%d "
                            + "p50_ms=%.4f p95_ms=%.4f max_ms=%.4f%n",
                    round + 1, vehicles == 0 ? "GROUND" : rig, vehicles, space.countRigidBodies() - 1,
                    space.countJoints(), active, space.countManifolds(),
                    percentileMs(nanos, 0.50), percentileMs(nanos, 0.95), percentileMs(nanos, 1));
        } finally {
            space.destroy();
        }
    }

    private static double percentileMs(long[] sorted, double percentile) {
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1] / 1_000_000.0;
    }

    private static void addVehicle(PhysicsSpace space, Rig rig, float x, float z) {
        boolean tracked = rig == Rig.M1A2;
        CompoundCollisionShape hullShape = new CompoundCollisionShape();
        hullShape.addChildShape(new BoxCollisionShape(1.25f, 0.3f, tracked ? 4f : 1.65f));
        Body hull = addBody(space, hullShape, tracked ? 13800 : 700, x, 1.12f, z);
        int wheelsPerSide = tracked ? 9 : 2;
        float radius = tracked ? 0.42f : 0.32f;
        CollisionShape wheelShape = new CylinderCollisionShape(new Vector3f(0.2f, radius, radius), 0);
        for (int side : new int[]{-1, 1}) {
            Body sprocket = null;
            for (int i = 0; i < wheelsPerSide; i++) {
                float offset = tracked ? (i - 4) : (i * 2.4f - 1.2f);
                Body wheel = addBody(space, wheelShape, tracked ? 120 : 20,
                        x + side * 1.65f, radius + 0.08f, z + offset);
                New6Dof suspension = connect(space, hull, wheel, 3);
                suspension.set(MotorParam.LowerLimit, 1, -0.16f);
                suspension.set(MotorParam.UpperLimit, 1, 0.16f);
                suspension.set(MotorParam.Stiffness, 1, tracked ? 75000 : 20000);
                suspension.set(MotorParam.Damping, 1, tracked ? 5000 : 1200);
                suspension.setEquilibriumPoint(1, 0);
                suspension.enableSpring(1, true);
                if (tracked) {
                    if (sprocket == null) {
                        sprocket = wheel;
                    } else {
                        space.addJoint(new GearJoint(sprocket.rigidBody(), wheel.rigidBody(),
                                Vector3f.UNIT_X, Vector3f.UNIT_X, -1f));
                    }
                }
            }
        }

        Body parent = hull;
        int accessories = rig.bodies - 1 - 2 * wheelsPerSide;
        if (tracked) {
            parent = addBody(space, new BoxCollisionShape(0.8f, 0.24f, 0.9f), 2850, x, 1.75f, z);
            connect(space, hull, parent, 4);
            accessories--;
        }
        CollisionShape accessory = new BoxCollisionShape(0.16f);
        for (int i = 0; i < accessories; i++) {
            Body child = addBody(space, accessory, tracked ? 80 : 35,
                    x + (i % 3 - 1) * 0.53f, (tracked ? 2.25f : 1.69f) + (i / 9) * 0.5f,
                    z + ((i / 3) % 3 - 1) * 0.58f);
            connect(space, parent, child, FIXED);
        }
    }

    private static Body addBody(PhysicsSpace space, CollisionShape shape, float mass, float x, float y, float z) {
        Vector3f origin = new Vector3f(x, y, z);
        PhysicsRigidBody body = new PhysicsRigidBody(shape, mass);
        body.setPhysicsLocation(origin);
        body.setEnableSleep(false);
        body.setFriction(1f);
        space.addCollisionObject(body);
        return new Body(body, origin);
    }

    private static New6Dof connect(PhysicsSpace space, Body parent, Body child, int freeAxis) {
        Matrix3f basis = new Matrix3f();
        New6Dof joint = new New6Dof(parent.rigidBody(), child.rigidBody(),
                child.origin().subtract(parent.origin()), new Vector3f(), basis, basis, RotationOrder.XYZ);
        for (int axis = 3; axis < 6; axis++) {
            joint.set(MotorParam.LowerLimit, axis, axis == freeAxis ? 1 : 0);
            joint.set(MotorParam.UpperLimit, axis, axis == freeAxis ? -1 : 0);
        }
        joint.setCollisionBetweenLinkedBodies(false);
        space.addJoint(joint);
        return joint;
    }
}
