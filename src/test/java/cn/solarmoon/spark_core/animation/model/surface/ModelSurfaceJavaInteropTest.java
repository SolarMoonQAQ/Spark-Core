package cn.solarmoon.spark_core.animation.model.surface;

import cn.solarmoon.spark_core.animation.anim.StubAnimatable;
import cn.solarmoon.spark_core.animation.model.ModelIndex;
import cn.solarmoon.spark_core.animation.model.ModelInstance;
import cn.solarmoon.spark_core.animation.model.origin.OBone;
import cn.solarmoon.spark_core.animation.model.origin.ODecal;
import cn.solarmoon.spark_core.animation.model.origin.OMesh;
import cn.solarmoon.spark_core.animation.model.origin.OMeshPolygon;
import cn.solarmoon.spark_core.animation.model.origin.OMeshVertex;
import cn.solarmoon.spark_core.animation.model.origin.OModel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证 Java 调用方能直接串起查询、投影与重建，并省略可选参数。 */
class ModelSurfaceJavaInteropTest {
    @Test
    void raycastsAndProjectsWithDefaultArgumentsFromJava() {
        var id = new ModelIndex("test", ResourceLocation.fromNamespaceAndPath("spark_core", "surface_java"));
        var z = new Vec3(0, 0, 1);
        var triangle = new OMeshPolygon(List.of(
            new OMeshVertex(new Vec3(-1, -1, 0), z, Vec2.ZERO),
            new OMeshVertex(new Vec3(1, -1, 0), z, Vec2.ZERO),
            new OMeshVertex(new Vec3(0, 1, 0), z, Vec2.ZERO)
        ));
        var mesh = new OMesh(true, 16, 16, List.of(triangle));
        var panel = new OBone("panel", null, Vec3.ZERO, Vec3.ZERO, new LinkedHashMap<>(), List.of(), mesh);
        OModel.getORIGINS().put(id, new OModel(16, 16, new LinkedHashMap<>(Map.of("panel", panel))));
        try {
            var model = new ModelInstance(new StubAnimatable(), id);
            Matrix4f root = model.getPose().getBonePose("panel").getLocalTransformMatrix();
            SurfaceHit hit = ModelSurfaceQuery.raycast(model, z, z.scale(-1));
            assertNotNull(hit);
            assertEquals(hit, ModelSurfaceQuery.raycast(model, root, z, z.scale(-1)));
            assertTrue(ModelDecalProjection.projectorAtHit(hit).equals(new Matrix4d(root), 1e-12));

            var origin = new ODecal(id.getLocation(), 1.0, 1.0, 1.0);
            ModelDecal decal = ModelDecalProjection.projectAlongSegment(origin, model, z, z.scale(-1));
            assertNotNull(decal);
            assertSame(origin, decal.getOrigin());
            assertEquals("panel", decal.getBones().getFirst().getBoneName());
            var vertices = decal.getBones().getFirst().getMesh().getVertices();
            assertSame(vertices, decal.getBones().getFirst().getMesh().getVertices());
            assertEquals(vertices, ModelDecalProjection.project(origin, model, root).getBones().getFirst().getMesh().getVertices());
            assertEquals(vertices, ModelDecalProjection.projectAtHit(origin, model, hit).getBones().getFirst().getMesh().getVertices());
            assertEquals(vertices, ModelDecalProjection.rebuild(decal, model).getBones().getFirst().getMesh().getVertices());
            var decalId = UUID.randomUUID();
            assertNull(model.getDecal(decalId));
            assertSame(decal, model.addDecal(decalId, decal));
            assertSame(decal, model.getDecal(decalId));
            assertSame(decal, model.removeDecal(decalId));
            assertNull(model.getDecal(decalId));
            model.clearDecals();
        } finally {
            OModel.getORIGINS().remove(id);
        }
    }
}
