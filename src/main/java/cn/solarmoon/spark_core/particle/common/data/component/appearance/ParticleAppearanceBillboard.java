package cn.solarmoon.spark_core.particle.common.data.component.appearance;

import cn.solarmoon.spark_core.particle.common.data.IParticleComponentDefinition;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * 粒子公告板外观组件。
 * 控制粒子的尺寸、朝向相机模式、UV 和翻页书动画。
 * 对应 JSON key: minecraft:particle_appearance_billboard
 * 数值 UV 在加载时归一化，含表达式的 UV 保留像素值，交给粒子上下文求值。
 */
public class ParticleAppearanceBillboard implements IParticleComponentDefinition {

    private final String[] size;
    private final String faceCameraMode;
    private final UV uv;
    private final Flipbook flipbook;
    private final Direction direction;

    /** custom 为 null 时从速度取得方向，低于阈值时保留上一次有效方向。 */
    public record Direction(String[] custom, float minSpeedThreshold) {
        private static Direction parse(JsonObject obj) {
            if (obj != null && "custom_direction".equals(string(obj.get("mode"), ""))
                    && obj.get("custom_direction") instanceof JsonArray vector && vector.size() >= 3) {
                return new Direction(new String[]{string(vector.get(0), "0"), string(vector.get(1), "0"),
                        string(vector.get(2), "0")}, 0f);
            }
            float threshold = obj == null || !obj.has("min_speed_threshold") ? 0.01f
                    : obj.get("min_speed_threshold").getAsFloat();
            return new Direction(null, Math.max(0f, threshold));
        }
    }

    public Direction getDirection() { return direction; }

    public ParticleAppearanceBillboard(String[] size, String faceCameraMode, UV uv, Flipbook flipbook) {
        this(size, faceCameraMode, uv, flipbook, Direction.parse(null));
    }

    private ParticleAppearanceBillboard(String[] size, String faceCameraMode, UV uv, Flipbook flipbook, Direction direction) {
        this.direction = direction;
        this.size = size;
        this.faceCameraMode = faceCameraMode;
        this.uv = uv;
        this.flipbook = flipbook;
    }

    /**
     * 从 JSON 对象反序列化。
     */
    public static ParticleAppearanceBillboard fromJson(JsonObject json) {
        String[] size = readStringArray(json, "size", new String[]{"0.25", "0.25"});
        // 规范字段名是 facing_camera_mode；face_camera_mode 是早期拼写，保留兼容
        String faceCam = json.has("facing_camera_mode") ? json.get("facing_camera_mode").getAsString()
                : json.has("face_camera_mode") ? json.get("face_camera_mode").getAsString()
                : "rotate_xyz";

        UV uv = null;
        Flipbook flipbook = null;
        if (json.has("uv")) {
            JsonObject uvObj = json.getAsJsonObject("uv");
            // 基岩版格式: "uv": [32, 88], "uv_size": [8, 8], "texture_width": 128, "texture_height": 128
            float texW = uvObj.has("texture_width") ? uvObj.get("texture_width").getAsFloat() : 1f;
            float texH = uvObj.has("texture_height") ? uvObj.get("texture_height").getAsFloat() : 1f;
            if (!(texW > 0) || !Float.isFinite(texW)) texW = 1;
            if (!(texH > 0) || !Float.isFinite(texH)) texH = 1;
            String[] origin = readStringArray(uvObj, "uv", new String[]{"0", "0"});
            String[] extent = readStringArray(uvObj, "uv_size", new String[]{"1", "1"});
            uv = new UV(origin, extent, texW, texH);

            if (uvObj.has("flipbook")) {
                JsonObject fb = uvObj.getAsJsonObject("flipbook");
                // 规范字段名是大写 UV（base_UV/size_UV/step_UV），小写是早期拼写，两者都接受；
                // 与上面的 uv/uv_size 同为**像素**坐标，运行时按 texture_width/height 归一化。
                String[] baseUV = readStringPair(fb, "base_UV", "base_uv", new String[]{"0", "0"});
                String[] sizeUV = readStringPair(fb, "size_UV", "size_uv", new String[]{"1", "1"});
                String[] stepUV = readStringPair(fb, "step_UV", "step_uv", new String[]{"0", "0"});
                String fps = string(fb.get("frames_per_second"), string(fb.get("fps"), "1"));
                String maxFrame = fb.has("max_frame") ? fb.get("max_frame").getAsString() : "0";
                boolean stretch = fb.has("stretch_to_lifetime") && fb.get("stretch_to_lifetime").getAsBoolean();
                boolean loop = fb.has("loop") && fb.get("loop").getAsBoolean();
                flipbook = new Flipbook(baseUV, sizeUV, stepUV, fps, maxFrame, stretch, loop, texW, texH);
            }
        }

        return new ParticleAppearanceBillboard(size, faceCam, uv, flipbook,
                Direction.parse(json.getAsJsonObject("direction")));
    }

    /** 读取 JSON 数组为字符串数组；值不是数组或长度不足时返回默认值 */
    private static String[] readStringArray(JsonObject json, String key, String[] def) {
        JsonElement element = json.get(key);
        if (element == null || !element.isJsonArray()) return def;
        JsonArray arr = element.getAsJsonArray();
        if (arr.size() < 2) return def;
        return new String[]{string(arr.get(0), def[0]), string(arr.get(1), def[1])};
    }

    /** 读取二元素字符串数组，规范键名与旧键名都试；都不是数组时返回默认值 */
    private static String[] readStringPair(JsonObject json, String specKey, String legacyKey, String[] def) {
        return readStringArray(json, json.has(specKey) ? specKey : legacyKey, def);
    }

    private static String string(JsonElement value, String fallback) {
        if (value == null || !value.isJsonPrimitive() || value.getAsJsonPrimitive().isBoolean()) return fallback;
        String text = value.getAsString().trim();
        return text.isEmpty() ? fallback : text;
    }

    @Override
    public int order() {
        return 100;
    }

    // --- Inner classes ---

    /** 保留原有常量 UV 接口。动态配置使用 pixels，常量访问器提供静态分量的预览值。 */
    public static class UV {
        public record Pixels(String u, String v, String width, String height, float texW, float texH) {}
        private final Pixels pixels;
        private final float u0, v0, u1, v1;

        public UV(float u0, float v0, float u1, float v1) {
            this.u0 = u0; this.v0 = v0; this.u1 = u1; this.v1 = v1;
            this.pixels = null;
        }

        private UV(String[] origin, String[] extent, float texW, float texH) {
            String[] values = {origin[0], origin[1], extent[0], extent[1]};
            float[] constants = {0, 0, 1, 1};
            boolean dynamic = false;
            for (int i = 0; i < values.length; i++) {
                try {
                    constants[i] = Float.parseFloat(values[i]);
                } catch (NumberFormatException ignored) {
                    dynamic = true;
                }
            }
            pixels = dynamic ? new Pixels(origin[0], origin[1], extent[0], extent[1], texW, texH) : null;
            u0 = constants[0] / texW;
            v0 = constants[1] / texH;
            u1 = (constants[0] + constants[2]) / texW;
            v1 = (constants[1] + constants[3]) / texH;
        }

        public Pixels dynamicPixels() { return pixels; }
        public float getU0() { return u0; }
        public float getV0() { return v0; }
        public float getU1() { return u1; }
        public float getV1() { return v1; }
    }

    /**
     * 翻页书动画定义。
     * <p>
     * 所有数值字段均存储为 MoLang 表达式字符串（对齐 SBM），运行时编译求值，支持每粒子动态帧率和帧数。
     * UV 三元组为**像素**坐标，与同组件的 {@code uv}/{@code uv_size} 一致，运行时按纹理尺寸归一化。
     */
    public static class Flipbook {
        private final String baseU, baseV;
        private final String sizeX, sizeY;
        private final String stepX, stepY;
        private final String fps;
        private final String maxFrame;
        private final boolean stretchToLifetime;
        private final boolean loop;
        private final float textureWidth;
        private final float textureHeight;

        public Flipbook(String[] baseUV, String[] sizeUV, String[] stepUV,
                        String fps, String maxFrame,
                        boolean stretchToLifetime, boolean loop,
                        float textureWidth, float textureHeight) {
            this.baseU = baseUV[0]; this.baseV = baseUV[1];
            this.sizeX = sizeUV[0]; this.sizeY = sizeUV[1];
            this.stepX = stepUV[0]; this.stepY = stepUV[1];
            this.fps = fps; this.maxFrame = maxFrame;
            this.stretchToLifetime = stretchToLifetime; this.loop = loop;
            this.textureWidth = textureWidth; this.textureHeight = textureHeight;
        }

        public String getBaseU() { return baseU; }
        public String getBaseV() { return baseV; }
        public String getSizeX() { return sizeX; }
        public String getSizeY() { return sizeY; }
        public String getStepX() { return stepX; }
        public String getStepY() { return stepY; }
        public String getFps() { return fps; }
        public String getMaxFrame() { return maxFrame; }
        public boolean isStretchToLifetime() { return stretchToLifetime; }
        public boolean isLoop() { return loop; }
        public float getTextureWidth() { return textureWidth; }
        public float getTextureHeight() { return textureHeight; }
    }

    // --- Getter ---

    public String[] getSize() { return size; }
    public String getFaceCameraMode() { return faceCameraMode; }
    public UV getUv() { return uv; }
    public Flipbook getFlipbook() { return flipbook; }
}
