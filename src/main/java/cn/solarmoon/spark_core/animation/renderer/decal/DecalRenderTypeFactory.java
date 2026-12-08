package cn.solarmoon.spark_core.animation.renderer.decal;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderType;

/** 隔离 {@code RenderType.create} 的包私有返回类型，供 Kotlin 渲染器调用。 */
final class DecalRenderTypeFactory {

    private DecalRenderTypeFactory() {}

    /** 创建不参与破坏叠层、不在上传时排序的贴花三角形类型。 */
    static RenderType create(RenderType.CompositeState state) {
        return RenderType.create("spark_model_decal", DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.TRIANGLES, 1536, false, false, state);
    }
}
