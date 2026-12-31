package cn.solarmoon.spark_core.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

public class MixinConfig implements IMixinConfigPlugin {

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // Create 兼容 Mixin 仅在 Create 类存在时启用，确保可选兼容不触发类加载崩溃。
        if (mixinClassName.contains(".compat.create.")) {
            return hasClass("com.simibubi.create.content.contraptions.Contraption");
        }
        if (mixinClassName.contains(".compat.vs.")) {
            return hasClass("org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider");
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    /**
     * 检测指定类在当前运行环境是否存在，但不加载该类。
     * <p>
     * 使用 ClassLoader.getResource 仅查询 .class 文件，避免 Class.forName 触发类加载，
     * 否则会导致目标 Mixin 在准备阶段发现类已提前加载而抛出 MixinTargetAlreadyLoadedException。
     */
    private boolean hasClass(String className) {
        String path = className.replace('.', '/').concat(".class");
        return this.getClass().getClassLoader().getResource(path) != null;
    }
}
