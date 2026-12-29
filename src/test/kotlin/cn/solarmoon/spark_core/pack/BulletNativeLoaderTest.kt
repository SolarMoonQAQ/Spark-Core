package cn.solarmoon.spark_core.pack

import com.jme3.system.Platform.Os
import net.neoforged.fml.ModLoadingException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class BulletNativeLoaderTest {
    @Test
    fun `同名同长度的不同物理库可并存且命中时核对内容`(@TempDir root: Path) {
        val source = root.resolve("bulletjme.dll")
        val cache = root.resolve("cache")
        fun extract() = NativeLoader.cacheBulletLibrary(source, cache, "bulletjme.dll")
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(1, 2, 4)
        Files.write(source, first)
        val a = extract()
        Files.write(source, second)
        val b = extract()
        assertNotEquals(a, b)
        assertArrayEquals(first, Files.readAllBytes(a))
        assertArrayEquals(second, Files.readAllBytes(b))
        Files.write(b, first)
        assertEquals(b, extract())
        assertArrayEquals(second, Files.readAllBytes(b))
        Files.write(source, first)
        assertEquals(a, extract())
    }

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
    fun `macOS 的 JVM 架构别名选择匹配的 Mach-O 动态库`() {
        fun checkLibrary(alias: String, expected: String, cpu: Int) {
            val arch = NativeLoader.resolveArchPath(Os.MacOS, alias)
            assertEquals(expected, arch)
            val path = "/natives/bullet_dp/macos/$arch/libbulletjme.dylib"
            val bytes = requireNotNull(javaClass.getResourceAsStream(path)) { path }.use { it.readNBytes(16) }
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0xfeedfacf.toInt(), header.getInt(0), path)
            assertEquals(cpu, header.getInt(4), path)
            assertEquals(6, header.getInt(12), path) // MH_DYLIB
        }
        for (alias in listOf("aarch64", "arm64"))
            checkLibrary(alias, "arm64", 0x0100000c)
        for (alias in listOf("amd64", "x86_64"))
            checkLibrary(alias, "x86_64", 0x01000007)
    }

    @Test
    fun `即使目录名是 bullet_dp 也拒绝实测为单精度的库`() {
        val path = "natives/bullet_dp/android/arm64-v8a/libbulletjme.so"
        NativeLoader.requireDoublePrecision(true, path)
        assertThrows(ModLoadingException::class.java) { NativeLoader.requireDoublePrecision(false, path) }
    }
}
