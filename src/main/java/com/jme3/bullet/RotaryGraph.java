package com.jme3.bullet;

import com.jme3.bullet.joints.New6Dof;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.bullet.util.NativeLibrary;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * Joint and scalar spin constraints in a double precision SI space. All methods
 * run on the physics thread. Write controls before a substep or in prePhysicsTick.
 * Results are available at the start of physicsTick. The space owns attached
 * graphs. The application owns the rotors, including while disconnected.
 */
public final class RotaryGraph implements AutoCloseable {
    public enum Status {
        UNSTEPPED, SOLVED, INVALID_BINDING, DIFFERENT_ISLANDS,
        SINGULAR, SLEEPING, UNSUPPORTED, DETACHED
    }

    /** Persistent signed absolute angular velocity and polar moment of inertia. */
    public static final class Rotor {
        public final double inertia;
        private double angularVelocity;
        private RotaryGraph owner;

        /**
         * @param inertia polar moment in kg m^2
         * @param angularVelocity initial signed absolute angular velocity in rad/s
         */
        public Rotor(double inertia, double angularVelocity) {
            if (!(inertia > 0) || !Double.isFinite(inertia)
                    || !Double.isFinite(1 / inertia) || !Double.isFinite(angularVelocity))
                throw new IllegalArgumentException("Invalid rotor inertia or angular velocity");
            this.inertia = inertia;
            this.angularVelocity = angularVelocity;
        }

        public double absoluteOmega() { return angularVelocity; }
        public double momentum() { return inertia * angularVelocity; }
        public double kineticEnergy() { return 0.5 * momentum() * angularVelocity; }
        public boolean isAttached() { return owner != null; }
    }

    public static final class Port {
        private final Builder builder;
        private final int index;
        private final Rotor rotor;
        private final PhysicsRigidBody housing, wheel;
        private final New6Dof joint;
        private final long a, b, j;
        private final double x, y, z;

        private Port(Builder builder, Rotor rotor, PhysicsRigidBody housing,
                New6Dof joint, double x, double y, double z) {
            this.builder = builder;
            index = builder.ports.size();
            this.rotor = rotor;
            this.housing = housing;
            this.joint = joint;
            wheel = joint == null ? null : joint.getBodyB();
            a = housing.nativeId();
            b = wheel == null ? 0 : wheel.nativeId();
            j = joint == null ? 0 : joint.nativeId();
            this.x = x;
            this.y = y;
            this.z = z;
        }

        /** The coefficient maps port speed to row slip and row impulse back to the port. */
        public Term times(double coefficient) { return new Term(this, coefficient); }

        private boolean valid(PhysicsSpace space) {
            // Avoid boxing native IDs for the space maps on every substep.
            long world = space.nativeId();
            return housing.hasAssignedNativeObject() && housing.nativeId() == a && housing.spaceId() == world
                    && (joint == null || (joint.hasAssignedNativeObject() && joint.nativeId() == j
                    && joint.getPhysicsSpace() == space && wheel.hasAssignedNativeObject()
                    && wheel.nativeId() == b && wheel.spaceId() == world));
        }
    }

    public static final class Term {
        private final Port port;
        private final double coefficient;
        private Term(Port port, double coefficient) {
            this.port = port;
            this.coefficient = coefficient;
        }
    }

    public static final class Row {
        private final Builder builder;
        private final int index;
        private final boolean rigid;
        private final Term[] terms;

        private Row(Builder builder, boolean rigid, Term[] terms) {
            this.builder = builder;
            index = builder.rows.size();
            this.rigid = rigid;
            this.terms = terms.clone();
        }
    }

    /** A graph may include multiple dynamic housings in one simulation island. */
    public static final class Builder {
        private final ArrayList<Port> ports = new ArrayList<>();
        private final ArrayList<Row> rows = new ArrayList<>();
        private boolean used;

        /**
         * Use absolute speed for all rows. The body selects the simulation island
         * and participates in wakeup only. The scalar spin has no housing reaction.
         */
        public Port absoluteRotor(Rotor rotor, PhysicsRigidBody islandAnchor) {
            if (rotor == null || islandAnchor == null)
                throw new IllegalArgumentException("Expected a rotor and an island anchor");
            // ABI 2 reserves a zero axis for an independent scalar spin.
            return add(new Port(this, rotor, islandAnchor, null, 0, 0, 0));
        }

        /** Use speed relative to the housing and apply reaction on its local unit axis. */
        public Port rotor(Rotor rotor, PhysicsRigidBody housing, double x, double y, double z) {
            if (rotor == null || housing == null || !(Math.abs(x*x + y*y + z*z - 1) < 1e-8))
                throw new IllegalArgumentException("Expected a rotor, housing and unit axis");
            return add(new Port(this, rotor, housing, null, x, y, z));
        }

        /** Bind sign times B-minus-A angular velocity on joint axis 0, 1 or 2. */
        public Port axle(New6Dof joint, int axis, int sign) {
            if (joint == null || joint.getBodyA() == null || joint.getBodyB() == null
                    || axis < 0 || axis > 2 || (sign != 1 && sign != -1))
                throw new IllegalArgumentException("Expected a two-body joint, axis and sign");
            return add(new Port(this, null, joint.getBodyA(), joint, axis, sign, 0));
        }

        private Port add(Port p) {
            if (used || ports.size() >= 128) throw new IllegalStateException("Builder closed or too many ports");
            ports.add(p);
            return p;
        }

        /** Unbounded ideal speed relation. */
        public Row rigid(Term... terms) { return row(true, terms); }

        /** Symmetric impulse limit, including single-port brakes. Zero capacity opens this row. */
        public Row clutch(Term... terms) { return row(false, terms); }

        private Row row(boolean hard, Term[] terms) {
            if (used || rows.size() >= 128) throw new IllegalStateException("Builder closed or too many rows");
            if (terms.length == 0 || (!hard && terms[0].coefficient != 1))
                throw new IllegalArgumentException("Capacity is defined at the first port with coefficient +1");
            for (int i = 0; i < terms.length; ++i) {
                Term t = terms[i];
                if (t.port.builder != this || !Double.isFinite(t.coefficient) || t.coefficient == 0)
                    throw new IllegalArgumentException("Foreign port or invalid coefficient");
                for (int j = 0; j < i; ++j)
                    if (terms[j].port == t.port) throw new IllegalArgumentException("Repeated port");
            }
            Row result = new Row(this, hard, terms);
            rows.add(result);
            return result;
        }

        /** Attach to the space. Empty row sets are valid for free rotors. */
        public RotaryGraph attach(PhysicsSpace space) {
            return replace(space, new RotaryGraph[0], this)[0];
        }
    }

    private static final Status[] STATES = Status.values();
    private final PhysicsSpace space;
    private final Builder def;
    private final int n, m;
    private final double[] input, output;
    private final PhysicsRigidBody[] bodies;
    private long lastStep;
    private Status status = Status.UNSTEPPED;

    private RotaryGraph(PhysicsSpace space, Builder def) {
        this.space = space;
        this.def = def;
        n = def.ports.size();
        m = def.rows.size();
        ArrayList<PhysicsRigidBody> unique = new ArrayList<>();
        for (Port p : def.ports) {
            if (!unique.contains(p.housing)) unique.add(p.housing);
            if (p.wheel != null && !unique.contains(p.wheel)) unique.add(p.wheel);
        }
        bodies = unique.toArray(new PhysicsRigidBody[unique.size()]);
        input = new double[1 + 2*n + 2*m];
        output = new double[3 + 3*n + 2*m];
        Arrays.fill(input, 1 + 2*n + m, input.length, 1);
        resetCommands();
    }

    /** Detect the native ABI without making stock platforms unable to run ordinary physics. */
    public static boolean isSupported(PhysicsSpace space) {
        if (space == null || !space.hasAssignedNativeObject() || space.getSolverType() != SolverType.SI)
            return false;
        try {
            return abi(space.nativeId()) == 2;
        } catch (UnsatisfiedLinkError absent) {
            return false;
        }
    }

    /**
     * Atomically exchange a set of graphs, including splits and merges. Validation
     * precedes detachment. A rotor or physical wheel has one owner per substep.
     * No native address is used as an application persistence key.
     */
    public static RotaryGraph[] replace(PhysicsSpace space, RotaryGraph[] retire, Builder... install) {
        if (!isSupported(space)) throw new UnsupportedOperationException("Rotary ABI 2 requires Dp SI");
        Registry registry = space.rotary;
        registry.checkThread(space);
        ArrayList<RotaryGraph> next = new ArrayList<>(registry.graphs);
        for (RotaryGraph old : retire)
            if (!next.remove(old)) throw new IllegalArgumentException("Unknown graph");
        RotaryGraph[] made = new RotaryGraph[install.length];
        for (int i = 0; i < install.length; ++i) {
            Builder b = install[i];
            if (b.used || b.ports.isEmpty()) throw new IllegalStateException("Empty or reused builder");
            next.add(made[i] = new RotaryGraph(space, b));
        }
        IdentityHashMap<Object, Port> owners = new IdentityHashMap<>();
        for (RotaryGraph graph : next) {
            for (Port p : graph.def.ports) {
                if (!graph.def.used && !p.valid(space)) throw new IllegalArgumentException("Missing body or joint");
                if (p.rotor != null && p.rotor.owner != null && p.rotor.owner.space != space)
                    throw new IllegalStateException("Rotor belongs to another space");
                if (owners.put(p.rotor != null ? p.rotor : p.wheel, p) != null)
                    throw new IllegalArgumentException("Multiple writers for one rotor or wheel");
            }
        }
        for (RotaryGraph old : retire) old.release();
        for (RotaryGraph g : made) {
            g.def.used = true;
            for (Port p : g.def.ports) if (p.rotor != null) p.rotor.owner = g;
        }
        registry.graphs = next;
        registry.dirty = true;
        return made;
    }

    private void release() {
        for (Port p : def.ports) if (p.rotor != null) p.rotor.owner = null;
        status = Status.DETACHED;
    }

    @Override
    public void close() {
        if (status != Status.DETACHED) replace(space, new RotaryGraph[]{this});
    }

    private void resetCommands() {
        Arrays.fill(input, 1, 1 + n, 0);
        for (int i = 0; i < m; ++i) input[1 + 2*n + i] = def.rows.get(i).rigid ? -1 : 0;
    }

    private void writable(Builder owner, double value) {
        if (owner != def || !Double.isFinite(value)) throw new IllegalArgumentException("Foreign handle or nonfinite value");
        if (status == Status.DETACHED || space.rotary.pending || Thread.currentThread() != space.rotary.thread)
            throw new IllegalStateException("Wrong thread, phase or detached graph");
    }

    /** Set source torque in N m for one substep, with an opposite housing reaction. */
    public void torque(Port rotor, double nm) {
        writable(rotor.builder, nm);
        if (rotor.rotor == null) throw new IllegalArgumentException("Expected a rotor");
        input[1 + rotor.index] = nm;
    }

    /** Set a friction capacity in N m for one substep. Unspecified capacities default to zero. */
    public void capacity(Row row, double nm) {
        writable(row.builder, nm);
        if (row.rigid || nm < 0) throw new IllegalArgumentException("Expected a nonnegative clutch capacity");
        input[1 + 2*n + row.index] = nm;
    }

    /** Persistently multiply every coefficient after the first by this signed gear ratio. */
    public void ratio(Row row, double ratio) {
        writable(row.builder, ratio);
        if (ratio == 0 || row.terms.length < 2) throw new IllegalArgumentException("Open a clutch for neutral");
        input[1 + 2*n + m + row.index] = ratio;
    }

    public Status status() { return status; }
    public long step() { return lastStep; }
    private double result(Builder owner, int i) {
        if (owner != def || status != Status.SOLVED || space.rotary.pending)
            throw new IllegalStateException("No solved result for this handle");
        return output[i];
    }
    public double dt() { return result(def, 1); }
    public int iterations() { return (int) result(def, 2); }
    /** Port speed in rad/s, absolute for absoluteRotor and relative for rotor and axle. */
    public double omega(Port port) { return result(port.builder, 3 + n + port.index); }
    /** Net constraint impulse, excluding applied source torque, in N m s. */
    public double impulse(Port port) { return result(port.builder, 3 + 2*n + port.index); }
    /** Signed transmitted impulse p in N m s. The ports receive -C^T p for row coefficients C. */
    public double multiplier(Row row) { return result(row.builder, 3 + 3*n + row.index); }
    /** Final relative speed C omega in rad/s. A sliding clutch opposes this motion. */
    public double slip(Row row) { return result(row.builder, 3 + 3*n + m + row.index); }

    // World-owned staging buffers. Only structural changes allocate or transmit bindings.
    static final class Registry {
        private Thread thread;
        private ArrayList<RotaryGraph> graphs = new ArrayList<>();
        private boolean dirty, pending;
        private long step;
        private double[] commands, results;

        private void checkThread(PhysicsSpace space) {
            if (pending || NativeLibrary.jniEnvId() != space.jniEnvId()
                    || (thread != null && thread != Thread.currentThread()))
                throw new IllegalStateException("Use the physics thread outside the solve");
            thread = Thread.currentThread();
        }

        private boolean rebuild(PhysicsSpace space) {
            int ids = 0, shape = 0, inputs = 0, outputs = 0;
            for (RotaryGraph g : graphs) {
                ids += 2 + 3*g.n;
                shape += 4*g.n + (g.n+1)*g.m;
                inputs += g.input.length;
                outputs += g.output.length;
            }
            long[] bindings = new long[ids];
            double[] data = new double[shape];
            int k = 0, d = 0;
            for (RotaryGraph g : graphs) {
                bindings[k++] = g.n;
                bindings[k++] = g.m;
                for (Port p : g.def.ports) {
                    bindings[k++] = p.a;
                    bindings[k++] = p.b;
                    bindings[k++] = p.j;
                    data[d++] = p.rotor == null ? 0 : p.rotor.inertia;
                    data[d++] = p.x;
                    data[d++] = p.y;
                    data[d++] = p.z;
                }
                for (Row row : g.def.rows) {
                    data[d++] = row.terms[0].port.index;
                    for (Term term : row.terms) data[d + term.port.index] = term.coefficient;
                    d += g.n;
                }
            }
            commands = new double[inputs];
            results = new double[outputs];
            return configure(space.nativeId(), bindings, data);
        }

        void before(PhysicsSpace space) {
            if (!dirty && graphs.isEmpty()) return;
            if (dirty && !rebuild(space)) {
                fail();
                return;
            }
            dirty = false;
            if (graphs.isEmpty()) return;
            int offset = 0;
            for (int k = 0; k < graphs.size(); ++k) {
                RotaryGraph g = graphs.get(k);
                boolean valid = true, wake = g.status != Status.SOLVED && g.status != Status.SLEEPING;
                for (int i = 0; i < g.n; ++i) {
                    Port p = g.def.ports.get(i);
                    valid &= p.valid(space);
                    if (p.rotor != null) {
                        g.input[1 + g.n + i] = p.rotor.angularVelocity;
                        wake |= g.input[1 + i] != 0 || p.rotor.angularVelocity != 0;
                    }
                }
                if (valid && wake) for (PhysicsRigidBody body : g.bodies) {
                    if (!body.isDynamic()) { valid = false; break; }
                }
                if (valid && wake) for (PhysicsRigidBody body : g.bodies) body.activate();
                g.input[0] = valid ? 1 : 0;
                System.arraycopy(g.input, 0, commands, offset, g.input.length);
                offset += g.input.length;
                g.resetCommands();
            }
            pending = submit(space.nativeId(), ++step, commands);
            if (!pending) fail();
        }

        void after(PhysicsSpace space) {
            if (!pending) return;
            pending = false;
            if (!collect(space.nativeId(), step, results)) {
                fail();
                return;
            }
            int offset = 0;
            for (int k = 0; k < graphs.size(); ++k) {
                RotaryGraph g = graphs.get(k);
                System.arraycopy(results, offset, g.output, 0, g.output.length);
                offset += g.output.length;
                g.lastStep = step;
                g.status = STATES[(int) g.output[0]];
                if (g.status == Status.SOLVED) {
                    for (int i = 0; i < g.n; ++i) {
                        Port p = g.def.ports.get(i);
                        if (p.rotor != null) p.rotor.angularVelocity = g.output[3 + i];
                    }
                }
            }
        }

        private void fail() {
            dirty = true;
            for (RotaryGraph g : graphs) {
                g.resetCommands();
                g.status = Status.UNSUPPORTED;
            }
        }

        void clear(PhysicsSpace space) {
            if (pending) throw new IllegalStateException("Destroy during solve");
            for (RotaryGraph g : graphs) g.release();
            if (!graphs.isEmpty() || dirty) configure(space.nativeId(), new long[0], new double[0]);
            graphs.clear();
            dirty = false;
            commands = results = null;
            thread = null;
        }
    }

    private static native int abi(long space);
    private static native boolean configure(long space, long[] bindings, double[] shape);
    private static native boolean submit(long space, long step, double[] input);
    private static native boolean collect(long space, long step, double[] output);
}
