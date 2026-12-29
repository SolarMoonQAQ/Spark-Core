package cn.solarmoon.spark_core.pack

import cn.solarmoon.spark_core.SparkCore
import com.jme3.bullet.util.NativeLibrary
import com.jme3.system.JmeSystem
import com.jme3.system.Platform.Os.*
import net.neoforged.fml.ModList
import net.neoforged.fml.ModLoadingException
import net.neoforged.fml.ModLoadingIssue
import org.lwjgl.fmod.FMOD
import org.lwjgl.fmod.FMODStudio
import org.lwjgl.system.Configuration
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

object NativeLoader {

    val LOGGER by lazy { SparkCore.logger("Native加载器") }

    /** Spark-Core 模组内的 FMOD 原生资源根目录，供运行时和成品 JAR 探针共用。 */
    const val FMOD_RESOURCE_ROOT = "natives/fmod/2.03.15"

    /** FMOD API 返回的 BCD 版本号，对应随模组打包的 Engine 2.03.15。 */
    const val FMOD_RUNTIME_VERSION = 0x00020315

    private var fmodAvailable: Boolean? = null

    /**
     * 已知的 .so 依赖库到各 Linux 发行版软件包的映射
     * key: 去掉版本号的 .so 基础名
     */
    private val KNOWN_DEPENDENCIES: Map<String, DistroPackages> = mapOf(
        "libgomp.so" to DistroPackages(
            deb = "libgomp1",
            rpm = "libgomp",
            alpine = "libgomp",
            desc = "GNU OpenMP runtime (multi-threading support)"
        ),
        "libstdc++.so" to DistroPackages(
            deb = "libstdc++6",
            rpm = "libstdc++",
            alpine = "libstdc++",
            desc = "GNU C++ standard library"
        ),
        "libgcc_s.so" to DistroPackages(
            deb = "libgcc-s1",
            rpm = "libgcc",
            alpine = "libgcc",
            desc = "GCC runtime library"
        ),
        "libm.so" to DistroPackages(
            deb = "libc6",
            rpm = "glibc",
            alpine = "musl",
            desc = "Math library (glibc/musl)"
        ),
        "libc.so" to DistroPackages(
            deb = "libc6",
            rpm = "glibc",
            alpine = "musl",
            desc = "C standard library"
        ),
        "libpthread.so" to DistroPackages(
            deb = "libc6",
            rpm = "glibc",
            alpine = "musl",
            desc = "POSIX threads library"
        ),
    )

    // 根据平台获取库文件名
    private fun getLibFileName(platform: com.jme3.system.Platform.Os): String {
        return when (platform) {
            Windows -> "bulletjme.dll"
            Linux -> "libbulletjme.so"
            MacOS -> "libbulletjme.dylib"
            Android -> "libbulletjme.so"
            else -> throw ModLoadingException(ModLoadingIssue.error("Bullet 物理库不支持该系统平台: $platform"))
        }
    }

    // 获取平台路径组件（小写）
    private fun getPlatformPath(platform: com.jme3.system.Platform.Os): String {
        return when (platform) {
            Windows -> "windows"
            Linux -> "linux"
            MacOS -> "macos"
            Android -> "android"
            else -> throw ModLoadingException(ModLoadingIssue.error("未知平台: $platform"))
        }
    }

    // All platforms ship the single-threaded Dp build. Mt still has a JNI callback race.
    private const val BULLET_MODULE = "bullet_dp"

    /** Android 启动器内嵌的 OpenJDK 可能自报 Linux。必须先为 Bionic 选择对应的 ABI。 */
    @JvmStatic
    fun load(modId: String) {
        val platform = if (isAndroidRuntime()) Android else JmeSystem.getPlatform().os
        val libFileName = getLibFileName(platform)
        val platformPath = getPlatformPath(platform)
        val archPath = resolveArchPath(platform, System.getProperty("os.arch").lowercase())
        val relativePath = "natives/$BULLET_MODULE/$platformPath/$archPath/$libFileName"
        val source = findModResource(modId, relativePath)?.takeIf { Files.isRegularFile(it) }
            ?: throw ModLoadingException(ModLoadingIssue.error("缺少双精度 Bullet 物理库 $relativePath"))
        val soPath = extractAndPrepareLibrary(modId, BULLET_MODULE, source, platformPath, archPath, libFileName)
        try {
            System.load(soPath)
        } catch (error: UnsatisfiedLinkError) {
            val report = buildLoadErrorReport(soPath, libFileName, error)
            throw ModLoadingException(ModLoadingIssue.error("${report.shortMessage} ($relativePath)"))
        }
        // A successful System.load cannot safely be undone. Check the actual JNI flavor before creating a world.
        requireDoublePrecision(NativeLibrary.isDoublePrecision(), soPath)
        LOGGER.info(
            "物理 native: {}（Dp + {}，{} 求解线程，Debug:{}）← {}",
            BULLET_MODULE, if (NativeLibrary.isThreadSafe()) "Mt" else "非Mt",
            NativeLibrary.countThreads(), NativeLibrary.isDebug(), soPath
        )
    }

    internal fun requireDoublePrecision(doublePrecision: Boolean, soPath: String) {
        if (!doublePrecision) {
            throw ModLoadingException(ModLoadingIssue.error("物理引擎要求双精度，实际加载了单精度 Bullet ($soPath)"))
        }
    }

    /**
     * 尝试从 Spark-Core 的模组资源加载 FMOD Engine 2.03.15。
     *
     * 由首次使用 FMOD 音效的客户端调用。NeoForge 为开发资源目录和成品 JAR 提供相同的资源路径入口。
     *
     * @return 两个原生库加载成功时返回 true，调用方继续初始化播放。失败时返回 false，跳过 FMOD 音效。
     */
    @JvmStatic
    fun loadFmod(): Boolean = tryLoadFmod {
        findModResource(SparkCore.MOD_ID, FMOD_RESOURCE_ROOT)
            ?: error("未找到 Spark-Core 的 FMOD 资源目录 $FMOD_RESOURCE_ROOT")
    }

    /**
     * 尝试从指定资源根目录加载 FMOD。播放探针通过此入口使用与游戏相同的加载和静音判据。
     *
     * @param nativeRoot FMOD 2.03.15 的资源根目录，可以是磁盘目录，也可以是 JAR 文件系统内的路径
     * @return 是否允许调用方继续初始化 FMOD 播放
     */
    @JvmStatic
    fun loadFmod(nativeRoot: Path): Boolean = tryLoadFmod { nativeRoot }

    /**
     * 串行完成首次加载，并在本进程内复用结果。
     *
     * 各平台加载成功后走相同的播放入口。平台不受支持、资源或系统依赖缺失、绑定初始化失败时按静音处理。
     * 缓存失败可以避免后续音效反复尝试初始化已加载一半的绑定。
     */
    @Synchronized
    private fun tryLoadFmod(resolveRoot: () -> Path): Boolean {
        fmodAvailable?.let { return it }

        val failure = try {
            val android = isAndroidRuntime()
            loadFmodLibraries(resolveRoot().toAbsolutePath().normalize(), android)
            if (android) {
                LOGGER.info("FMOD Android arm64 原生库已加载")
            }
            fmodAvailable = true
            return true
        } catch (e: Exception) {
            e
        } catch (e: LinkageError) {
            e
        }
        fmodAvailable = false
        LOGGER.warn("本次运行将跳过 FMOD 音效：{}", failure.message ?: failure.javaClass.simpleName)
        return false
    }

    /**
     * 识别 Android 进程及 Pojav 系启动器。启动器内嵌的 OpenJDK 可能把系统名报告为 Linux。
     */
    private fun isAndroidRuntime(): Boolean =
        System.getProperty("os.name").equals("Android", ignoreCase = true) ||
                System.getProperty("java.runtime.name").equals("Android Runtime", ignoreCase = true) ||
                System.getenv("ANDROID_ROOT") != null ||
                System.getenv("POJAV_NATIVEDIR") != null

    /**
     * 按平台和 JVM 架构选择库文件，提取后按 Core、Studio 的依赖顺序打开共享库。
     *
     * @param root FMOD 资源根目录
     * @param android JVM 是否由 Android 宿主运行
     */
    private fun loadFmodLibraries(root: Path, android: Boolean) {
        // 共用加载器也用于专用服务端。用 JVM 属性识别平台，避免 Kotlin 的枚举映射间接链接 LWJGL。
        val rawArch = System.getProperty("os.arch", "").lowercase()
        val arch = resolveArchPath(if (android) Android else Linux, rawArch).removeSuffix("-v8a")
        check(arch == "x86_64" || arch == "arm64") {
            "Spark-Core 的 FMOD 需要 64 位 JVM（x86_64 或 arm64），当前架构：$rawArch"
        }
        val (platformPath, coreName, studioName) = if (android) {
            // Pojav 系 OpenJDK 可能报告 Linux，Android 的 Bionic 构件必须优先单独选取。
            check(arch == "arm64") { "Spark-Core 的 FMOD Android 原生库仅提供 arm64-v8a" }
            Triple("android/arm64-v8a", "libfmod.so", "libfmodstudio.so")
        } else {
            val osName = System.getProperty("os.name", "").lowercase()
            when {
                osName.startsWith("windows") -> Triple("windows/$arch", "fmod.dll", "fmodstudio.dll")
                // Linux SDK 的实际文件带版本号，按实际文件名查找。macOS 两种架构共用通用二进制。
                osName.startsWith("linux") -> Triple("linux/$arch", "libfmod.so.14.15", "libfmodstudio.so.14.15")
                osName.startsWith("mac") || osName.startsWith("darwin") ->
                    Triple("macos", "libfmod.dylib", "libfmodstudio.dylib")
                else -> error("Spark-Core 的 FMOD 未提供 $osName 平台的原生库")
            }
        }

        val source = root.resolve(platformPath)
        val core = source.resolve(coreName)
        val studio = source.resolve(studioName)
        // 确认两个库都能提取，再触发 LWJGL 的类初始化。绑定会在初始化时读取库路径配置。
        check(Files.isRegularFile(core) && Files.isRegularFile(studio)) {
            "FMOD Engine 2.03.15 需要同时存在 $core 和 $studio"
        }
        val cache = Paths.get(System.getProperty("java.io.tmpdir"), "spark_core_natives", SparkCore.MOD_ID)
            .resolve(FMOD_RESOURCE_ROOT).resolve(platformPath).toAbsolutePath()
        val cachedCore = cache.resolve(coreName)
        val cachedStudio = cache.resolve(studioName)
        try {
            extractNativeFile(core, cachedCore)
            extractNativeFile(studio, cachedStudio)
        } catch (e: IOException) {
            throw UncheckedIOException("无法将 FMOD Engine 提取到 $cache", e)
        }

        // 通过 LWJGL 打开共享库。Android 路径也只执行库链接，宿主的 JNI 和音频初始化由宿主负责。
        Configuration.FMOD_LIBRARY_NAME.set(cachedCore.toString())
        Configuration.FMOD_STUDIO_LIBRARY_NAME.set(cachedStudio.toString())
        FMOD.getLibrary()
        FMODStudio.getLibrary()
    }

    /** 解析 NeoForge 模组文件内的路径。调用方按文件或目录各自校验资源是否存在。 */
    private fun findModResource(modId: String, relativePath: String): Path? {
        val modFileInfo = ModList.get().getModFileById(modId)
            ?: throw ModLoadingException(ModLoadingIssue.error("未找到模组: $modId"))
        return modFileInfo.file.findResource(relativePath)
    }

    /** Android 使用 NDK 的 ABI 名称，Linux 和 macOS 沿用架构名。 */
    internal fun resolveArchPath(platform: com.jme3.system.Platform.Os, rawArch: String): String =
        when (rawArch) {
            "aarch64", "arm64", "arm64-v8a" -> if (platform == Android) "arm64-v8a" else "arm64"
            "arm", "aarch32", "armv7", "armv7l", "armv8l", "armeabi-v7a" ->
                if (platform == Android) "armeabi-v7a" else rawArch
            "amd64", "x86_64" -> "x86_64"
            else -> rawArch
        }

    /**
     * 从模组资源中提取本地库文件到临时目录
     *
     * @param sourceFile 模组内已定位到的 native 文件
     * @return 解压后的库文件绝对路径
     */
    private fun extractAndPrepareLibrary(
        modId: String,
        moduleName: String,
        sourceFile: Path,
        platformPath: String,
        archPath: String,
        libFileName: String
    ): String {
        val targetDir = Paths.get(
            System.getProperty("java.io.tmpdir"),
            "spark_core_natives",
            modId,
            moduleName,
            platformPath,
            archPath
        )
        return try {
            cacheBulletLibrary(sourceFile, targetDir, libFileName).toAbsolutePath().toString()
        } catch (e: Exception) {
            throw ModLoadingException(ModLoadingIssue.error(
                "无法解压Native库文件到临时目录: $targetDir（源: $sourceFile，原因: ${e.message}）"
            ))
        }
    }

    /** 并行启动的游戏、服务端和测试进程可加载不同的双精度构件。已映射的 Windows DLL 不可覆盖。 */
    internal fun cacheBulletLibrary(source: Path, directory: Path, name: String): Path {
        val content = Files.readAllBytes(source)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
        val target = directory.resolve(hash).resolve(name)
        extractNativeFile(source, target, content)
        return target
    }

    /**
     * 将原生库复制到可供系统加载的磁盘路径。
     *
     * Bullet 按计算缓存目录时读取的字节写入，避免开发目录在加载期间发生变化。
     * 需要更新时先复制到同目录的临时文件，
     * 再提交完整文件，避免并行启动时读到只复制了一部分的库。
     *
     * @param source 开发目录或模组 JAR 内的库文件
     * @param target 磁盘缓存中的目标文件
     * @param content 按内容分目录的 Bullet 库快照。FMOD 使用源文件时间戳。
     */
    private fun extractNativeFile(source: Path, target: Path, content: ByteArray? = null) {
        if (Files.isRegularFile(target)) {
            if (content != null) {
                if (Files.size(target) == content.size.toLong() && Files.readAllBytes(target).contentEquals(content)) return
            } else if (Files.size(source) == Files.size(target) &&
                Files.getLastModifiedTime(source) <= Files.getLastModifiedTime(target)) return
        }

        val directory = Files.createDirectories(target.parent)
        val temp = Files.createTempFile(directory, "tmp_", null)
        try {
            if (content != null) Files.write(temp, content)
            else Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING)
            // Windows 上已加载的 DLL 不能被覆盖；若源仅时间戳更新但字节完全一致，直接复用缓存，
            // 避免无谓的替换失败。
            if (Files.isRegularFile(target) && Files.size(target) == Files.size(temp) &&
                Files.mismatch(temp, target) == -1L
            ) return
            try {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: IOException) {
                // 并行进程可能恰好在检查后提交并加载了同一份 DLL。
                if (!Files.isRegularFile(target) || Files.mismatch(temp, target) != -1L) throw e
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * 通过 ldd 命令检测 .so 文件缺失的系统动态库依赖
     *
     * @param soPath 已解压到磁盘的 .so 文件绝对路径
     * @return 缺失依赖列表 (库基础名 -> ldd 原始行)，若 ldd 不可用则返回空 Map
     */
    private fun detectMissingDependencies(soPath: String): Map<String, String> {
        val missing = linkedMapOf<String, String>()
        try {
            val process = ProcessBuilder("ldd", soPath)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(5, TimeUnit.SECONDS)

            for (line in output.lines()) {
                if (line.contains("not found")) {
                    // 典型格式: "    libgomp.so.1 => not found"
                    val baseName = line
                        .substringBefore("=>")
                        .trim()
                        .replace(Regex("\\.so\\.[\\d.]+$"), ".so")
                    missing[baseName] = line.trim()
                }
            }
        } catch (_: Exception) {
            // ldd 不可用或执行失败，调用方应降级到 UnsatisfiedLinkError 解析
        }
        return missing
    }

    /**
     * 从 UnsatisfiedLinkError 消息中提取第一个缺失的 .so 基础名
     * Java 消息格式: "/path/to/lib.so: libgomp.so.1: cannot open shared object file: No such file or directory"
     */
    private fun parseMissingLibFromError(error: UnsatisfiedLinkError): String? {
        val msg = error.message ?: return null
        // 匹配 ": libXXX.so.N: cannot open" 模式
        val pattern = Regex(":\\s+(\\S+\\.so[\\d.]*)\\s*:")
        return pattern.find(msg)?.groupValues?.getOrNull(1)
            ?.replace(Regex("\\.so\\.[\\d.]+$"), ".so")
    }

    /**
     * 检测 Linux 发行版类型，用于生成准确的包安装命令
     */
    private fun detectDistro(): DistroType {
        try {
            val osRelease = Files.readString(Paths.get("/etc/os-release"))
            if (osRelease.contains("alpine", ignoreCase = true)) return DistroType.ALPINE
            if (osRelease.contains("centos", ignoreCase = true) ||
                osRelease.contains("rhel", ignoreCase = true) ||
                osRelease.contains("fedora", ignoreCase = true)) return DistroType.RPM
        } catch (_: Exception) {
        }
        if (Files.exists(Paths.get("/usr/bin/apt")) || Files.exists(Paths.get("/usr/bin/apt-get")))
            return DistroType.DEB
        if (Files.exists(Paths.get("/usr/bin/yum")) || Files.exists(Paths.get("/usr/bin/dnf")))
            return DistroType.RPM
        if (Files.exists(Paths.get("/sbin/apk")))
            return DistroType.ALPINE
        return DistroType.UNKNOWN
    }

    /**
     * 根据发行版类型和缺失库列表生成安装命令
     */
    private fun buildInstallCommand(
        missingLibs: Map<String, String>,
        distro: DistroType
    ): String {
        val packages = missingLibs.keys.mapNotNull { KNOWN_DEPENDENCIES[it] }
        if (packages.isEmpty()) return ""

        return when (distro) {
            DistroType.DEB -> {
                val pkgsStr = packages.joinToString(" ") { it.deb }
                "sudo apt-get update && sudo apt-get install -y $pkgsStr"
            }
            DistroType.RPM -> {
                val pkgsStr = packages.joinToString(" ") { it.rpm }
                "sudo yum install -y $pkgsStr"
            }
            DistroType.ALPINE -> {
                val pkgsStr = packages.joinToString(" ") { it.alpine }
                "apk add --no-cache $pkgsStr"
            }
            DistroType.UNKNOWN -> {
                // 未知发行版：列出所有三种命令
                val debPkgs = packages.joinToString(" ") { it.deb }
                val rpmPkgs = packages.joinToString(" ") { it.rpm }
                val apkPkgs = packages.joinToString(" ") { it.alpine }
                "(Debian/Ubuntu) sudo apt-get install -y $debPkgs\n" +
                        "  (RHEL/CentOS)   sudo yum install -y $rpmPkgs\n" +
                        "  (Alpine/Docker) apk add --no-cache $apkPkgs"
            }
        }
    }

    /**
     * 构建完整的加载失败诊断报告，并输出到日志
     *
     * @return 包含英文错误摘要的报告，用于崩溃日志
     */
    private fun buildLoadErrorReport(
        soPath: String,
        libFileName: String,
        error: UnsatisfiedLinkError
    ): LoadErrorReport {
        val missingByLdd = detectMissingDependencies(soPath)

        if (missingByLdd.isNotEmpty()) {
            val distro = detectDistro()
            val installCmd = buildInstallCommand(missingByLdd, distro)
            val libList = missingByLdd.keys.joinToString(", ")

            val shortMsg = "Failed to load $libFileName: missing system libraries [$libList]. " +
                    "Run: $installCmd"

            LOGGER.error("====== 本地库加载失败 ======")
            LOGGER.error("文件: $soPath")
            LOGGER.error("已检测到以下缺失的系统依赖:")
            for ((lib, line) in missingByLdd) {
                val desc = KNOWN_DEPENDENCIES[lib]?.desc ?: "unknown"
                LOGGER.error("  $line  [$desc]")
            }
            LOGGER.error("安装命令: $installCmd")
            LOGGER.error("==============================")

            return LoadErrorReport(shortMsg)
        }

        val parsedLib = parseMissingLibFromError(error)
        val originMsg = error.message ?: "unknown error"

        val shortMsg = if (parsedLib != null) {
            "Failed to load $libFileName: $originMsg. " +
                    "Hint: try 'apt-get install libgomp1' or see full log for details."
        } else {
            "Failed to load $libFileName: $originMsg. " +
                    "Hint: install libgomp1/libstdc++6, or see full log for details."
        }

        LOGGER.error("====== 本地库加载失败 ======")
        LOGGER.error("文件: $soPath")
        LOGGER.error("原始错误: $originMsg")
        if (parsedLib != null) {
            val desc = KNOWN_DEPENDENCIES[parsedLib]?.desc
            val deb = KNOWN_DEPENDENCIES[parsedLib]?.deb
            LOGGER.error("缺失库: $parsedLib${if (desc != null) " ($desc)" else ""}")
            if (deb != null) LOGGER.error("请尝试: sudo apt-get install -y $deb")
        }
        LOGGER.error("==============================")

        return LoadErrorReport(shortMsg)
    }
}

/**
 * 发行版软件包名称
 */
private data class DistroPackages(
    val deb: String,
    val rpm: String,
    val alpine: String,
    val desc: String
)

/**
 * Linux 发行版类型
 */
private enum class DistroType { DEB, RPM, ALPINE, UNKNOWN }

/**
 * 加载错误报告，shortMessage 用于崩溃日志（纯英文），详情通过 LOGGER 输出
 */
private data class LoadErrorReport(val shortMessage: String)
