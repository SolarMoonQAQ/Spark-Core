package cn.solarmoon.spark_core.animation.skeleton.ik;

import cn.solarmoon.spark_core.animation.skeleton.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 两处独立输入共享一份关节姿态。无需模型、世界或原生关节。 */
public class AssemblySkeletonTest {
    @Test
    public void twoPartsSupplyOneReachTask() {
        var z = new Vector3f(0, 0, 1);
        var shoulder = JointDefinition.of(new JointAxis(z, true, -1, 2));
        var elbow = JointDefinition.of(new JointAxis(z, true, 0, 2.6f));
        var skeleton = new Skeleton(List.of(
                new SkeletonNode("chest", -1, JointDefinition.FIXED),
                new SkeletonNode("arm", 0, shoulder,
                        new Matrix4f().translation(.25f, 1, 0), new Matrix4f().translation(0, .1f, 0)),
                new SkeletonNode("forearm", 1, elbow,
                        new Matrix4f().translation(0, -.2f, 0), new Matrix4f().translation(0, .15f, 0))
        ));
        var grip = new SkeletonAnchor(2, new Matrix4f().translation(0, -.15f, 0));
        var rig = new SkeletonInstance(skeleton);
        var task = rig.bind(grip, skeleton.index("arm"));
        rig.beginStep();
        supplyAngle(rig.getBasePose(), 1, -.2f);
        supplyAngle(rig.getBasePose(), 2, .8f);
        rig.submit(task, new IKTarget(new Vector3f(.55f, .7f, 0)));
        rig.solve();

        var pose = rig.getPose();
        assertTrue(rig.result(task).getConverged());
        assertEquals(0f, pose.coordinates(1)[0], 1e-4f);
        assertEquals(Math.PI / 2, pose.coordinates(2)[0], 1e-4);
        assertEquals(.55f, pose.anchor(grip).m30(), 1e-5f);
        assertEquals(.7f, pose.anchor(grip).m31(), 1e-5f);
        assertEquals(32, rig.contributedAxes(1));
        assertEquals(32, rig.contributedAxes(2));
        assertEquals(.8f, rig.getBasePose().coordinates(2)[0]);

        rig.beginStep();
        supplyAngle(rig.getBasePose(), 2, .21f);
        rig.solve();
        assertFalse(rig.hasContribution(2));
        assertEquals(.21f, pose.coordinates(2)[0]);
    }

    private static void supplyAngle(SkeletonPose pose, int node, float radians) {
        pose.coordinates(node)[0] = radians;
        pose.compose(node);
    }
}
