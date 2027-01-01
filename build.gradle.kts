import org.gradle.api.publish.tasks.GenerateModuleMetadata

plugins {
    java
    idea
    `maven-publish`
    id("net.neoforged.moddev.legacyforge") version "2.0.91"
    id("org.jetbrains.kotlin.jvm") version "2.0.0"
}

group = "${project.property("mod_group_id")}.${project.property("mod_id")}"
version = project.property("mod_version") as String

base {
    archivesName.set("${project.property("build_name")}-${project.property("minecraft_version")}-${project.property("mod_loader")}")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

// 独立 GameTest 源集与主模组共用开发运行环境，发布物仅打包 main。
val platformMode = providers.gradleProperty("platformTest").orNull
require(platformMode == null || platformMode in setOf("vs", "create", "none", "vs-create"))
val testShips = platformMode?.contains("vs") == true
val testCreate = platformMode?.contains("create") == true
val platformBinary = "curse.maven:valkyrien-skies-258371:7906689"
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



legacyForge {
    version = "${project.property("minecraft_version")}-${project.property("forge_version")}"

    parchment {
        minecraftVersion = project.property("minecraft_version").toString()
        mappingsVersion = project.property("parchment_mappings_version").toString()
    }

    accessTransformers.from("src/main/resources/META-INF/accesstransformer.cfg")

    mods {
        create(project.property("mod_id") as String) {
            sourceSet(sourceSets.main.get())
            sourceSet(platformTests)
        }
    }

    runs {
        configureEach {
            gameDirectory = if (name == "gameTestServer") gameTestRunDir.get().asFile else project.file("run")
            systemProperty("forge.logging.markers", "REGISTRIES")
            systemProperty("forge.logging.console.level", "info")
        }
        create("client") {
            client()
        }
        create("server") {
            server()
            programArguments.add("--nogui")
        }
        create("gameTestServer") {
            type = "gameTestServer"
            if (platformMode == "none") systemProperty("spark_core.testNoPlatforms", "true")
            systemProperty("forge.enabledGameTestNamespaces", project.property("mod_id").toString())
        }
    }
}

sourceSets.main {
    resources.srcDir("src/generated/resources")

    // 1.20.1 Forge 迁移：已编译物理核心、物理可视化、visual_effect、声速传播音频、通用状态图引擎、
    // 骨骼/IK 求解器、工具/API、事件、行为树、MoLang 解析/运行时与物理 GameTest。
    // 动画渲染、粒子、内容包、GAS 技能系统、JS 与联动等暂不参与编译，
    // 后续按模块逐个迁移并从这里移除排除项。详见 docs/plan/进行中/1.20.1-forge-port.md。
    kotlin {
        exclude(
            "cn/solarmoon/spark_core/animation/anim/**",
            "cn/solarmoon/spark_core/animation/model/**",
            "cn/solarmoon/spark_core/animation/presets/**",
            "cn/solarmoon/spark_core/animation/renderer/**",
            "cn/solarmoon/spark_core/animation/state/**",
            "cn/solarmoon/spark_core/animation/sync/**",
            "cn/solarmoon/spark_core/animation/vanilla/**",
            "cn/solarmoon/spark_core/animation/*.kt",
            "cn/solarmoon/spark_core/client/**",
            "cn/solarmoon/spark_core/command/**",
            "cn/solarmoon/spark_core/compat/CompatDetector.kt",
            "cn/solarmoon/spark_core/compat/accelerated_rendering/**",
            "cn/solarmoon/spark_core/compat/first_person_model/**",
            "cn/solarmoon/spark_core/compat/player_animator/**",
            "cn/solarmoon/spark_core/compat/real_camera/**",
            "cn/solarmoon/spark_core/compat/sodium/**",
            "cn/solarmoon/spark_core/delta_sync/**",
            "cn/solarmoon/spark_core/entity/**",
            "cn/solarmoon/spark_core/entry_builder/**",
            "cn/solarmoon/spark_core/event/CameraFollowHeadEvent.kt",
            "cn/solarmoon/spark_core/event/ChangePresetAnimEvent.kt",
            "cn/solarmoon/spark_core/event/EntityGetWeaponEvent.kt",
            "cn/solarmoon/spark_core/event/EntityTurnEvent.kt",
            "cn/solarmoon/spark_core/event/ItemInHandModelRegisterEvent.kt",
            "cn/solarmoon/spark_core/event/ItemStackInventoryTickEvent.kt",
            "cn/solarmoon/spark_core/event/KeyboardInputTickEvent.kt",
            "cn/solarmoon/spark_core/event/ModelChangeEvent.kt",
            "cn/solarmoon/spark_core/event/PlayerFallEvent.kt",
            "cn/solarmoon/spark_core/event/PlayerGetAttackStrengthEvent.kt",
            "cn/solarmoon/spark_core/event/PlayerRenderAnimInFirstPersonEvent.kt",
            "cn/solarmoon/spark_core/event/RenderWorldShadowEvent.kt",
            "cn/solarmoon/spark_core/event/SparkContentPackAutoPackEvent.kt",
            "cn/solarmoon/spark_core/event/SparkPackageReaderRegisterEvent.kt",
            "cn/solarmoon/spark_core/event/StateMachineRegisterEvent.kt",
            "cn/solarmoon/spark_core/gas/sync/**",
            "cn/solarmoon/spark_core/gas/tasks/**",
            "cn/solarmoon/spark_core/gas/Ability*.kt",
            "cn/solarmoon/spark_core/gas/ActivationContext.kt",
            "cn/solarmoon/spark_core/gas/ASCApplier.kt",
            "cn/solarmoon/spark_core/gas/GameplayTagBuilder.kt",
            "cn/solarmoon/spark_core/gas/InstancingPolicy.kt",
            "cn/solarmoon/spark_core/js/**",
            "cn/solarmoon/spark_core/local_control/**",
            "cn/solarmoon/spark_core/pack/**",
            "cn/solarmoon/spark_core/particle/**",
            "cn/solarmoon/spark_core/registry/client/SparkClientEventRegister.kt",
            "cn/solarmoon/spark_core/registry/client/SparkModelRegister.kt",
            "cn/solarmoon/spark_core/registry/client/SparkParticleProviderRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkAttachments.kt",
            "cn/solarmoon/spark_core/registry/common/SparkCapabilities.kt",
            "cn/solarmoon/spark_core/registry/common/SparkCodeRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkCommandRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkCommonEventRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkDataComponents.kt",
            "cn/solarmoon/spark_core/registry/common/SparkPackModuleRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkParticles.kt",
            "cn/solarmoon/spark_core/registry/common/SparkPayloadRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkRegistries.kt",
            "cn/solarmoon/spark_core/registry/common/SparkStateMachineRegister.kt",
            "cn/solarmoon/spark_core/registry/common/SparkSyncerTypes.kt",
            "cn/solarmoon/spark_core/state_machine/StateMachineApplier.kt",
            "cn/solarmoon/spark_core/state_machine/graph/actions/MoLangAction.kt",
            "cn/solarmoon/spark_core/state_machine/graph/actions/ParticleAction.kt",
            "cn/solarmoon/spark_core/state_machine/graph/actions/PlayAnimAction.kt",
            "cn/solarmoon/spark_core/state_machine/graph/actions/SoundAction.kt",
            "cn/solarmoon/spark_core/state_machine/graph/actions/StopAnimAction.kt",
            "cn/solarmoon/spark_core/state_machine/graph/conditions/MoLangCondition.kt",
            "cn/solarmoon/spark_core/state_machine/presets/AnimPlayDataProvider.kt",
            "cn/solarmoon/spark_core/state_machine/presets/EntityBaseUseAnimStateMachine.kt",
            "cn/solarmoon/spark_core/state_machine/presets/PlayerBaseAnimStateMachine.kt",
            "cn/solarmoon/spark_core/sync/**",
            "cn/solarmoon/spark_core/util/CodecRegistry.kt",
            "cn/solarmoon/spark_core/util/GuiGraphicsUtil.kt",
            "cn/solarmoon/spark_core/util/MoveDirection.kt",
            "cn/solarmoon/spark_core/util/ParticleUtil.kt",
            "cn/solarmoon/spark_core/util/PerspectiveBakedModel.kt",
            "cn/solarmoon/spark_core/util/RenderTypeUtil.kt",
            "cn/solarmoon/spark_core/util/SerializeHelper.kt",
            "cn/solarmoon/spark_core/util/Side.kt",
            "cn/solarmoon/spark_core/visual_effect/ik/**"
        )
    }
    java {
        exclude(
            "cn/solarmoon/spark_core/animation/**",
            "cn/solarmoon/spark_core/particle/**",
            "cn/solarmoon/spark_core/util/RegisterUtil.java",
            "cn/solarmoon/spark_core/mixin/animation/**",
            "cn/solarmoon/spark_core/mixin/compat/azurelib/**",
            "cn/solarmoon/spark_core/mixin/compat/geckolib/**",
            "cn/solarmoon/spark_core/mixin/event/**",
            "cn/solarmoon/spark_core/mixin/resource/**",
            "cn/solarmoon/spark_core/mixin/extension/BlockAttachedEntityMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/BlockEntityMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/DamageSourceMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/EntityMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/LivingEntityMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/LocalPlayerMixin.java",
            "cn/solarmoon/spark_core/mixin/extension/MappedRegistryMixin.java",
            "cn/solarmoon/spark_core/mixin_iris/**",
            "cn/solarmoon/spark_core/gametest/SparkWorldgenPackGameTest.java",
            "cn/solarmoon/spark_core/EntityPatch.java",
            "cn/solarmoon/spark_core/BlockEntityPatch.java",
            "cn/solarmoon/spark_core/api/ParticleEffects.java",
            "cn/solarmoon/spark_core/mixin_interface/IClientLanguageMixin.java",
            "cn/solarmoon/spark_core/molang/AnimatableVariableBinding.java",
            "cn/solarmoon/spark_core/molang/MolangContextRegistry.java",
            "cn/solarmoon/spark_core/molang/MolangEngineHelper.java",
            "cn/solarmoon/spark_core/molang/MolangEntityContext.java",
            "cn/solarmoon/spark_core/molang/MolangLivingContext.java",
            "cn/solarmoon/spark_core/molang/SparkEntityContext.java",
            "cn/solarmoon/spark_core/molang/SparkMolangContext.java",
            "cn/solarmoon/spark_core/molang/SparkMolangEngine.java"
        )
    }
}

sourceSets {
    test {
        kotlin {
            exclude(
                "cn/solarmoon/spark_core/animation/anim/**",
                "cn/solarmoon/spark_core/animation/model/**",
                "cn/solarmoon/spark_core/animation/state/**",
                "cn/solarmoon/spark_core/client/**",
                "cn/solarmoon/spark_core/compat/sodium/**",
                "cn/solarmoon/spark_core/pack/**",
                "cn/solarmoon/spark_core/particle/**"
            )
        }
        java {
            exclude(
                "cn/solarmoon/spark_core/animation/model/**",
                "cn/solarmoon/spark_core/particle/**",
                "cn/solarmoon/spark_core/interop/**"
            )
            // 这两个测试依赖暂未编译的动画 MoLang 上下文，保留通用解析器和运行时测试。
            exclude(
                "cn/solarmoon/spark_core/molang/MolangParserPrecedenceTest.java",
                "cn/solarmoon/spark_core/molang/MolangContextRegistryTest.java"
            )
        }
    }
}

sourceSets.named("test") {
    compileClasspath += sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
}

mixin {
    add(sourceSets.main.get(), "${project.property("mod_id")}.refmap.json")
    config("${project.property("mod_id")}.mixins.json")
}

repositories {
    exclusiveContent {
        forRepository { maven { url = uri("https://maven.valkyrienskies.org") } }
        filter { includeGroup("org.valkyrienskies.core") }
    }
    mavenLocal()
    mavenCentral()
    maven {
        name = "Kotlin for Forge"
        url = uri("https://thedarkcolour.github.io/KotlinForForge/")
    }
    maven {
        name = "Jared's maven"
        url = uri("https://maven.blamejared.com/")
    }
    maven {
        name = "Sighs Maven"
        url = uri("https://maven.sighs.cc/repository/maven-releases/")
    }
    maven {
        url = uri("https://maven.neoforged.net/releases")
    }
    maven {
        url = uri("https://cursemaven.com")
        content {
            includeGroup("curse.maven")
        }
    }
    maven {
        name = "Create Maven"
        url = uri("https://maven.createmod.net")
        content {
            includeGroup("net.createmod.ponder")
        }
    }
}

dependencies {
    implementation("thedarkcolour:kotlinforforge:${project.property("kotlinforforge_version")}")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0")
    modImplementation("io.github.sweetzonzi:voxel_carve-1.20.1-forge:${project.property("voxel_carve_version")}")
    jarJar("io.github.sweetzonzi:voxel_carve-1.20.1-forge:${project.property("voxel_carve_version")}")
    val createBinary = "curse.maven:create-328085:7178761"
    modCompileOnly(createBinary)
    if (testCreate) modRuntimeOnly(createBinary)
    modCompileOnly(platformBinary) { isTransitive = false }
    if (testShips) modRuntimeOnly(platformBinary) { isTransitive = false }
    compileOnly("org.joml:joml-primitives:1.10.0")
    compileOnly("org.valkyrienskies.core:api:1.1.0+cf208d8b56") { isTransitive = false }
    modCompileOnly("net.createmod.ponder:Ponder-Forge-1.20.1:1.0.91") {
        isTransitive = false
    }

    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("performance")
    }
}

// 每次使用独立的超平坦世界，避免自然地形遮蔽天光。保留测试配置和日志。
val prepareGameTestStructures = tasks.register<Sync>("prepareGameTestStructures") {
    into(gameTestRunDir)
    from("src/main/resources/data/spark_core/gameteststructures") { into("gameteststructures") }
    from("src/gametest/server.properties")
    preserve { exclude("world/**", "gameteststructures/**", "server.properties") }
    outputs.upToDateWhen { false }
}

tasks.matching { it.name == "prepareGameTestServerRun" || it.name == "runGameTestServer" }.configureEach {
    dependsOn(prepareGameTestStructures)
}

tasks.named<ProcessResources>("processResources") {
    val replaceProperties = mapOf(
        "minecraft_version" to project.property("minecraft_version"),
        "minecraft_version_range" to project.property("minecraft_version_range"),
        "forge_version" to project.property("forge_version"),
        "forge_version_range" to project.property("forge_version_range"),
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
    filesMatching(listOf("META-INF/mods.toml", "pack.mcmeta")) {
        expand(replaceProperties)
    }
}

tasks.named<Jar>("jar") {
    manifest {
        attributes(
            "Specification-Title" to project.property("mod_id"),
            "Specification-Vendor" to project.property("mod_authors"),
            "Specification-Version" to "1",
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to project.property("mod_authors"),
            "MixinConfigs" to "${project.property("mod_id")}.mixins.json"
        )
    }
}

// 发布 reobfJar 的 Forge 可运行产物，而不是 build/devlibs 的开发 jar。
// 坐标与 1.21.1 在自建 Nexus（https://maven.sighs.cc/）上的 spark-core-neoforge 对齐：
//   io.github.solarmoonqaq:spark-core-forge:<mod_version>
publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "io.github.solarmoonqaq"
            artifactId = "${project.property("artifact_id")}-${project.property("mod_loader")}"
            version = project.property("mod_version").toString()
            artifact(tasks.named("reobfJar"))
            pom {
                name.set(project.property("mod_name").toString())
                description.set(project.property("mod_description").toString())
                url.set(project.property("mod_url").toString())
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
                    connection.set("scm:git:${project.property("mod_url")}.git")
                    developerConnection.set("scm:git:${project.property("mod_url")}.git")
                    url.set(project.property("mod_url").toString())
                }
            }
        }
    }
    repositories {
        maven {
            // 版本号以 -SNAPSHOT 结尾时投递到快照仓，其余投递到发布仓
            val isSnapshot = project.property("mod_version").toString().endsWith("-SNAPSHOT")
            name = if (isSnapshot) "SighsMavenSnapshots" else "SighsMavenReleases"
            url = uri(
                if (isSnapshot) "https://maven.sighs.cc/repository/maven-snapshots/"
                else "https://maven.sighs.cc/repository/maven-releases/"
            )
            // 凭据放在用户级环境变量里，不写进仓库：
            //   SIGHS_MAVEN_USER / SIGHS_MAVEN_PASS
            credentials {
                username = providers.environmentVariable("SIGHS_MAVEN_USER").orNull
                password = providers.environmentVariable("SIGHS_MAVEN_PASS").orNull
            }
        }
    }
}

// 显式关闭 .module 生成，确保消费方只读取干净的 POM（不携带第三方仓库依赖清单）。
tasks.withType<GenerateModuleMetadata>().configureEach {
    enabled = false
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
        val vsTest = testShips
        val contactScale = providers.gradleProperty("platformContactImpulseScale").orElse("0.1").get().toDouble()
        require(contactScale in 0.0..1.0) { "platformContactImpulseScale must be between 0 and 1" }
        doFirst {
            val world = dir.resolve("world").canonicalFile
            require(world.parentFile == dir.canonicalFile && world.name == "world")
            if (world.exists()) check(world.deleteRecursively())
            if (vsTest) {
                // 动态对照在船厂区块就绪后释放双船，VS 物理线程异步步进。
                val vsConfig = world.resolve("serverconfig/valkyrienskies/vs-core-server.toml")
                vsConfig.parentFile.mkdirs()
                vsConfig.writeText("""
                    ["Connectivity Settings (Experimental)"]
                    enableConnectivity = true
                    ["Krunch Konfig"]
                    shipLoadFreezeSeconds = 0.0
                    ["Physics Thread Settings"]
                    synchronizePhysics = false
                    physicsTicksPerGameTick = 3
                """.trimIndent())
            }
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
