package cn.solarmoon.spark_core.physics;

import com.jme3.bullet.MultiBody;
import com.jme3.bullet.MultiBodyLink;
import com.jme3.bullet.MultiBodySpace;
import com.jme3.bullet.PhysicsSpace;
import com.jme3.bullet.RotationOrder;
import com.jme3.bullet.SolverMode;
import com.jme3.bullet.collision.PersistentManifolds;
import com.jme3.bullet.collision.PhysicsCollisionObject;
import com.jme3.bullet.collision.shapes.BoxCollisionShape;
import com.jme3.bullet.collision.shapes.CollisionShape;
import com.jme3.bullet.collision.shapes.CompoundCollisionShape;
import com.jme3.bullet.collision.shapes.CylinderCollisionShape;
import com.jme3.bullet.joints.New6Dof;
import com.jme3.bullet.joints.motors.MotorParam;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.bullet.util.NativeLibrary;
import com.jme3.math.Matrix3f;
import com.jme3.math.Quaternion;
import com.jme3.math.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Matched articulated trees, separate from the full rigid-body suspension/gear experiment. */
class MultiBodyVehicleMeasurementTest {
    private static final float DT = 0.01f;
    private static final int WARMUP = 300;
    private static final int SAMPLES = 600;
    private static final int[] COUNTS = {1, 4, 8, 16, 32};
    private static final int FIXED = -1;
    private static final int X_ROT = 3;
    private static final int Y_ROT = 4;

    private enum Path { RIGID_MT, RIGID_IN_MB_WORLD, MULTIBODY }
    private enum Rig { AE86, M1A2 }

    private record Part(CollisionShape shape, float mass, Vector3f inertia,
                        Vector3f origin, int parent, int freeAxis) {}

    @Test
    void compareArticulatedTrees() {
        Logger.getLogger("com.jme3.bullet").setLevel(Level.WARNING);
        String nativePath = System.getProperty("physicsMeasurementNative");
        System.load(nativePath);
        boolean profile = NativeLibrary.isQuickprof();
        System.out.printf("NATIVE %s%nversion=%s dp=%b threadsafe=%b quickprof=%b rigid_solvers=%d%n",
                nativePath, NativeLibrary.versionNumber(), NativeLibrary.isDoublePrecision(),
                NativeLibrary.isThreadSafe(), profile, NativeLibrary.countThreads());

        // Each mode occupies every position in the trial order once across the three rounds.
        Path[] paths = Path.values();
        for (int round = 0; round < paths.length; round++) {
            for (int i = 0; i < COUNTS.length; i++) {
                int count = COUNTS[round == 1 ? COUNTS.length - 1 - i : i];
                for (Rig rig : Rig.values()) {
                    for (int j = 0; j < paths.length; j++) {
                        Path path = paths[(round + j) % paths.length];
                        boolean dump = profile && round == 1 && rig == Rig.M1A2
                                && count == COUNTS[COUNTS.length - 1] && path == Path.MULTIBODY;
                        measure(path, rig, count, round + 1, dump);
                    }
                }
            }
        }
    }

    private static void measure(Path path, Rig rig, int count, int round, boolean dump) {
        Vector3f min = new Vector3f(-1000, -1000, -1000);
        Vector3f max = new Vector3f(1000, 1000, 1000);
        PhysicsSpace space = path == Path.RIGID_MT
                ? new PhysicsSpace(min, max, PhysicsSpace.BroadphaseType.DBVT, NativeLibrary.countThreads())
                : new MultiBodySpace(min, max, PhysicsSpace.BroadphaseType.DBVT);
        try {
            space.setGravity(new Vector3f(0, -9.81f, 0));
            space.getSolverInfo().setMode(SolverMode.SIMD | SolverMode.WarmStart
                    | SolverMode.CacheFriendly | SolverMode.CacheDirection
                    | SolverMode.ArticulatedWarmStart | SolverMode.Interleave);
            space.getSolverInfo().setNumIterations(10);
            space.getSolverInfo().setSplitImpulseEnabled(false);
            PhysicsRigidBody ground = new PhysicsRigidBody(new BoxCollisionShape(100, 0.5f, 100), 0);
            ground.setPhysicsLocation(new Vector3f(0, -0.5f, 0));
            space.addCollisionObject(ground);

            List<Part> parts = vehicle(rig);
            assertEquals(rig == Rig.AE86 ? 9 : 33, parts.size());
            List<PhysicsCollisionObject> roots = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Vector3f offset = new Vector3f((i % 8 - 4) * 16f, 0, (i / 8 - 2) * 16f);
                roots.add(path == Path.MULTIBODY
                        ? addMultiBody((MultiBodySpace) space, parts, offset)
                        : addRigidBodies(space, parts, offset));
            }
            assertEquals(1 + count * parts.size(), space.countCollisionObjects());
            assertEquals(path == Path.MULTIBODY ? 0 : count * (parts.size() - 1), space.countJoints());
            if (space instanceof MultiBodySpace multiSpace) {
                assertEquals(path == Path.MULTIBODY ? count : 0, multiSpace.countMultiBodies());
            }
            for (int i = 0; i < WARMUP; i++) {
                space.update(DT, 0);
            }

            long[] nanos = new long[SAMPLES];
            if (dump) {
                NativeLibrary.resetQuickprof();
            }
            for (int i = 0; i < SAMPLES; i++) {
                long start = System.nanoTime();
                space.update(DT, 0);
                nanos[i] = System.nanoTime() - start;
            }
            if (dump) {
                System.out.printf("MB_QUICKPROF rig=%s vehicles=%d%n", rig, count);
                System.out.flush();
                System.out.printf("MB_QUICKPROF_FRAMES %d%n", NativeLibrary.dumpQuickprof());
            }

            var locations = roots.stream().mapToDouble(root -> root.getPhysicsLocation(null).y).summaryStatistics();
            assertTrue(locations.getMin() > 0.6 && locations.getMax() < 1.3, "chassis did not settle on the wheels");
            long active = space.getPcoList().stream().filter(pco -> pco != ground && pco.isActive()).count();
            assertEquals(count * parts.size(), active, "all vehicle colliders should stay awake");
            long[] manifolds = space.listManifoldIds();
            int points = Arrays.stream(manifolds).mapToInt(PersistentManifolds::countPoints).sum();
            assertTrue(points > 0, "wheels should contact the ground");
            Arrays.sort(nanos);
            System.out.printf(Locale.ROOT,
                    "MB_MEASURE round=%d path=%s rig=%s vehicles=%d solvers=%d colliders=%d "
                            + "links_or_joints=%d active=%d manifolds=%d points=%d mean_y=%.3f "
                            + "p50_ms=%.4f p95_ms=%.4f max_ms=%.4f%n",
                    round, path, rig, count, space.countSolvers(), count * parts.size(), count * (parts.size() - 1),
                    active, manifolds.length, points, locations.getAverage(),
                    percentile(nanos, 0.50), percentile(nanos, 0.95), percentile(nanos, 1));
        } finally {
            space.destroy();
        }
    }

    private static double percentile(long[] sorted, double percentile) {
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1] / 1_000_000.0;
    }

    private static List<Part> vehicle(Rig rig) {
        boolean tracked = rig == Rig.M1A2;
        float radius = tracked ? 0.42f : 0.32f;
        int wheelsPerSide = tracked ? 9 : 2;
        List<Part> result = new ArrayList<>();
        CompoundCollisionShape hull = new CompoundCollisionShape();
        hull.addChildShape(new BoxCollisionShape(1.25f, 0.3f, tracked ? 4f : 1.65f));
        result.add(part(hull, tracked ? 13800 : 700, 0, 1.12f, 0, -1, FIXED));

        CollisionShape wheel = new CylinderCollisionShape(new Vector3f(0.2f, radius, radius), 0);
        for (int side : new int[]{-1, 1}) {
            for (int i = 0; i < wheelsPerSide; i++) {
                float z = tracked ? i - 4 : i * 2.4f - 1.2f;
                result.add(part(wheel, tracked ? 120 : 20, side * 1.65f, radius + 0.08f, z, 0, X_ROT));
            }
        }

        int accessoryParent = 0;
        int accessories = tracked ? 14 : 4;
        if (tracked) {
            accessoryParent = result.size();
            result.add(part(new BoxCollisionShape(0.8f, 0.24f, 0.9f), 2850, 0, 1.75f, 0, 0, Y_ROT));
            accessories--;
        }
        CollisionShape accessory = new BoxCollisionShape(0.16f);
        for (int i = 0; i < accessories; i++) {
            result.add(part(accessory, tracked ? 80 : 35, (i % 3 - 1) * 0.53f,
                    (tracked ? 2.25f : 1.69f) + (i / 9) * 0.5f, ((i / 3) % 3 - 1) * 0.58f,
                    accessoryParent, FIXED));
        }
        return result;
    }

    private static Part part(CollisionShape shape, float mass, float x, float y, float z, int parent, int axis) {
        Vector3f inv = new PhysicsRigidBody(shape, mass).getInverseInertiaLocal(null);
        return new Part(shape, mass, new Vector3f(1f / inv.x, 1f / inv.y, 1f / inv.z),
                new Vector3f(x, y, z), parent, axis);
    }

    private static PhysicsRigidBody addRigidBodies(PhysicsSpace space, List<Part> parts, Vector3f offset) {
        PhysicsRigidBody[] bodies = new PhysicsRigidBody[parts.size()];
        Matrix3f basis = new Matrix3f();
        Vector3f zero = new Vector3f();
        for (int i = 0; i < bodies.length; i++) {
            Part part = parts.get(i);
            PhysicsRigidBody body = new PhysicsRigidBody(part.shape(), part.mass());
            body.setPhysicsLocation(part.origin().add(offset));
            body.setEnableSleep(false);
            body.setFriction(1f);
            body.setDamping(0.04f, 0.04f);
            space.addCollisionObject(body);
            bodies[i] = body;
            if (part.parent() < 0) {
                continue;
            }
            Vector3f pivot = part.origin().subtract(parts.get(part.parent()).origin());
            New6Dof joint = new New6Dof(bodies[part.parent()], body, pivot, zero, basis, basis, RotationOrder.XYZ);
            for (int axis = 3; axis < 6; axis++) {
                joint.set(MotorParam.LowerLimit, axis, axis == part.freeAxis() ? 1 : 0);
                joint.set(MotorParam.UpperLimit, axis, axis == part.freeAxis() ? -1 : 0);
            }
            joint.setCollisionBetweenLinkedBodies(false);
            space.addJoint(joint);
        }
        return bodies[0];
    }

    private static PhysicsCollisionObject addMultiBody(MultiBodySpace space, List<Part> parts, Vector3f offset) {
        Part base = parts.getFirst();
        MultiBody body = new MultiBody(parts.size() - 1, base.mass(), base.inertia(), false, false);
        body.setBaseLocation(base.origin().add(offset));
        var baseCollider = body.addBaseCollider(base.shape());
        baseCollider.setPhysicsLocation(base.origin().add(offset));
        baseCollider.setFriction(1f);
        MultiBodyLink[] links = new MultiBodyLink[parts.size()];
        Quaternion orientation = new Quaternion();
        Vector3f zero = new Vector3f();
        for (int i = 1; i < parts.size(); i++) {
            Part part = parts.get(i);
            MultiBodyLink parent = links[part.parent()]; // null denotes the base
            Vector3f pivot = part.origin().subtract(parts.get(part.parent()).origin());
            MultiBodyLink link = part.freeAxis() == FIXED
                    ? body.configureFixedLink(part.mass(), part.inertia(), parent, orientation, pivot, zero)
                    : body.configureRevoluteLink(part.mass(), part.inertia(), parent, orientation,
                            part.freeAxis() == X_ROT ? Vector3f.UNIT_X : Vector3f.UNIT_Y, pivot, zero, true);
            links[i] = link;
            var collider = link.addCollider(part.shape());
            collider.setPhysicsLocation(part.origin().add(offset));
            collider.setFriction(1f);
        }
        space.addMultiBody(body);
        return baseCollider;
    }
}
