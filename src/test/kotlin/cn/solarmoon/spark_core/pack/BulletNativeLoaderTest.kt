package cn.solarmoon.spark_core.pack

import com.jme3.system.Platform.Os
import net.neoforged.fml.ModLoadingException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class BulletNativeLoaderTest {
    @Test
    fun `Android 启动器的架构别名选择 NDK ABI`() {
        for (arch in listOf("aarch64", "arm64", "arm64-v8a"))
            assertEquals("arm64-v8a", NativeLoader.resolveArchPath(Os.Android, arch))
        for (arch in listOf("arm", "armv7l", "aarch32", "armeabi-v7a"))
            assertEquals("armeabi-v7a", NativeLoader.resolveArchPath(Os.Android, arch))
        for (arch in listOf("amd64", "x86_64"))
            assertEquals("x86_64", NativeLoader.resolveArchPath(Os.Android, arch))
        assertEquals("arm64", NativeLoader.resolveArchPath(Os.Linux, "aarch64"))
        assertEquals("x86_64", NativeLoader.resolveArchPath(Os.Linux, "amd64"))
    }

    @Test
    fun `即使目录名是 bullet_dp 也拒绝实测为单精度的库`() {
        val path = "natives/bullet_dp/android/arm64-v8a/libbulletjme.so"
        NativeLoader.requireDoublePrecision(true, path)
        assertThrows(ModLoadingException::class.java) { NativeLoader.requireDoublePrecision(false, path) }
    }
}
