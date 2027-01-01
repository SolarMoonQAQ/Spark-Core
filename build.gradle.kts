plugins {
    id("java-library")
    id("maven-publish")
    id("idea")
    id("net.neoforged.moddev") version "2.0.107"
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.2.20"
    id("com.vanniktech.maven.publish") version "0.34.0"
}

import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

val mod_version: String by project
val mod_group_id: String by project
val mod_id: String by project
val build_name: String by project
val minecraft_version: String by project

try {
    tasks.named<Wrapper>("wrapper") {
        distributionType = Wrapper.DistributionType.ALL
    }
} catch (e:Exception ) {}

version = mod_version
group = "${mod_group_id}.${mod_id}"

base {
    archivesName.set("${build_name}-${minecraft_version}-${property("mod_loader")}")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

// 独立 GameTest 源集与主模组共用开发运行环境，发布物仅打包 main。
val platformMode = providers.gradleProperty("platformTest").orNull
require(platformMode == null || platformMode in setOf("sable", "sable-only", "create", "none"))
val testShips = platformMode?.contains("sable") == true
val testCreate = platformMode == "create" || platformMode == "sable"
val platformBinary = "curse.maven:sable-1312371:8007005"
val platformTests = sourceSets.create("platformTest") {
    java.setSrcDirs(buildList<String> {
        if (testShips) add("src/platformTest/java")
        if (testCreate) add("src/createTest/java")
    })
    compileClasspath += sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
}
kotlin.target.compilations.getByName("platformTest").associateWith(kotlin.target.compilations.getByName("main"))
val gameTestRunDir = layout.buildDirectory.dir(if (platformMode == null) "gametest-run" else "platform-runs/$platformMode")

neoForge {
    version = project.property("neo_version") as String

    parchment {
        mappingsVersion = project.property("parchment_mappings_version") as String
        minecraftVersion = project.property("parchment_minecraft_version") as String
    }

    setAccessTransformers(project.files("src/main/resources/META-INF/accesstransformer.cfg"))

    interfaceInjectionData {
        from("src/main/resources/META-INF/spark_interfaces.json")
        publish(file("src/main/resources/META-INF/spark_interfaces.json"))
    }

    runs {
        create("client") {
            client()
            gameDirectory = project.file(if (platformMode == null) "run-client" else "build/platform-runs/$platformMode/client")
        }

        create("server") {
            server()
            gameDirectory = project.file("run-server")
            programArgument("--nogui")
        }

        // 无头 GameTest 车道：真的 MinecraftServer，跑完全部 @GameTest 用例后自动退出，
        // 退出码 = 失败的必要用例数（0 = 全通过）。用例源码在 src/main/java/**/gametest/，
        // 场地模板在 src/main/resources/data/spark_core/structure/。运行：gradlew runGameTestServer。
        create("gameTestServer") {
            type = "gameTestServer"
            if (platformMode == "none") systemProperty("spark_core.testNoPlatforms", "true")
            if (platformMode != null) gameDirectory = gameTestRunDir.get().asFile
            systemProperty("neoforge.enabledGameTestNamespaces", mod_id)
        }

        create("data") {
            data()
            programArguments.addAll(
                "--mod", mod_id,
                "--all",
                "--output", file("src/generated/resources/").absolutePath,
                "--existing", file("src/main/resources/").absolutePath
            )
        }

        configureEach {
            systemProperty("forge.logging.markers", "REGISTRIES")
            logLevel = org.slf4j.event.Level.DEBUG
        }
    }

    val sparkCoreMod = mods.create(project.property("mod_id") as String) {
        sourceSet(sourceSets.main.get())
        sourceSet(platformTests)
    }

    unitTest {
        enable()
        testedMod.set(sparkCoreMod)
    }
}

sourceSets.main {
    resources.srcDir("src/generated/resources")
}

configurations {
    runtimeClasspath.get().extendsFrom(configurations["additionalRuntimeClasspath"])
    create("devClientMods") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
}

val clientOnlyMods = configurations.getByName("devClientMods")
tasks.named<net.neoforged.moddevgradle.internal.RunGameTask>("runClient") {
    classpathProvider.from(clientOnlyMods)
}

tasks.withType<ProcessResources>().configureEach {
    val replaceProperties = mapOf(
        "minecraft_version" to project.property("minecraft_version"),
        "minecraft_version_range" to project.property("minecraft_version_range"),
        "neo_version" to project.property("neo_version"),
        "neo_version_range" to project.property("neo_version_range"),
        "loader_version_range" to project.property("loader_version_range"),
        "mod_id" to project.property("mod_id"),
        "mod_name" to project.property("mod_name"),
        "mod_license" to project.property("mod_license"),
        "mod_version" to project.property("mod_version"),
        "mod_authors" to project.property("mod_authors"),
        "mod_credits" to project.property("mod_credits"),
        "mod_description" to project.property("mod_description"),
        "kotlinforforge_version" to project.property("kotlinforforge_version"),
        "voxel_carve_version" to project.property("voxel_carve_version")
    )
    inputs.properties(replaceProperties)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand(replaceProperties)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

idea {
    module {
        isDownloadSources = true
        isDownloadJavadoc = true
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("performance")
    }
}

tasks.register<Test>("performanceTest") {
    val unitTest = tasks.named<Test>("test").get()

    group = "verification"
    description = "Run experimental KStateMachine performance measurements"
    dependsOn(tasks.named("prepareNeoForgeTestFiles"))
    testClassesDirs = unitTest.testClassesDirs
    classpath = unitTest.classpath
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    workingDir = unitTest.workingDir
    systemProperties(unitTest.systemProperties)
    jvmArgs(unitTest.jvmArgs.orEmpty())
    jvmArgumentProviders.addAll(unitTest.jvmArgumentProviders)
    environment(unitTest.environment)
    useJUnitPlatform {
        includeTags("performance")
    }
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}

// Standalone Bullet experiment. Do not wire into test/check or boot NeoForge.
// Its Quickprof native is experiment-only: kept under tools/native/quickprof/ (git-ignored, never packaged), never in main resources.
val physicsMeasurement by sourceSets.creating {
    val bulletClasses = sourceSets.main.get().output.classesDirs
    compileClasspath += bulletClasses
    runtimeClasspath += bulletClasses
}
dependencies {
    add(physicsMeasurement.implementationConfigurationName, "org.junit.jupiter:junit-jupiter:5.10.2")
    add(physicsMeasurement.runtimeOnlyConfigurationName, "org.junit.platform:junit-platform-launcher")
}

tasks.register<Test>("physicsMeasurementTest") {
    group = "verification"
    description = "Measure bare Bullet steps with vehicle-sized rigs; no performance assertions"
    testClassesDirs = physicsMeasurement.output.classesDirs
    classpath = physicsMeasurement.runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    useJUnitPlatform()
    val defaultNative = layout.projectDirectory.file("tools/native/quickprof/windows/x86_64/bulletjme.dll")
    val native = providers.gradleProperty("physicsMeasurementNative")
        .map { file(it) }
        .getOrElse(defaultNative.asFile)
    inputs.file(native)
    systemProperty("physicsMeasurementNative", native.absolutePath)
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("fmodSmoke") {
    group = "verification"
    description = "从资源目录或成品 JAR 加载 FMOD 并播放测试音"
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(file("tools/fmod-smoke/FmodSmoke.java").absolutePath)
    args(providers.gradleProperty("fmodSmokeSource").getOrElse("src/main/resources/natives/fmod/2.03.15"))
    if (providers.gradleProperty("fmodSmokeWav").isPresent) {
        args(layout.buildDirectory.file("fmod-smoke/mixed.wav").get().asFile.absolutePath)
    }
}

// ==========================================
// 打包：只有一个 jar（mod 类 + 内嵌 natives + 资源）
// 这里曾经有一个 ShadowJar，把 GraalJS 重定位进 jar；Molang 换成自研 Mocha
// 引擎后 GraalJS 已无任何代码引用，随即一并删除（jar 从 ~57MB 降到 ~19MB）。
// ==========================================
tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// Verify the release JAR itself. Regular builds use the checked-in libraries and never fetch a native toolchain.
val checkBulletNatives = tasks.register("checkBulletNatives") {
    group = "verification"
    description = "核对 JAR 中的八份双精度 Bullet 库及其 SHA-256"
    val archive = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val hashes = layout.projectDirectory.file("tools/native/bullet-dp.sha256")
    inputs.files(archive, hashes)
    doLast {
        val paths = setOf(
            "windows/x86_64/bulletjme.dll",
            "macos/x86_64/libbulletjme.dylib", "macos/arm64/libbulletjme.dylib",
            "linux/x86_64/libbulletjme.so", "linux/arm64/libbulletjme.so",
            "android/arm64-v8a/libbulletjme.so", "android/armeabi-v7a/libbulletjme.so",
            "android/x86_64/libbulletjme.so"
        ).map { "natives/bullet_dp/$it" }.toSet()
        val expected = hashes.asFile.readLines().associate { it.substringAfter("  ") to it.substringBefore("  ") }
        check(expected.keys == paths) { "Unexpected platform list in $hashes" }
        ZipFile(archive.get().asFile).use { jar ->
            val binaries = jar.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("natives/bullet") }.toList()
            check(binaries.size == paths.size && binaries.map { it.name }.toSet() == paths) {
                "Unexpected Bullet resources: ${binaries.map { it.name }}"
            }
            for (entry in binaries) {
                val data = jar.getInputStream(entry).use { it.readBytes() }
                val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
                check(actual == expected[entry.name]) { "Unexpected Bullet binary ${entry.name}: $actual" }
            }
        }
    }
}

// Source-file mode uses its own class loader. Compile the probe separately so System.load and
// NativeLibrary share one application class loader, keeping the probe out of the mod JAR.
val compileBulletContact = tasks.register<JavaCompile>("compileBulletContact") {
    source(file("tools/native/NearContactRepro.java"), file("tools/native/RotaryGraphRepro.java"))
    classpath = files(tasks.named<Jar>("jar").flatMap { it.archiveFile })
    destinationDirectory.set(layout.buildDirectory.dir("bullet-contact/classes"))
    javaCompiler.set(javaToolchains.compilerFor(java.toolchain))
}

fun bulletProbe(taskName: String, entry: String, taskDescription: String) = tasks.register<JavaExec>(taskName) {
    group = "verification"
    description = taskDescription
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    val relative = when {
        os.startsWith("windows") && arch in listOf("amd64", "x86_64") -> "windows/x86_64/bulletjme.dll"
        os.startsWith("mac") && arch in listOf("amd64", "x86_64") -> "macos/x86_64/libbulletjme.dylib"
        os.startsWith("mac") && arch in listOf("aarch64", "arm64") -> "macos/arm64/libbulletjme.dylib"
        os == "linux" && arch in listOf("amd64", "x86_64") -> "linux/x86_64/libbulletjme.so"
        os == "linux" && arch in listOf("aarch64", "arm64") -> "linux/arm64/libbulletjme.so"
        else -> null
    }
    onlyIf { relative != null }
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    classpath = files(compileBulletContact.flatMap { it.destinationDirectory }, tasks.named<Jar>("jar").flatMap { it.archiveFile })
    mainClass.set(entry)
    val binary = file("src/main/resources/natives/bullet_dp/$relative")
    if (relative != null) inputs.file(binary)
    systemProperty("mm.native", binary.absolutePath)
    enableAssertions = true
    args("--verify")
}

val checkBulletContact = bulletProbe("checkBulletContact", "NearContactRepro",
    "在独立 JVM 验证当前平台的 Bullet 双精度、版本和 compound 近接触")
val checkBulletRotary = bulletProbe("checkBulletRotary", "RotaryGraphRepro",
    "在独立 JVM 验证旋转传动、岛隔离和拆装角动量")

tasks.named("check") {
    dependsOn(checkBulletNatives, checkBulletContact, checkBulletRotary)
}

val fmodBindingVersion = "3.3.5"
val fmodBinding = "org.lwjgl:lwjgl-fmod:$fmodBindingVersion"
val fmodBindingArchive by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val packageFmodBinding = tasks.register<Jar>("packageFmodBinding") {
    archiveBaseName.set("lwjgl-fmod")
    archiveVersion.set(fmodBindingVersion)
    destinationDirectory.set(layout.buildDirectory.dir("fmod-binding"))
    manifest.attributes("Automatic-Module-Name" to "org.lwjgl.fmod")
    from({ fmodBindingArchive.map { zipTree(it) } }) {
        // 专服在初始化客户端 FMOD 之前就会解析内嵌模块，专服的模块层没有 LWJGL Core。
        exclude("module-info.class", "META-INF/versions/**/module-info.class", "META-INF/MANIFEST.MF")
    }
}

tasks.register<JavaExec>("generateJSDocs") {
    group = "build"
    description = "解析源码并生成 TS 声明文件"
    mainClass.set("cn.solarmoon.spark_core.js.doc.TSDocsGenerator")
    classpath = sourceSets.main.get().runtimeClasspath
}

fun DependencyHandlerScope.additionalRuntimeClasspath(dep: Any) {
    configurations["additionalRuntimeClasspath"].dependencies.add(
        dependencies.create(dep)
    )
}

dependencies {
    // KotlinForForge
    implementation("thedarkcolour:kotlinforforge-neoforge:${property("kotlinforforge_version")}")

    // VoxelCarve：独立纯 Java 16³ 微体素破坏库（api 透传给下游 + jarJar 内嵌，玩家无需单独下载）
    val voxelCarveDep = "io.github.sweetzonzi:voxel_carve-${property("minecraft_version")}-neoforge:${property("voxel_carve_version")}"
    api(voxelCarveDep)
    jarJar(voxelCarveDep)

    // FMOD 3.3.5 绑定面向 FMOD Engine 2.03；Core 及其原生库由 Minecraft 提供。
    implementation(fmodBinding) { isTransitive = false }
    add(fmodBindingArchive.name, fmodBinding)
    jarJar(files(packageFmodBinding))
    add("clientAdditionalRuntimeClasspath", fmodBinding) { isTransitive = false }

    // === 测试依赖 ===
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // jei
    compileOnly("mezz.jei:jei-${property("minecraft_version")}-common-api:${property("jei_version")}")
    compileOnly("mezz.jei:jei-${property("minecraft_version")}-neoforge-api:${property("jei_version")}")
    runtimeOnly("mezz.jei:jei-${property("minecraft_version")}-neoforge:${property("jei_version")}")

    // 玉
    implementation("maven.modrinth:jade:${property("jade_version")}")

    // 兼容 ------------------------------------------------------------------------------------------------------------
    implementation("software.bernie.geckolib:geckolib-neoforge-${property("minecraft_version")}:${property("geckolib_version")}")
    implementation("mod.azure.azurelib:azurelib-neo-${property("minecraft_version")}:${property("azurelib_version")}")
    implementation("dev.kosmx.player-anim:player-animation-lib-forge:${property("player_animator_version")}")
    // 机械动力
    implementation("com.simibubi.create:create-${property("minecraft_version")}:${property("create_version")}:slim") { isTransitive = false }
    compileOnly(platformBinary) { isTransitive = false }
    if (testShips) runtimeOnly(platformBinary) { isTransitive = false }
    compileOnly("dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0") { isTransitive = false }
    implementation("net.createmod.ponder:ponder-neoforge:${property("ponder_version")}+mc${property("minecraft_version")}")
    implementation("dev.engine-room.flywheel:flywheel-neoforge-api-${property("minecraft_version")}:${property("flywheel_version")}")
    runtimeOnly("dev.engine-room.flywheel:flywheel-neoforge-${property("minecraft_version")}:${property("flywheel_version")}")
    implementation("com.tterrag.registrate:Registrate:${property("registrate_version")}")
    // 第一人称
    compileOnly("maven.modrinth:real-camera:0.7.4-beta-1.21.1")
    compileOnly("maven.modrinth:first-person-model:Sx5QD2SF")
    // 加速渲染
    compileOnly("curse.maven:accelerated-rendering-1314021:8366742")
    // Sodium / Embeddium 顶点缓冲快写（compileOnly，运行时检测）
    compileOnly("maven.modrinth:sodium:mc1.21-0.6.0-beta.2-neoforge")
    compileOnly("maven.modrinth:embeddium:1.0.11+mc1.21.1-neoforge")

    // 外部库 ------------------------------------------------------------------------------------------------------------
    // GraalJS 已移除：Molang 改用自研 Mocha 引擎，仓库内不再有任何 org.graalvm 引用。

    // 状态机
//    implementation("io.github.nsk90:kstatemachine-jvm:0.34.2")?.let { jarJar(it) }
//    additionalRuntimeClasspath("io.github.nsk90:kstatemachine-jvm:0.34.2")

    // 本地库 ------------------------------------------------------------------------------------------------------------
    implementation(files(fileTree(mapOf("dir" to "mods", "includes" to listOf("*.jar")))))
    add("devClientMods", "com.sighs.autojs:AutoJS-neoforge-1.21.1:1.0.1")
    add("devClientMods", "maven.modrinth:rhino:2101.2.7-build.85+Rhino-1.21")

    // 编译用，暂时无需依赖
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable")

    implementation(fileTree(mapOf("dir" to "extlibs", "includes" to listOf("*.jar"))))?.let { jarJar(it) }
    additionalRuntimeClasspath(fileTree(mapOf("dir" to "extlibs", "includes" to listOf("*.jar"))))
    implementation(kotlin("stdlib-jdk8"))
}

repositories {
    exclusiveContent {
        forRepository { maven { url = uri("https://maven.ryanhcode.dev/releases") } }
        filter { includeGroup("dev.ryanhcode.sable-companion") }
    }
    mavenLocal()
    mavenCentral()

    maven {
        name = "ModMaven"
        url = uri("https://modmaven.dev")
    }
    maven {
        url = uri("https://www.cursemaven.com")
        content {
            includeGroup("curse.maven")
        }
    }
    maven {
        name = "KosmX's maven"
        url = uri("https://maven.kosmx.dev/")
    }
    maven {
        name = "Jared's maven"
        url = uri("https://maven.blamejared.com/")
    }
    maven {
        name = "Create Maven"
        url = uri("https://maven.createmod.net")
    }
    maven {
        name = "IThundxr Snapshots"
        url = uri("https://maven.ithundxr.dev/snapshots")
    }
    maven {
        url = uri("https://api.modrinth.com/maven")
    }
    maven {
        name = "Kotlin for Forge"
        url = uri("https://thedarkcolour.github.io/KotlinForForge/")
    }
    maven {
        name = "GeckoLib"
        url = uri("https://dl.cloudsmith.io/public/geckolib3/geckolib/maven/")
        content {
            includeGroup("software.bernie.geckolib")
        }
    }
    maven {
        url = uri("https://maven.azuredoom.com/mods")
    }
    maven {
        name = "Sighs Maven"
        url = uri("https://maven.sighs.cc/repository/maven-releases/")
        content {
            includeGroup("com.sighs.autojs")
            includeGroup("io.github.sweetzonzi")
        }
    }
    flatDir {
        dirs("libs")
    }
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).encoding = "UTF-8"
    (options as StandardJavadocDocletOptions).charSet = "UTF-8"
    (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
}

mavenPublishing {
    // 发布目标：自建 Nexus（https://maven.sighs.cc/ 的 maven-releases）。
    // 原先的 publishToMavenCentral(automaticRelease = true) 与 signAllPublications() 已停用：
    // Nexus 不要求 GPG 签名，也不需要 Sonatype 的 staging/release 流程。
    coordinates("io.github.solarmoonqaq", "${property("artifact_id")}-${property("mod_loader")}", "${property("mod_version")}")

    pom {
        name.set("${property("mod_name")}")
        description.set("${property("mod_description")}")
        url.set("${property("mod_url")}")
        inceptionYear.set("2025")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("SolarMoonQAQ")
                name.set("曦月")
                email.set("3213382746@qq.com")
                url.set("https://github.com/SolarMoonQAQ")
            }
        }
        scm {
            connection.set("scm:git:${property("mod_url")}.git")
            developerConnection.set("scm:git:${property("mod_url")}.git")
            url.set("${property("mod_url")}")
        }
    }
}

publishing {
    publications.withType(MavenPublication::class.java).configureEach {
        // 发布物只留 jar 本身：jade / create / geckolib 这些坐标只存在于 Modrinth、
        // CurseForge 等第三方仓库，写进 POM 只会让消费方解析时卡在 Nexus 上。
        // 消费方需要哪个联动 mod，自己声明即可（这些 mod 本来就要装）。
        pom.withXml {
            val root = asNode()
            root.children()
                .filterIsInstance<groovy.util.Node>()
                // POM 的节点名是带命名空间的 QName，取 localPart 比较
                .filter { (it.name() as? groovy.namespace.QName)?.localPart in setOf("dependencies", "dependencyManagement") }
                .forEach { root.remove(it) }
        }
    }
    repositories {
        maven {
            // 版本号以 -SNAPSHOT 结尾时投递到快照仓，其余投递到发布仓
            val isSnapshot = version.toString().endsWith("-SNAPSHOT")
            name = if (isSnapshot) "SighsMavenSnapshots" else "SighsMavenReleases"
            url = uri(
                if (isSnapshot) "https://maven.sighs.cc/repository/maven-snapshots/"
                else "https://maven.sighs.cc/repository/maven-releases/"
            )
            // 凭据放在用户级环境变量里，不写进仓库：
            //   SIGHS_MAVEN_USER / SIGHS_MAVEN_PASS
            credentials {
                username = System.getenv("SIGHS_MAVEN_USER")
                password = System.getenv("SIGHS_MAVEN_PASS")
            }
        }
    }
}

// Gradle 消费方会优先读 .module，而它同样会带上完整依赖清单；关闭生成，
// 让消费方只看到上面那份已清空 dependencies 的 POM。
tasks.withType<GenerateModuleMetadata>().configureEach {
    enabled = false
}

// sable 模式覆盖双模组联动，单模组和空环境用于核对可选依赖隔离。
if (platformMode == "sable-only" || platformMode == "none") {
    configurations.runtimeClasspath { exclude(group = "com.simibubi.create") }
    configurations.testRuntimeClasspath { exclude(group = "com.simibubi.create") }
    configurations[platformTests.runtimeClasspathConfigurationName].exclude(group = "com.simibubi.create")
}

// 测试存档仅位于本项目的平台运行目录。不同测试不得继承上次装配的船体。
val cleanPlatformWorld = tasks.register<Delete>("cleanPlatformWorld") {
    if (platformMode != null) {
        val root = project.file("build/platform-runs").canonicalFile
        val world = gameTestRunDir.get().asFile.resolve("world").canonicalFile
        require(world.parentFile.parentFile == root && world.name == "world")
        delete(world)
    }
}
tasks.named("runGameTestServer") {
    finalizedBy(cleanPlatformWorld)
    dependsOn(platformTests.classesTaskName)
    if (platformMode != null) {
        val dir = gameTestRunDir.get().asFile
        val contactScale = providers.gradleProperty("platformContactImpulseScale").orElse("0.1").get().toDouble()
        require(contactScale in 0.0..1.0) { "platformContactImpulseScale must be between 0 and 1" }
        doFirst {
            val world = dir.resolve("world").canonicalFile
            require(world.parentFile == dir.canonicalFile && world.name == "world")
            if (world.exists()) check(world.deleteRecursively())
            val config = dir.resolve("config/spark_core-common.toml")
            config.parentFile.mkdirs()
            config.writeText("""
                blockingGameTestPhysics = true

                [movingPlatforms]
                enableCollisions = true
                contactImpulseScale = $contactScale
            """.trimIndent() + "\n")
        }
    }
}
