import com.jme3.bullet.PhysicsSpace;
import com.jme3.bullet.PhysicsTickListener;
import com.jme3.bullet.RotaryGraph;
import com.jme3.bullet.RotaryGraph.Builder;
import com.jme3.bullet.RotaryGraph.Rotor;
import com.jme3.bullet.RotaryGraph.Status;
import com.jme3.bullet.RotationOrder;
import com.jme3.bullet.collision.shapes.BoxCollisionShape;
import com.jme3.bullet.collision.shapes.SphereCollisionShape;
import com.jme3.bullet.joints.New6Dof;
import com.jme3.bullet.joints.motors.MotorParam;
import com.jme3.bullet.objects.PhysicsRigidBody;
import com.jme3.bullet.util.NativeLibrary;
import com.jme3.math.Matrix3f;
import com.jme3.math.Vector3f;

import java.nio.file.Path;

/** Standalone ABI and physics regression. Do not initialize the Minecraft runtime. */
public final class RotaryGraphRepro {
    static final float H = .01f;
    static void near(double actual, double expected) {
        if (!(Math.abs(actual-expected) <= 2e-7 * Math.max(1, Math.abs(expected))))
            throw new AssertionError(actual + " != " + expected);
    }
    static void check(boolean b) {
        if (!b) throw new AssertionError();
    }
    static void state(RotaryGraph g, Status s) {
        if (g.status() != s) throw new AssertionError("Expected " + s + ", got " + g.status());
    }
    static void reject(Runnable f) {
        try { f.run(); } catch (IllegalStateException | IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid operation accepted");
    }

    static class Rig implements AutoCloseable {
        final PhysicsSpace space = new PhysicsSpace(PhysicsSpace.BroadphaseType.DBVT);
        final PhysicsRigidBody housing = body(0);
        Rig() {
            check(RotaryGraph.isSupported(space));
            space.setGravity(new Vector3f());
            space.getSolverInfo().setNumIterations(50);
        }
        PhysicsRigidBody body(float x) {
            var body = new PhysicsRigidBody(new BoxCollisionShape(new Vector3f(.5f,.5f,.5f)),600);
            body.setPhysicsLocation(new Vector3f(x,0,0));
            space.addCollisionObject(body);
            return body;
        }
        New6Dof wheel(float x) {
            var wheel = new PhysicsRigidBody(new SphereCollisionShape(.5f),10);
            wheel.setFriction(1);
            wheel.setPhysicsLocation(new Vector3f(x,0,0));
            space.addCollisionObject(wheel);
            return connect(housing, wheel, x);
        }
        New6Dof connect(PhysicsRigidBody a, PhysicsRigidBody b, float offset) {
            New6Dof j = new New6Dof(a, b, new Vector3f(offset,0,0), new Vector3f(),
                    new Matrix3f(), new Matrix3f(), RotationOrder.XZY);
            for (int i = 0; i < 6; ++i) {
                j.set(MotorParam.LowerLimit, i, i == 3 ? 1 : 0);
                j.set(MotorParam.UpperLimit, i, i == 3 ? -1 : 0);
            }
            j.setCollisionBetweenLinkedBodies(false);
            space.addJoint(j);
            return j;
        }
        void step() { space.update(H, 0); }
        public void close() { space.destroy(); }
    }

    static void absoluteSpeed() {
        for (double rpm : new double[]{0, 50, 3000, -3000}) {
            try (var r = new Rig()) {
                double w = rpm * Math.PI / 30;
                r.housing.setAngularVelocity(new Vector3f(1,0,0));
                var b = new Builder();
                var rotor = new Rotor(.3,w);
                var p = b.absoluteRotor(rotor, r.housing);
                var q = b.rotor(new Rotor(.2,w), r.housing, 1,0,0);
                var g = b.attach(r.space);
                r.step();
                state(g,Status.SOLVED);
                near(g.omega(p),w);
                near(g.omega(q),w-1);
                near(rotor.absoluteOmega(),w);
                near(rotor.momentum(),.3*w);
                near(rotor.kineticEnergy(),.15*w*w);
                System.out.printf("housing=1 rad/s, absolute=%.5f rpm, mounted=%.5f rpm%n",
                        g.omega(p)*30/Math.PI,g.omega(q)*30/Math.PI);
                g.torque(p,-60);
                r.step();
                near(g.omega(p),w-60*H/.3);
                near(r.housing.getAngularVelocityDp(null).x,1);
                g.close();
            }
        }
    }

    static void absoluteBackdrive() {
        try (var r = new Rig()) {
            var j = r.wheel(1);
            var b = new Builder();
            var rotor = new Rotor(.3,0);
            var p = b.absoluteRotor(rotor,r.housing);
            var wheel = b.axle(j,0,1);
            var row = b.clutch(p.times(1),wheel.times(-1));
            var g = b.attach(r.space);
            j.getBodyB().applyTorqueImpulse(new Vector3f(-2,0,0));
            g.capacity(row,380);
            r.step();
            state(g,Status.SOLVED);
            // Unit wheel inertia, 100 kg m^2 hub. Only the axle reacts on the hub.
            double impulse = -2/(1/.3 + 1 + 1./100);
            near(g.impulse(p),impulse);
            near(rotor.momentum(),impulse);
            near(g.omega(p),rotor.absoluteOmega());
            near(g.omega(wheel),g.omega(p));
            near(r.housing.getAngularVelocityDp(null).x,impulse/100);
            near(g.slip(row),0);
            g.close();
        }
    }

    static void rebind() {
        try (var r = new Rig()) {
            var rotor = new Rotor(.3, 0);
            var b = new Builder();
            var e = b.rotor(rotor, r.housing, 1,0,0);
            var g = b.attach(r.space);
            g.torque(e, 100);
            r.step();
            state(g, Status.SOLVED);
            near(rotor.momentum(), 100*H);
            near(r.housing.getAngularVelocityDp(null).x, -H);
            var replacement = new Builder();
            var f = replacement.rotor(rotor, r.housing, 1,0,0);
            reject(() -> replacement.attach(r.space));
            var next = RotaryGraph.replace(r.space, new RotaryGraph[]{g}, replacement)[0];
            state(g,Status.DETACHED);
            reject(() -> g.torque(e,1));
            reject(() -> next.torque(e,1));
            r.step();
            state(next,Status.SOLVED);
            near(rotor.absoluteOmega(), 100*H/.3);
            near(next.omega(f), rotor.absoluteOmega()+H);
            near(next.impulse(f),0);
            near(.5*rotor.momentum()*rotor.absoluteOmega(), 1/.6);
            r.space.destroy();
            state(next,Status.DETACHED);
            check(!rotor.isAttached());
            System.out.printf("rebind: momentum=%.9f Nms, spin=%.9f rad/s%n", rotor.momentum(),rotor.absoluteOmega());
        }
    }

    static void differential(boolean contact, int iterations) {
        try (var r = new Rig()) {
            r.space.getSolverInfo().setNumIterations(iterations);
            var jl = r.wheel(-1);
            var jr = r.wheel(1);
            var b = new Builder();
            var rotor = new Rotor(.3,0);
            var e = b.rotor(rotor,r.housing,1,0,0);
            var l = b.axle(jl,0,1);
            var w = b.axle(jr,0,1);
            var row = b.clutch(e.times(1),l.times(-.5),w.times(-.5));
            var g = b.attach(r.space);
            g.ratio(row,4);
            g.capacity(row,380);
            if (contact) {
                var pad = new PhysicsRigidBody(new BoxCollisionShape(new Vector3f(.4f,.5f,2)),0);
                pad.setFriction(1);
                pad.setPhysicsLocation(new Vector3f(-1,-1,0));
                r.space.addCollisionObject(pad);
                for (var rb : new PhysicsRigidBody[]{r.housing,jl.getBodyB(),jr.getBodyB()})
                    rb.setLinearVelocity(new Vector3f(0,-1,2));
            } else jl.getBodyB().applyTorqueImpulse(new Vector3f(2,0,0));
            r.step();
            state(g,Status.SOLVED);
            near(g.impulse(l),g.impulse(w));
            near(g.impulse(l),2*g.multiplier(row));
            near(g.slip(row),0);
            near(rotor.momentum(),-g.multiplier(row));
            if (contact) {
                check(r.space.listManifoldIds().length > 0 && g.omega(e) > 1);
            } else {
                near(g.multiplier(row),-4/(1/.30+8+.09));
                near(g.omega(l)-g.omega(w),2);
                near(rotor.momentum()+100*r.housing.getAngularVelocityDp(null).x
                        +jl.getBodyB().getAngularVelocityDp(null).x+jr.getBodyB().getAngularVelocityDp(null).x,2);
            }
            System.out.printf("open diff: contact=%b iterations=%d same-step spin=%.8f L/R=%.8f/%.8f%n",
                    contact,g.iterations(),g.omega(e),g.impulse(l),g.impulse(w));
            if (iterations == 1) {
                check(g.iterations() == 1);
                return;
            }
            r.step();
            near(g.multiplier(row),0);
            g.ratio(row,-4);
            g.capacity(row,3);
            r.space.update(.005f,0);
            near(Math.abs(g.multiplier(row)),.015);
            near(g.impulse(l),-2*g.multiplier(row));
            var brake = jl.getRotationMotor(0);
            brake.setMotorEnabled(true);
            double saved = rotor.momentum();
            g.torque(e,100);
            r.step();
            state(g,Status.INVALID_BINDING);
            near(rotor.momentum(),saved);
            reject(() -> g.omega(l));
            brake.setMotorEnabled(false);
            r.step();
            state(g,Status.SOLVED);
            near(rotor.momentum(),saved);
        }
    }

    static void splitMerge() {
        try (var r = new Rig()) {
            var m = new Rotor(.3,0);
            var a = new Rotor(.12,0);
            var b = new Builder();
            var p = b.rotor(m,r.housing,1,0,0);
            var c = new Builder();
            var q = c.rotor(a,r.housing,1,0,0);
            var split = RotaryGraph.replace(r.space,new RotaryGraph[0],b,c);
            split[0].torque(p,90);
            split[1].torque(q,-45);
            r.step();
            near(m.momentum(),90*H);
            near(a.momentum(),-45*H);
            var join = new Builder();
            var pm = join.rotor(m,r.housing,1,0,0);
            var pa = join.rotor(a,r.housing,1,0,0);
            var row = join.clutch(pm.times(1), pa.times(-1));
            var g = RotaryGraph.replace(r.space,split,join)[0];
            g.capacity(row,10);
            r.step();
            near(g.multiplier(row),10*H);
            near(m.momentum(),80*H);
            near(a.momentum(),-35*H);
            g.capacity(row,380);
            r.step();
            near(g.slip(row),0);
            near(m.momentum()+a.momentum(),45*H);
            var l = new Builder();
            var w = new Builder();
            l.rotor(m,r.housing,1,0,0);
            w.rotor(a,r.housing,1,0,0);
            RotaryGraph.replace(r.space,new RotaryGraph[]{g},l,w);
            r.step();
            near(m.momentum()+a.momentum(),45*H);
        }
    }

    static void isolation(int batch) {
        try (var r = new Rig()) {
            r.space.getSolverInfo().setMinBatch(batch);
            var other = r.body(6);
            var b = new Builder();
            var m = new Rotor(.3,0);
            var p = b.rotor(m,r.housing,1,0,0);
            var q = b.rotor(new Rotor(.2,0),other,1,0,0);
            var row = b.rigid(p.times(1),q.times(-1));
            var bad = b.attach(r.space);
            var c = new Builder();
            var live = new Rotor(1,0);
            var u = c.rotor(live,other,1,0,0);
            var good = c.attach(r.space);
            bad.torque(p,120);
            good.torque(u,20);
            r.step();
            state(bad,Status.DIFFERENT_ISLANDS);
            state(good,Status.SOLVED);
            near(m.momentum(),0);
            near(live.momentum(),20*H);
            r.connect(r.housing,other,6);
            bad.torque(p,120);
            r.step();
            state(bad,Status.SOLVED);
            near(bad.slip(row),0);
            check(m.momentum() > 0);
            var jl = r.wheel(-1);
            var wheel = new Builder();
            var axle = wheel.axle(jl,0,1);
            wheel.clutch(axle.times(1));
            var doomed = wheel.attach(r.space);
            r.space.addTickListener(new PhysicsTickListener() {
                public void prePhysicsTick(PhysicsSpace space, float dt) {
                    space.removeJoint(jl);
                }
                public void physicsTick(PhysicsSpace space, float dt) {
                    state(doomed, Status.INVALID_BINDING);
                    state(good, Status.SOLVED);
                }
            });
            good.torque(u,20);
            r.step();
            near(live.momentum(),40*H);
        }
    }

    static void large() {
        try (var r = new Rig()) {
            var b = new Builder();
            var m = new Rotor(.3,0);
            var e = b.rotor(m,r.housing,1,0,0);
            var clutch = new RotaryGraph.Row[8];
            for (int i=0; i<8; ++i) {
                var w = b.axle(r.wheel((i-4)*2+(i<4?0:2)),0,1);
                clutch[i] = b.clutch(e.times(1),w.times(-51.81));
            }
            var graph = b.attach(r.space);
            for (int step = 0; step < 50; ++step) {
                graph.torque(e,100);
                for (int i=0; i<8; ++i) graph.capacity(clutch[i],i==0 ? .001 : 380);
                r.step();
                state(graph,Status.SOLVED);
                near(graph.multiplier(clutch[0]),.001*H);
                for (int i=1; i<8; ++i) near(graph.slip(clutch[i]),0);
            }
            var dup = new Builder();
            var t = dup.rotor(new Rotor(.4,0),r.housing,1,0,0);
            dup.rigid(t.times(1));
            dup.rigid(t.times(-2));
            var singular = dup.attach(r.space);
            r.step();
            state(singular, Status.SINGULAR);
            state(graph,Status.SOLVED);
        }
    }

    static void dualFlow() {
        try (var r = new Rig()) {
            var b = new Builder();
            var main = b.rotor(new Rotor(.30,0),r.housing,1,0,0);
            var boost = b.rotor(new Rotor(.12,0),r.housing,1,0,0);
            var bus = b.rotor(new Rotor(.05,0),r.housing,1,0,0);
            var steer = b.rotor(new Rotor(.14,0),r.housing,1,0,0);
            var l = b.axle(r.wheel(-1),0,1);
            var w = b.axle(r.wheel(1),0,1);
            var a = b.clutch(main.times(1),bus.times(-1));
            var c = b.clutch(boost.times(1),bus.times(-1.5));
            var dl = b.rigid(bus.times(.125),steer.times(-.25),l.times(-1));
            var dr = b.rigid(bus.times(.125),steer.times(.25),w.times(-1));
            var g = b.attach(r.space);
            for (int i=0; i<100; ++i) {
                g.torque(main,90);
                g.torque(boost,55);
                g.torque(steer,40);
                g.capacity(a,380);
                if (i<50) g.capacity(c,15);
                r.step();
                state(g,Status.SOLVED);
                near(g.slip(dl),0);
                near(g.slip(dr),0);
                near(g.impulse(bus),g.multiplier(a)+1.5*g.multiplier(c)-.125*(g.impulse(l)+g.impulse(w)));
                near(g.impulse(steer),.25*(g.impulse(l)-g.impulse(w)));
                if (i==0) {
                    near(g.impulse(l),-.06828356);
                    near(g.impulse(w),.69235420);
                }
                if (i>=50) near(g.multiplier(c),0);
            }
            System.out.println("two engines + dual flow: 100 substeps, clutch B opened at 51");
        }
    }

    // Independent two-dimensional box minimum. Examine the stationary point
    // and the minimum on each of the four edges, including endpoints.
    static double[] minimum(double a, double b, double d, double u, double v, double l, double m) {
        double det = a*d-b*b;
        double x = (d*u-b*v)/det, y = (a*v-b*u)/det;
        if (Math.abs(x)<=l && Math.abs(y)<=m) return new double[]{x,y};
        double best = Double.POSITIVE_INFINITY;
        double[] p = new double[2];
        for (int edge=0; edge<4; ++edge) {
            double sign = (edge&1)==0 ? -1 : 1;
            if (edge<2) {
                x = sign*l;
                y = Math.max(-m, Math.min(m,(v-b*x)/d));
            } else {
                y = sign*m;
                x = Math.max(-l, Math.min(l,(u-b*y)/a));
            }
            double cost = .5*(a*x*x+d*y*y)+b*x*y-u*x-v*y;
            if (cost<best) { best = cost; p[0] = x; p[1] = y; }
        }
        return p;
    }

    static void reference() {
        try (var r = new Rig()) {
            // Cube housing, mass 600 kg and Ixx=100. All rotors point along X.
            var b = new Builder();
            var m = new Rotor(.30,0);
            var n = new Rotor(.10,0);
            var o = new Rotor(.80,0);
            var e = b.rotor(m,r.housing,1,0,0);
            var f = b.rotor(n,r.housing,1,0,0);
            var t = b.rotor(o,r.housing,1,0,0);
            var first = b.clutch(e.times(1),t.times(-1));
            var second = b.clutch(f.times(1),t.times(-1));
            var g = b.attach(r.space);
            var random = new java.util.Random(2701);
            double maxP = 0, maxEnergy = 0;
            for (int k=0; k<512; ++k) {
                double s = k%3==0 ? -2 : 1.5, q = k%5==0 ? -1 : 4;
                double l = k%11==0 ? 0 : 400*random.nextDouble();
                double j = k%7==0 ? 0 : 250*random.nextDouble();
                double ta = random.nextDouble()*440-220, tb = random.nextDouble()*360-180;
                double tc = random.nextDouble()*900-450;
                g.ratio(first,s);
                g.ratio(second,q);
                g.capacity(first,l);
                g.capacity(second,j);
                g.torque(e,ta);
                g.torque(f,tb);
                g.torque(t,tc);
                double x = m.absoluteOmega()+ta*H/m.inertia;
                double y = n.absoluteOmega()+tb*H/n.inertia;
                double z = o.absoluteOmega()+tc*H/o.inertia;
                double h = r.housing.getAngularVelocityDp(null).x-(ta+tb+tc)*H/100;
                double u = x-h-s*(z-h), v = y-h-q*(z-h);
                double[] p = minimum(1/m.inertia+s*s/o.inertia+(1-s)*(1-s)/100,
                        s*q/o.inertia+(1-s)*(1-q)/100,1/n.inertia+q*q/o.inertia+(1-q)*(1-q)/100,
                        u,v,l*H,j*H);
                double free = .5*(m.inertia*x*x+n.inertia*y*y+o.inertia*z*z+100*h*h);
                r.step();
                state(g,Status.SOLVED);
                maxP = Math.max(maxP,Math.max(Math.abs(g.multiplier(first)-p[0]),Math.abs(g.multiplier(second)-p[1])));
                double hub = r.housing.getAngularVelocityDp(null).x;
                double end = .5*(m.momentum()*m.absoluteOmega()+n.momentum()*n.absoluteOmega()
                        +o.momentum()*o.absoluteOmega()+100*hub*hub);
                double dissipated = .5*((u+g.slip(first))*p[0]+(v+g.slip(second))*p[1]);
                check(dissipated>=-1e-9);
                maxEnergy = Math.max(maxEnergy,Math.abs(free-end-dissipated));
            }
            System.out.printf("512 box cases: max impulse error=%.3g Nms, energy residual=%.3g J%n",maxP,maxEnergy);
            check(maxP<1e-9 && maxEnergy<1e-8);
        }
    }

    static void brake() {
        try (var r = new Rig()) {
            var b = new Builder();
            var rotor = new Rotor(.25,2);
            var p = b.rotor(rotor,r.housing,1,0,0);
            var brake = b.clutch(p.times(1));
            var g = b.attach(r.space);
            double energy = .5, lost = 0, speed = rotor.absoluteOmega();
            for (int i=0; i<20; ++i) {
                g.capacity(brake,4);
                r.step();
                state(g,Status.SOLVED);
                double hub = r.housing.getAngularVelocityDp(null).x;
                double now = .5*rotor.absoluteOmega()*rotor.momentum()+50*hub*hub;
                double heat = .5*(speed+g.omega(p))*g.multiplier(brake);
                check(heat >= -1e-12 && now <= energy+1e-12);
                near(energy,now+heat);
                near(rotor.momentum()+100*hub,.5);
                lost += heat;
                speed = g.omega(p);
                energy = now;
            }
            near(speed,0);
            near(lost+energy,.5);
            System.out.printf("brake: heat=%.9f J, residual=%.3g J%n",lost,lost+energy-.5);
        }
    }

    static void listenerSnapshots() {
        try (var r = new Rig()) {
            var events = new StringBuilder();
            var follower = new PhysicsTickListener() {
                public void prePhysicsTick(PhysicsSpace space, float dt) { events.append('B'); }
                public void physicsTick(PhysicsSpace space, float dt) { events.append('b'); }
            };
            r.space.addTickListener(new PhysicsTickListener() {
                public void prePhysicsTick(PhysicsSpace space, float dt) {
                    events.append('A');
                    space.removeTickListener(this);
                }
                public void physicsTick(PhysicsSpace space, float dt) { events.append('a'); }
            });
            r.space.addTickListener(follower);
            r.step();
            check(r.space.countTickListeners() == 1);
            r.step();
            r.space.removeTickListener(follower);
            r.step();
            check(r.space.countTickListeners() == 0 && events.toString().equals("ABbBb"));
        }
    }

    public static void main(String[] args) {
        java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING);
        System.load(Path.of(System.getProperty("mm.native")).toAbsolutePath().toString());
        check(NativeLibrary.isDoublePrecision() && !NativeLibrary.isThreadSafe());
        absoluteSpeed();
        absoluteBackdrive();
        rebind();
        listenerSnapshots();
        differential(false,50);
        differential(true,50);
        differential(true,1);
        splitMerge();
        isolation(1);
        isolation(128);
        large();
        dualFlow();
        reference();
        brake();
        System.out.println("Rotary graph ABI 2: PASS");
    }
}
