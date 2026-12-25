package cn.solarmoon.spark_core.physics

import cn.solarmoon.spark_core.SparkCore
import com.jme3.bullet.util.NativeLibrary
import com.jme3.system.JmeSystem
import com.jme3.system.Platform.Os.*
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * 1.20.1 Forge 物理 native 加载器（里程碑 1）。
 *
 * 保留原 1.21.1 实现中的候选档选择、临时目录提取与 JNI 实测日志；资源查找改为经类加载器读取
 * 模组内 `natives/...` 资源，从而同时兼容开发目录与成品 JAR。FMOD 属于声音模块，
 * 后续迁移声音模块时再恢复完整的资源/FMOD 加载逻辑。
 */
object NativeLoader {

    private val LOGGER by lazy { SparkCore.logger("Native加载器") }

    private fun getLibFileName(platform: com.jme3.system.Platform.Os): String = when (platform) {
        Windows -> "bulletjme.dll"
        Linux -> "libbulletjme.so"
        MacOS -> "bulletjme.dylib"
        Android -> "libbulletjme.so"
        else -> throw IllegalStateException("Bullet 物理库不支持该系统平台: $platform")
    }

    private fun getPlatformPath(platform: com.jme3.system.Platform.Os): String = when (platform) {
        Windows -> "windows"
        Linux -> "linux"
        MacOS -> "macos"
        Android -> "android"
        else -> throw IllegalStateException("未知平台: $platform")
    }

    /**
     * 按偏好从强到弱排列的候选档。
     *
     * Windows/Linux 使用 `bullet_dp`（规避上游 Libbulletjme `DpMt` OpenMP 在
     * `jmeFilterCallback::needBroadphaseCollision` 中无锁读写共享 `m_pAttachEnv` 导致的 JNI 竞态崩溃；
     * `bullet_dpmt` 已从投放目录移除，待上游修复后再评估恢复）；
     * macOS 只有 `bullet_dp`；Android 为 `bullet_dp -> bullet_sp`。
     */
    private fun candidatesFor(platform: com.jme3.system.Platform.Os): List<String> = when (platform) {
        Windows, Linux -> listOf("bullet_dp")
        MacOS -> listOf("bullet_dp")
        Android -> listOf("bullet_dp", "bullet_sp")
        else -> throw IllegalStateException("Bullet 物理库不支持该系统平台: $platform")
    }

    @JvmStatic
    fun load(modId: String) {
        val platform = JmeSystem.getPlatform().os
        val libFileName = getLibFileName(platform)
        val platformPath = getPlatformPath(platform)
        val archPath = resolveArchPath(platform, System.getProperty("os.arch").lowercase())
        val candidates = candidatesFor(platform)

        val failures = mutableListOf<String>()
        val attemptedPaths = mutableListOf<String>()

        candidates.forEachIndexed { index, moduleName ->
            val relativePath = "natives/$moduleName/$platformPath/$archPath/$libFileName"
            attemptedPaths += relativePath

            val source = findResourceOrNull(relativePath)
            if (source == null) {
                LOGGER.info("本平台未投放候选档 {}（{}），跳过", moduleName, relativePath)
                return@forEachIndexed
            }

            try {
                val extracted = extractNativeFile(modId, moduleName, platformPath, archPath, libFileName, source)
                try {
                    System.load(extracted.toString())
                } catch (error: UnsatisfiedLinkError) {
                    throw NativeLoadFailedException(extracted, error)
                }

                LOGGER.info(
                    "物理 native: {}（{} + {}，{} 求解线程，Debug:{}）← {}",
                    moduleName,
                    if (NativeLibrary.isDoublePrecision()) "Dp" else "Sp",
                    if (NativeLibrary.isThreadSafe()) "Mt" else "非Mt",
                    NativeLibrary.countThreads(),
                    NativeLibrary.isDebug(),
                    extracted
                )
                if (index > 0) {
                    LOGGER.warn(
                        "物理 native 降级：本平台首选 {} 未生效，实际加载 {}。本次不阻断启动。",
                        candidates.first(), moduleName
                    )
                }
                return
            } catch (error: Throwable) {
                val reason = (error as? NativeLoadFailedException)?.let { it.cause?.message ?: it.message }
                    ?: error.message ?: error.toString()
                LOGGER.error("物理库候选 ({}) 加载失败: {}", moduleName, reason)
                failures += "$moduleName: $reason"
            }
        }

        if (failures.isEmpty()) {
            throw IllegalStateException(
                "物理库加载失败：本平台（$platform/$archPath）没有任何已投放的候选档。已尝试的路径：" +
                    attemptedPaths.joinToString("、")
            )
        }
        throw IllegalStateException(
            "物理库加载失败：本平台的全部候选档（${candidates.joinToString(" → ")}）均无法加载。\n" +
                failures.joinToString("\n") { "  - $it" }
        )
    }

    private fun findResourceOrNull(relativePath: String): URL? {
        val contextLoader = Thread.currentThread().contextClassLoader
        return contextLoader?.getResource(relativePath)
            ?: NativeLoader::class.java.classLoader.getResource(relativePath)
    }

    private fun extractNativeFile(
        modId: String,
        moduleName: String,
        platformPath: String,
        archPath: String,
        libFileName: String,
        source: URL
    ): Path {
        val targetDir = Paths.get(
            System.getProperty("java.io.tmpdir"),
            "spark_core_natives",
            modId,
            moduleName,
            platformPath,
            archPath
        )
        val target = targetDir.resolve(libFileName)

        val connection = source.openConnection()
        connection.useCaches = false
        val expectedSize = connection.contentLengthLong
        if (Files.isRegularFile(target) && expectedSize >= 0 && Files.size(target) == expectedSize) {
            return target
        }

        Files.createDirectories(targetDir)
        val temp = Files.createTempFile(targetDir, "tmp_", null)
        try {
            connection.getInputStream().use { input ->
                Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING)
            }
            // Windows 上已加载的 DLL 不能被覆盖；若缓存与本次资源内容一致（大小相同通常足够，
            // 但这里直接做字节比较），直接复用缓存，避免无谓的替换失败拖累到弱一档的 native。
            if (Files.isRegularFile(target) && Files.size(target) == Files.size(temp) &&
                Files.mismatch(temp, target) == -1L
            ) {
                return target
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return target.toAbsolutePath()
    }

    private fun resolveArchPath(platform: com.jme3.system.Platform.Os, rawArch: String): String {
        return when (platform) {
            Android -> when {
                rawArch.contains("aarch64") || rawArch.contains("arm64") -> "arm64-v8a"
                rawArch.contains("arm") && rawArch.contains("v7") -> "armeabi-v7a"
                rawArch.contains("x86_64") -> "x86_64"
                else -> rawArch
            }
            else -> when {
                rawArch.contains("aarch64") || rawArch.contains("arm64") -> "arm64"
                rawArch.contains("amd64") || rawArch.contains("x86_64") -> "x86_64"
                else -> rawArch
            }
        }
    }
}

private class NativeLoadFailedException(
    val soPath: Path,
    cause: UnsatisfiedLinkError
) : Exception("Failed to load $soPath: ${cause.message}", cause)
