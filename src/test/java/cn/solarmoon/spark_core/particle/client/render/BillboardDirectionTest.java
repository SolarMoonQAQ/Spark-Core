package cn.solarmoon.spark_core.particle.client.render;

import cn.solarmoon.spark_core.particle.common.data.ParticlePreset.BillboardMode;
import org.joml.Matrix3f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BillboardDirectionTest {
    @Test
    void selectedAxisFollowsDirectionEvenAtVerticalPoles() {
        var modes = new BillboardMode[]{BillboardMode.DIRECTION_X, BillboardMode.DIRECTION_Y, BillboardMode.DIRECTION_Z};
        var basis = new Matrix3f();
        for (int i = 0; i < modes.length; i++) {
            for (var v : new Vector3f[]{new Vector3f(2, 3, -4), new Vector3f(0, 1, 0), new Vector3f(0, -1, 0)}) {
                assertTrue(BillboardHelper.directionBasis(modes[i], v.x, v.y, v.z, basis));
                assertEquals(1, basis.determinant(), 1e-5);
                assertTrue(v.normalize().equals(basis.getColumn(i, new Vector3f()), 1e-5f));
            }
        }
    }

    @Test
    void invalidDirectionRequestsCameraFallback() {
        assertFalse(BillboardHelper.directionBasis(BillboardMode.DIRECTION_Z, 0, 0, 0, new Matrix3f()));
        assertFalse(BillboardHelper.directionBasis(BillboardMode.DIRECTION_X, Float.NaN, 2, 3, new Matrix3f()));
    }
}
