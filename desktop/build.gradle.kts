import java.util.Locale.getDefault

plugins {
    id("java")
    id("application")
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

enum class PlatformType {
    WINDOWS_X64,
    WINDOWS_ARM64,
    MACOS_X64,
    MACOS_ARM64,
    LINUX_X64,
    LINUX_ARM64;
}

enum class OSType {
    WINDOWS,
    MACOS,
    LINUX
}

val os: String = System.getProperty("os.name").lowercase()
val arch: String = System.getProperty("os.arch").lowercase()
val platformType = when {
    os.contains("win") && (arch.contains("aarch") || arch.contains("arm")) -> PlatformType.WINDOWS_ARM64
    os.contains("win") -> PlatformType.WINDOWS_X64
    os.contains("mac") && (arch.contains("aarch") || arch.contains("arm")) -> PlatformType.MACOS_ARM64
    os.contains("mac") -> PlatformType.MACOS_X64
    os.contains("linux") && (arch.contains("aarch") || arch.contains("arm")) -> PlatformType.LINUX_ARM64
    else -> PlatformType.LINUX_X64
}
val osType = when (platformType) {
    PlatformType.WINDOWS_X64, PlatformType.WINDOWS_ARM64 -> OSType.WINDOWS
    PlatformType.MACOS_X64, PlatformType.MACOS_ARM64 -> OSType.MACOS
    PlatformType.LINUX_X64, PlatformType.LINUX_ARM64 -> OSType.LINUX
}
dependencies {
    compileOnly(files("../libs/android.jar"))
    runtimeOnly(files("../libs/android.jar"))
    implementation(files("../libs/slick.jar"))
    implementation(files("../libs/jogg-0.0.7.jar"))
    implementation(files("../libs/jorbis-0.0.15.jar"))
    implementation(files("../libs/android-platform-lib.jar"))
    implementation("com.google.code.gson:gson:2.13.1")
    implementation(libs.httpclient)
    implementation(libs.lwjgl)
    implementation(libs.lwjgl.util)
    when (osType) {
        OSType.WINDOWS -> runtimeOnly("org.lwjgl.lwjgl:lwjgl-platform:${libs.versions.lwjglVersion}:natives-windows")
        OSType.LINUX -> runtimeOnly("org.lwjgl.lwjgl:lwjgl-platform:${libs.versions.lwjglVersion}:natives-linux")
        OSType.MACOS -> runtimeOnly("org.lwjgl.lwjgl:lwjgl-platform:${libs.versions.lwjglVersion}:natives-osx")
    }
}

val appName: String by project

val appVersion: String = project.version.toString()
val mainClassName = "${project.group}.simulator.SimulatorMain"
val originalMainClassName = "${project.group}.java.Main"

application {
    applicationName = appName
    mainClass = mainClassName
    applicationDefaultJvmArgs = listOf(
        "-Djava.library.path=lib/natives",
        "-Dfile.encoding=UTF-8",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "-XX:ActiveProcessorCount=2",
        "-XX:MaxDirectMemorySize=128m",
        "-Xmx384m",
    )
}


val platformId = platformType.name.lowercase(getDefault()).replace("_", "-")

// ======================== rocketConnector Native Build ========================

val rocketConnectorNativeDir = layout.buildDirectory.dir("native/rocketConnector")
val rocketConnectorSourceDir = layout.projectDirectory.dir("../native/rocketConnector")
val libRocketRoot = providers.environmentVariable("LIBROCKET_ROOT").map { File(it).absolutePath }
val windowsNativeRuntimeContract = rootProject.file("native/windows-x64-runtime.txt")
val guiNativesDir = providers.gradleProperty("guiNativesDir")
    .orElse(providers.environmentVariable("RWMOD_GUI_NATIVES"))


fun rocketConnectorLibraryName(): String {
    return when (osType) {
        OSType.WINDOWS -> "rocketConnector64.dll"
        OSType.LINUX -> "librocketConnector.so"
        OSType.MACOS -> "librocketConnector.dylib"
    }
}

fun getLibrocketRoot(): String? = libRocketRoot.orNull

fun requireLibrocketRoot(): String {
    return getLibrocketRoot() ?: throw GradleException("LIBROCKET_ROOT environment variable is not set")
}

fun libRocketBuildDirs(root: String): List<File> {
    return listOf(File(root).resolve("Build/build"), File(root).resolve("Build/build/Release"))
        .filter { it.exists() }
}

fun nativeLibraryPatterns(): List<String> = when (osType) {
    OSType.WINDOWS -> listOf("*.dll")
    OSType.LINUX -> listOf("*.so", "*.so.*")
    OSType.MACOS -> listOf("*.dylib", "*.dylib.*")
}

fun requiredWindowsNativeLibraries(): List<String> = windowsNativeRuntimeContract
    .readLines(Charsets.UTF_8)
    .map(String::trim)
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .map { line -> line.substringAfter(":") }

fun libRocketRuntimePatterns(): List<String> = when (osType) {
    OSType.WINDOWS -> listOf("Rocket*.dll", "libRocket*.dll", "librocket*.dll")
    OSType.LINUX -> listOf("libRocket*.so", "libRocket*.so.*")
    OSType.MACOS -> listOf("libRocket*.dylib", "libRocket*.dylib.*")
}


val configureRocketConnectorNative by tasks.registering(Exec::class) {
    inputs.dir(rocketConnectorSourceDir)
    inputs.property("libRocketRoot", libRocketRoot.orElse(""))
    inputs.property("javaHome", System.getProperty("java.home"))
    outputs.file(rocketConnectorNativeDir.map { it.file("CMakeCache.txt") })
    doFirst {
        val root = requireLibrocketRoot().replace("\\", "/")
        environment("LIBROCKET_ROOT", root)
        val javaHome = System.getProperty("java.home").replace("\\", "/")
        val cmakeArgs = mutableListOf(
            "cmake",
            "-S", rocketConnectorSourceDir.asFile.absolutePath,
            "-B", rocketConnectorNativeDir.get().asFile.absolutePath,
            "-UlibRocket_*",
            "-DLibRocket_ROOT=$root",
            "-DJAVA_HOME=$javaHome"
        )
        val toolchainFile = System.getenv("CMAKE_TOOLCHAIN_FILE")
        if (toolchainFile != null) {
            cmakeArgs += "-DCMAKE_TOOLCHAIN_FILE=$toolchainFile"
        }
        val cmakeGenerator = System.getenv("CMAKE_GENERATOR")
        if (cmakeGenerator != null) {
            cmakeArgs += listOf("-G", cmakeGenerator)
        }
        commandLine(cmakeArgs)
    }
}

val buildRocketConnectorNative by tasks.registering(Exec::class) {
    dependsOn(configureRocketConnectorNative)
    inputs.dir(rocketConnectorSourceDir)
    inputs.file(rocketConnectorNativeDir.map { it.file("CMakeCache.txt") })
    inputs.property("libRocketRoot", libRocketRoot.orElse(""))
    outputs.file(rocketConnectorNativeDir.map { it.file(rocketConnectorLibraryName()) })
    doFirst {
        val root = requireLibrocketRoot()
        environment("LIBROCKET_ROOT", root)
    }
    commandLine("cmake", "--build", rocketConnectorNativeDir.get().asFile.absolutePath, "--config", "Release")
}

val copyLibRocketRuntimeLibraries by tasks.registering(Copy::class) {
    dependsOn(buildRocketConnectorNative)
    inputs.property("libRocketRoot", libRocketRoot.orElse(""))
    from({
        val root = requireLibrocketRoot()
        val libDirs = libRocketBuildDirs(root)
        if (libDirs.isEmpty()) {
            throw GradleException("LIBROCKET_ROOT does not contain Build/build or Build/build/Release: $root")
        }
        libDirs
    }) {
        include(libRocketRuntimePatterns())
    }
    into(rocketConnectorNativeDir)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// ======================== Extract LWJGL Natives ========================

val extractNatives by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("libs/natives"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.contains("natives-") }
            .map { zipTree(it) }
    })
}

val assembledNativeRuntimeDir = layout.buildDirectory.dir("native/runtime")

val assembleNativeRuntime by tasks.registering(Sync::class) {
    group = "distribution"
    description = "组装自检与发布共同使用的原生运行时。"
    dependsOn(extractNatives, copyLibRocketRuntimeLibraries)
    inputs.property("guiNativesDir", guiNativesDir.orElse(""))
    from(layout.buildDirectory.dir("libs/natives")) { include(nativeLibraryPatterns()) }
    from(rocketConnectorNativeDir) { include(nativeLibraryPatterns()) }
    from(guiNativesDir.map { file(it) }) { include(nativeLibraryPatterns()) }
    from(windowsNativeRuntimeContract)
    into(assembledNativeRuntimeDir)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    doFirst {
        guiNativesDir.orNull?.let { configuredPath ->
            val source = file(configuredPath)
            if (!source.isDirectory) throw GradleException("GUI native directory does not exist: $source")
        }
    }
}

val simulatorNativeLoadSelfCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "真实加载与成品相同的 connector 及动态链接依赖闭包。"
    dependsOn("classes", assembleNativeRuntime)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("${project.group}.simulator.SimulatorNativeLoadSelfCheck")
    workingDir = rootProject.projectDir
    maxHeapSize = "128m"
    jvmArgs(
        "-Djava.library.path=${assembledNativeRuntimeDir.get().asFile.absolutePath}",
        "-Dfile.encoding=UTF-8",
        "-XX:ActiveProcessorCount=1",
    )
}

// ======================== Jar ========================

tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    from(tasks.named<JavaCompile>("compileJava").map { it.outputs.files })
    from(tasks.named("compileKotlin").map { it.outputs.files })

    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest {
        attributes["Main-Class"] = mainClassName
    }
}

tasks.register<JavaExec>("runOriginal") {
    group = "application"
    description = "运行原版 1.15 桌面客户端。"
    dependsOn(extractNatives, copyLibRocketRuntimeLibraries, "classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(originalMainClassName)
    workingDir = rootProject.projectDir
}

tasks.register<JavaExec>("simulatorSelfCheck") {
    group = "verification"
    description = "以严格 headless 模式加载地图并执行固定 Tick。"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(mainClassName)
    args(
        "--self-check",
        "--ticks", "3",
        "--mod-source", "simulator-queue-self-check=${project.layout.projectDirectory.dir("src/selfCheckMod").asFile.absolutePath}",
    )
    workingDir = rootProject.projectDir
    maxHeapSize = "384m"
    jvmArgs(
        "-Djava.awt.headless=true",
        "-Dfile.encoding=UTF-8",
        "-XX:ActiveProcessorCount=2",
        "-XX:MaxDirectMemorySize=128m",
    )
}

tasks.register<JavaExec>("simulatorProtocolSelfCheck") {
    group = "verification"
    description = "验证仿真 JSONL 协议常量，不启动引擎。"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(mainClassName)
    args("--protocol-self-check")
    workingDir = rootProject.projectDir
    maxHeapSize = "128m"
    jvmArgs("-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-XX:ActiveProcessorCount=1")
}

tasks.register<JavaExec>("simulatorEventStreamSelfCheck") {
    group = "verification"
    description = "验证 trace 丢弃证据与 gzip JSONL 分段录制，不启动原版引擎。"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("${project.group}.simulator.SimulatorEventStreamSelfCheck")
    workingDir = rootProject.projectDir
    maxHeapSize = "128m"
    jvmArgs("-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-XX:ActiveProcessorCount=1")
}

tasks.register<JavaExec>("simulatorUnsafeAccessSelfCheck") {
    group = "verification"
    description = "验证 unsafe-dev 的 JDK 私有成员与对象句柄，不启动原版引擎。"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("${project.group}.simulator.SimulatorUnsafeAccessSelfCheck")
    workingDir = rootProject.projectDir
    maxHeapSize = "128m"
    jvmArgs(
        "-Djava.awt.headless=true",
        "-Dfile.encoding=UTF-8",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "-XX:ActiveProcessorCount=1",
    )
}

tasks.register<JavaExec>("simulatorIntegrationServer") {
    group = "verification"
    description = "以暂停状态启动协议集成检查服务。"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(mainClassName)
    args(
        "--server",
        "--start-paused",
        "--project-id",
        "integration-check",
        "--session-directory",
        providers.gradleProperty("simulatorSessionDirectory").get(),
    )
    workingDir = rootProject.projectDir
    maxHeapSize = "384m"
    jvmArgs(
        "-Djava.awt.headless=true",
        "-Dfile.encoding=UTF-8",
        "-XX:ActiveProcessorCount=2",
        "-XX:MaxDirectMemorySize=128m",
    )
}

// ======================== Run ========================

tasks.named<JavaExec>("run") {
    workingDir = project.file("..")
    maxHeapSize = "384m"
    jvmArgs("-Djava.awt.headless=true", "-XX:ActiveProcessorCount=2", "-XX:MaxDirectMemorySize=128m")
}

// ======================== Tar/Zip Distribution ========================

tasks.named("distTar").configure { dependsOn(extractNatives, copyLibRocketRuntimeLibraries) }
tasks.named("distZip").configure { dependsOn(extractNatives, copyLibRocketRuntimeLibraries) }

val runtimeFontFiles = listOf(
    "Delicious-Roman.otf",
    "Delicious-Italic.otf",
    "Delicious-Bold.otf",
    "Delicious-BoldItalic.otf",
    "Roboto-Regular.ttf",
    "Roboto-Bold.ttf",
    "NotoSansCJKsc-Regular.otf",
    "DroidSansFallback.ttf",
)

distributions {
    main {
        contents {
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            from(layout.buildDirectory.dir("libs/natives")) {
                include(nativeLibraryPatterns())
                into("lib/natives")
            }
            from(rocketConnectorNativeDir) {
                include(nativeLibraryPatterns())
                into("lib/natives")
            }
            getLibrocketRoot()?.let { root ->
                libRocketBuildDirs(root).forEach { libDir ->
                    from(libDir) {
                        include(libRocketRuntimePatterns())
                        into("lib/natives")
                    }
                }
            }

            from(project.file("../res")) { into("res") }
            from(project.file("../assets")) { into("assets") }
            from(project.file("../font")) {
                include(runtimeFontFiles)
                into("font")
            }
        }
    }
}


// ======================== Jpackage Distribution ========================

val jpackageInputDir = layout.buildDirectory.dir("jpackage/input")
val jpackageImageDir = layout.buildDirectory.dir("jpackage/image")
val stagedDesktopDistDir = layout.buildDirectory.dir("jpackage/distributions/$platformId")

val stageJpackageInput by tasks.registering(Sync::class) {
    group = "distribution"
    description = "Stage application jars and natives for jpackage."
    dependsOn("jar", assembleNativeRuntime, simulatorNativeLoadSelfCheck)

    from(tasks.named<Jar>("jar"))
    from({
        configurations.runtimeClasspath.get()
            .filter { it.extension == "jar" && !it.name.contains("natives-") }
    })
    from(assembledNativeRuntimeDir) { into("natives") }
    into(jpackageInputDir)
}

val createJpackageImage by tasks.registering(Exec::class) {
    group = "distribution"
    description = "Create a jpackage app image for the current platform."
    dependsOn(stageJpackageInput)
    inputs.dir(jpackageInputDir)
    outputs.dir(jpackageImageDir)

    doFirst {
        delete(jpackageImageDir.get().asFile)

        val mainJarName = tasks.named<Jar>("jar").get().archiveFileName.get()
        val jpackageBinary = if (os.contains("win")) "jpackage.exe" else "jpackage"
        val currentJavaHome = File(System.getProperty("java.home"))
        val currentJpackage = currentJavaHome.resolve("bin/$jpackageBinary")
        val jpackageExecutable = if (currentJpackage.exists()) {
            currentJpackage
        } else
            throw GradleException(
                "jpackage not found. Install a JDK that includes jpackage (17+)"
            )

        val args = mutableListOf(
            "--type", "app-image",
            "--name", appName,
            "--app-version", appVersion,
            "--dest", jpackageImageDir.get().asFile.absolutePath,
            "--input", jpackageInputDir.get().asFile.absolutePath,
            "--main-jar", mainJarName,
            "--main-class", mainClassName,
            "--java-options", "-Dfile.encoding=UTF-8",
            "--java-options", "-Djava.library.path=\$APPDIR/natives",
            "--java-options", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--java-options", "-XX:ActiveProcessorCount=2",
            "--java-options", "-XX:MaxDirectMemorySize=128m",
            "--java-options", "-Xmx384m"
        )

        val iconDir = file("src/main/resources/icons")
        when (osType) {
            OSType.WINDOWS -> {
                val ico = iconDir.resolve("logo.ico")
                if (ico.exists()) args += listOf("--icon", ico.absolutePath)
            }

            OSType.MACOS -> {
                val icns = iconDir.resolve("logo.icns")
                if (icns.exists()) args += listOf("--icon", icns.absolutePath)
            }

            OSType.LINUX -> {
                val png = iconDir.resolve("logo.png")
                if (png.exists()) args += listOf("--icon", png.absolutePath)
            }
        }

        commandLine(jpackageExecutable.absolutePath, *args.toTypedArray())
    }

    doLast {
        val imageAppDir = jpackageImageDir.get().asFile.resolve(if (os.contains("mac")) "$appName.app" else appName)
        listOf("res", "assets", "font").forEach { resDir ->
            val srcDir = rootProject.file(resDir)
            if (srcDir.exists() && srcDir.isDirectory) {
                project.copy {
                    from(srcDir) {
                        if (resDir == "font") include(runtimeFontFiles)
                    }
                    into(imageAppDir.resolve(resDir))
                }
            }
        }


    }
}

tasks.register<Sync>("stageDesktopDistribution") {
    group = "distribution"
    description = "Stage the jpackage app image and metadata for packaging."
    dependsOn(createJpackageImage)
    inputs.file(windowsNativeRuntimeContract)
    doFirst {
        val existing = stagedDesktopDistDir.get().asFile
        repeat(10) {
            if (!existing.exists() || existing.deleteRecursively()) return@doFirst
            Thread.sleep(250)
        }
        throw GradleException("Unable to clear staged distribution directory: $existing")
    }
    from(jpackageImageDir.map { it.dir(if (os.contains("mac")) "$appName.app" else appName) }) {
        exclude(
            "cache/**",
            "saves/**",
            "mods/**",
            "maps/**",
            "replays/**",
            "screenshots/**",
            ".rwmod/**",
            "crashes.txt",
            "*.log",
            "font/**",
            "assets/music/**",
        )
    }
    from(rootProject.projectDir) {
        include(*(runtimeFontFiles.map { "font/$it" } + "assets/music/**").toTypedArray())
    }
    from(rootProject.file("LICENSE"))
    from(rootProject.file("README.md"))
    into(stagedDesktopDistDir.map { it.dir(appName) })

    doLast {
        val stagedAppDir = stagedDesktopDistDir.get().asFile.resolve(appName)
        val requiredFiles = runtimeFontFiles.map { rootProject.file("font/$it") } +
            rootProject.fileTree("assets/music").files
        val missing = requiredFiles.filter { source ->
            !stagedAppDir.resolve(source.relativeTo(rootProject.projectDir).path).isFile
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Staged distribution is missing runtime resources: " +
                    missing.joinToString { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath }
            )
        }
        if (osType == OSType.WINDOWS) {
            val natives = stagedAppDir.resolve("app/natives")
            val requiredNatives = requiredWindowsNativeLibraries()
            val missingNatives = requiredNatives.filter { !natives.resolve(it).isFile }
            if (missingNatives.isNotEmpty()) {
                throw GradleException(
                    "Staged distribution is missing GUI native dependencies: ${missingNatives.joinToString()}"
                )
            }
        }
    }
}

if (osType == OSType.WINDOWS) {
    tasks.register<Zip>("packageDesktopDistribution") {
        group = "distribution"
        description = "Create a zip archive for the current platform jpackage app image."
        dependsOn("stageDesktopDistribution")
        destinationDirectory.set(layout.buildDirectory.dir("distributions"))
        archiveFileName.set("$appName-$appVersion-$platformId-desktop.zip")

        from(stagedDesktopDistDir.map { it.dir(appName) }) {
            into(appName)
        }
    }
} else {
    tasks.register<Exec>("packageDesktopDistribution") {
        group = "distribution"
        description =
            "Create a zip archive for the current platform jpackage app image using system zip to preserve Unix permissions."
        dependsOn("stageDesktopDistribution")

        val stagedAppDir = stagedDesktopDistDir.get().asFile.resolve(appName)
        val outputZip = layout.buildDirectory.dir("distributions")
            .get().asFile.resolve("$appName-$appVersion-$platformId-desktop.zip")

        workingDir(stagedAppDir.parentFile)
        outputs.file(outputZip)

        doFirst {
            val outputDir = layout.buildDirectory.dir("distributions").get().asFile
            outputDir.mkdirs()
            if (outputZip.exists()) {
                outputZip.delete()
            }
        }

        commandLine(
            "zip", "-qr",
            outputZip.absolutePath,
            appName
        )
    }
}
