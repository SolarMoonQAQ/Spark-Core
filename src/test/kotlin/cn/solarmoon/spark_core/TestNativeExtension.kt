package cn.solarmoon.spark_core

import cn.solarmoon.spark_core.physics.NativeLoader
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

/**
 * Forge 1.20.1 的普通 JUnit 测试不会启动 FML 模组构造，因此由测试扩展在首个测试类前
 * 显式加载 Bullet native；1.21.1 是由 NeoForge 测试启动器加载模组时顺带完成的。
 */
class TestNativeExtension : BeforeAllCallback {
    override fun beforeAll(context: ExtensionContext) {
        NativeBootstrap.ensureLoaded()
    }
}

object NativeBootstrap {
    @Volatile
    private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        NativeLoader.load(SparkCore.MOD_ID)
        loaded = true
    }
}
