import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

version = "0.1.3"

group = "slang"

plugins {
    id("java")
    idea
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

val minimumIdeaVersion = "2026.2"
val minimumIdeaBuild = "262.8665.258"
val toolboxInventory = ToolboxInstallations.inventory(providers, layout)

idea.module.excludeDirs.add(file("vcpkg_installed"))

repositories {
    maven("https://cache-redirector.jetbrains.com/intellij-dependencies")
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
        jetbrainsRuntime()
    }
}

dependencies {
    intellijPlatform {
        // Local IDEs are opt-in; release builds always use the pinned baseline.
        val localIdePath = providers.gradleProperty("localIdePath").orNull
        if (localIdePath != null) {
            local(localIdePath)
        } else {
            intellijIdea(minimumIdeaVersion)
        }
        pluginVerifier("1.410")
        zipSigner()

        bundledModule("intellij.platform.lsp")
        bundledPlugin("com.intellij.modules.json")
        bundledPlugin("com.intellij.mcpServer") // The plugin descriptor keeps MCP optional at runtime.
        bundledModule("intellij.platform.vcs.impl") // Exercise the real pre-commit analysis service in tests.
        bundledModule("intellij.spellchecker")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
    // Use the IDE's Gson; do not bundle a separate copy across plugin classloaders.
    compileOnly("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
    testImplementation("junit:junit:4.13.2") // IntelliJ's test fixtures extend JUnit 3 classes.
    testImplementation("org.junit.platform:junit-platform-launcher:1.10.0")
}

java {
    // Use the JDK running Gradle; --release below targets the minimum IDE's Java version.
    toolchain.languageVersion = JavaLanguageVersion.of(JavaVersion.current().majorVersion.toInt())
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

val windowsHost = System.getProperty("os.name").startsWith("Windows")
val hostOs =
    when {
        windowsHost -> "windows"
        System.getProperty("os.name").startsWith("Mac") -> "osx"
        else -> "linux"
    }
val hostArch: String =
    when (System.getProperty("os.arch").lowercase()) {
        "amd64",
        "x86_64" -> "x64"
        "aarch64",
        "arm64" -> "arm64"
        else -> System.getProperty("os.arch")
    }
val testTriplet = "$hostArch-$hostOs"
tasks.processResources {
    exclude("**/__pycache__/**", "**/*.pyc")
}

// Only a distribution built with a tested native artifact should inject the observer.
providers.gradleProperty("vulkanObserverDir").orNull?.let { path ->
    require(testTriplet == "x64-linux")
    val observer = file(path)
    val artifacts = listOf("libslang_observer.so", "VkLayer_slang_observer.json")
    require(artifacts.all { observer.resolve(it).isFile }) { "Incomplete Vulkan observer: $observer" }
    tasks.processResources {
        from(observer) {
            include(artifacts)
            into("renderdoc/observer/x64-linux")
        }
    }
}

val vcpkgName = if (windowsHost) "vcpkg.exe" else "vcpkg"
val vcpkgRoot = providers.environmentVariable("VCPKG_ROOT").getOrElse("")
val testInstalled = layout.projectDirectory.dir("vcpkg_installed")
val testSlangd = testInstalled.file("$testTriplet/tools/shader-slang/${if (windowsHost) "slangd.exe" else "slangd"}")
val testClangFormat =
    testInstalled.file("$testTriplet/tools/clang-format/${if (windowsHost) "clang-format.exe" else "clang-format"}")
val generateClangFormatPort =
    tasks.register<GenerateClangFormatPort>("generateClangFormatPort") {
        description = "Resolve a prebuilt clang-format matching LLVM at the project's vcpkg baseline."
        group = "verification"
        manifest.set(layout.projectDirectory.file("vcpkg.json"))
        hostPlatform.set(testTriplet)
        portDirectory.set(layout.buildDirectory.dir("generated/vcpkg-ports/clang-format"))
    }
val installTestDependencies =
    tasks.register<Exec>("installTestDependencies") {
        val configuredRoot = vcpkgRoot
        dependsOn(generateClangFormatPort)
        description = "Install the pinned Slang and clang-format test dependencies using vcpkg."
        group = "verification"
        workingDir(layout.projectDirectory)
        commandLine(
            if (vcpkgRoot.isNotBlank()) File(vcpkgRoot, vcpkgName).absolutePath else vcpkgName,
            "install",
            "--triplet=$testTriplet",
            "--host-triplet=$testTriplet",
            "--x-install-root=${testInstalled.asFile.absolutePath}",
            "--overlay-ports=${generateClangFormatPort.get().portDirectory.get().asFile.absolutePath}")
        // Let vcpkg check its package state on every run; unchanged installations are inexpensive.
        doFirst {
            require(configuredRoot.isNotBlank()) {
                "Tests require VCPKG_ROOT to point to a bootstrapped vcpkg checkout."
            }
        }
    }

run {
    val directory = layout.buildDirectory.dir("native/compiler/$testTriplet").get().asFile
    val sdk = testInstalled.dir("$testTriplet/include").asFile
    val host = directory.resolve(if (windowsHost) "worker.exe" else "worker")
    val cmake = layout.buildDirectory.dir("cmake/compiler/$testTriplet").get().asFile
    val configureWorker = tasks.register<Exec>("configureWorker") {
        description = "Configure the native SDK worker for the current host."
        dependsOn(installTestDependencies)
        inputs.file("native/compiler/CMakeLists.txt")
        inputs.property("include", sdk.absolutePath)
        outputs.file(cmake.resolve("CMakeCache.txt"))
        commandLine("cmake", "-S", "native/compiler", "-B", cmake, "-DCMAKE_BUILD_TYPE=Release",
            "-DSLANG_INCLUDE=$sdk", "-DWORKER_OUTPUT=$directory")
        if (hostOs == "osx") args("-DCMAKE_OSX_ARCHITECTURES=x86_64;arm64")
    }
    val compileWorker = tasks.register<Exec>("compileWorker") {
        description = "Build the isolated Slang SDK compiler."
        dependsOn(configureWorker)
        inputs.dir("native/compiler")
        inputs.files(fileTree(sdk) { include("slang*.h") })
        outputs.file(host)
        commandLine("cmake", "--build", cmake, "--config", "Release")
    }
    val workerPlatform = if (hostOs == "osx") "universal-osx" else testTriplet
    val otherWorkers = providers.environmentVariable("SLANG_PLATFORM_WORKERS").orNull
    tasks.named<Zip>("buildPlugin") {
        filesMatching("**/native/compiler/*/worker*") { permissions { unix("755") } }
        if (otherWorkers != null) {
            for (relative in listOf("x64-windows/worker.exe", "universal-osx/worker")) {
                val binary = file(otherWorkers).resolve(relative)
                require(binary.isFile) { "Missing compiler worker: $relative" }
                from(binary) {
                    into("native/compiler/${relative.substringBefore('/')}")
                    filePermissions { unix("755") }
                }
            }
        }
    }
    tasks.withType<PrepareSandboxTask>().configureEach {
        if (name.endsWith("Sandbox")) {
            dependsOn(compileWorker)
            from(host) {
                into("${rootProject.name}/native/compiler/$workerPlatform")
                filePermissions { unix("755") }
            }
        }
    }
    tasks.withType<Test>().configureEach {
        if (name in setOf("validationBenchmark", "test", "renderDocTest", "gpuIdePerformanceTest", "gpuSoakTest")) {
            dependsOn(compileWorker)
            inputs.file(host)
            systemProperty("slang.test.worker", host.absolutePath)
            providers.environmentVariable("SLANG_TEST_SDK_ROOTS").orNull?.let { systemProperty("slang.test.sdkRoots", it) }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_25)
    compilerOptions.apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_4)
}

val mcpSmokeTest = providers.gradleProperty("mcpSmokeTest").map(String::toBoolean).getOrElse(false)
val mcpSmokeTests = listOf("McpCallsTest", "McpRegistrationTest", "McpRouterVisibilityTest")

/** Registers the shared sandbox lifecycle. Projects and launch options are supplied by each playground. */
fun registerPluginPlayground(
    taskName: String,
    ide: PlaygroundIde,
    suffix: String = ide.suffix,
    prepareProject: PreparePlayground.() -> Unit = {},
    configureLaunch: LaunchPlayground.() -> Unit = {},
) {
    val ideInstallation = toolboxInventory.map { ToolboxInstallations.find(it, ide.displayName, ide.productCodes) }
    val playground = layout.buildDirectory.dir("playground$suffix")
    val sandbox = intellijPlatform.sandboxContainer.dir("${project.name}/IU-$minimumIdeaVersion")
    val logTaskName = "playgroundLog$suffix"
    val sandboxRegistration = "${taskName}Sandbox"
    val installedSlangd = testSlangd
    val stopPlayground = tasks.register<StopPlayground>("stopPlayground$suffix") {
        description = "Stop the running ${ide.displayName} playground."
        configDirectory.set(sandbox.map { it.dir("config_$taskName") })
        systemDirectory.set(sandbox.map { it.dir("system_$taskName") })
    }
    val preparePlayground =
        tasks.register<PreparePlayground>("preparePlayground$suffix") {
            mustRunAfter(stopPlayground)
            group = "IntelliJ platform"
            description = "Refresh the project templates for the ${ide.displayName} playground."
            templateDirectory.set(layout.projectDirectory.dir("dev/playground"))
            playgroundDirectory.set(playground)
            slangdCandidate.set(installedSlangd.asFile.absolutePath)
            clangFormatCandidate.set(testClangFormat.asFile.absolutePath)
            searchPath.set(providers.environmentVariable("PATH").getOrElse(""))
            outputs.upToDateWhen { false }
            prepareProject()
        }

    val syncAppearance =
        tasks.register<SyncSandboxAppearance>("syncSandboxAppearance$suffix") {
            group = "IntelliJ platform"
            description = "Copy the user's appearance settings into the ${ide.displayName} sandbox."
            installation.set(layout.dir(ideInstallation))
            val home = providers.systemProperty("user.home").get()
            val configRoot =
                when (hostOs) {
                    "windows" -> providers.environmentVariable("APPDATA").getOrElse("$home/AppData/Roaming")
                    "osx" -> "$home/Library/Application Support"
                    else -> providers.environmentVariable("XDG_CONFIG_HOME").getOrElse("$home/.config")
                }
            userConfigRoot.set("$configRoot/JetBrains")
        }

    // Use the Gradle plugin for sandbox staging only. Its RunIdeTask owns the IDE process and
    // streams the entire console, so it must not be in the playground's launch graph.
    intellijPlatformTesting.runIde.register(sandboxRegistration) {
        localPath.set(layout.dir(ideInstallation))
        sandboxDirectory.set(sandbox)
        splitMode.set(false)
        prepareSandboxTask {
            sandboxSuffix.set("_$taskName")
        }
        task.configure {
            group = null
            enabled = false
        }
        plugins {
            if (ide == PlaygroundIde.CLION &&
                !providers.gradleProperty("playgroundPython").map(String::toBoolean).getOrElse(false)) {
                // Some Toolbox CLion builds ship a Python ML module with a broken classloader dependency.
                disablePlugin("PythonCore")
            }
        }
    }

    val stageSandbox = tasks.named<PrepareSandboxTask>("prepareSandbox_$sandboxRegistration") {
        dependsOn(stopPlayground)
    }
    val platformOs = hostOs
    val platformArchitecture = hostArch
    tasks.register<LaunchPlayground>(taskName) {
        group = "IntelliJ platform"
        description = "Prepare the ${ide.displayName} sandbox, then open the playground independently of Gradle."
        dependsOn(preparePlayground, syncAppearance)
        installation.set(layout.dir(ideInstallation))
        playgroundDirectory.set(playground)
        configDirectory.set(stageSandbox.flatMap { it.sandboxConfigDirectory })
        pluginsDirectory.set(stageSandbox.flatMap { it.sandboxPluginsDirectory })
        systemDirectory.set(stageSandbox.flatMap { it.sandboxSystemDirectory })
        logDirectory.set(stageSandbox.flatMap { it.sandboxLogDirectory })
        vcpkgSlangd.set(preparePlayground.flatMap { it.connectNativeTools }.map { enabled ->
            if (enabled) installedSlangd else null
        })
        ideName.set(ide.displayName)
        configureCMake.set(ide == PlaygroundIde.CLION)
        hostOs.set(platformOs)
        hostArchitecture.set(platformArchitecture)
        logTask.set(logTaskName)
        vmOptionsVariable.set(ide.vmOptionsVariable)
        if (taskName == "runPlugin" || taskName == "runPluginCLion") {
            additionalJvmProperties.put("slang.playground.project", playground.map { it.asFile.invariantSeparatorsPath })
            additionalJvmProperties.put("slang.playground.sources",
                layout.projectDirectory.dir("dev/playground/renderdoc").asFile.invariantSeparatorsPath)
        }
        configureLaunch()
    }

    tasks.register<ShowPlaygroundLog>(logTaskName) {
        group = "IntelliJ platform"
        description = "Show recent Slang plugin entries from the ${ide.displayName} playground without starting it."
        logDirectory.set(sandbox.map { it.dir("log_$taskName") })
    }

    syncAppearance.configure {
        dependsOn(stageSandbox)
        sandboxConfigDirectory.set(stageSandbox.flatMap { it.sandboxConfigDirectory })
    }
}

val playgroundCapture = layout.buildDirectory.file("renderdoc/extended.rdc").let { capture ->
    providers.provider { capture.get().takeIf { it.asFile.isFile } }
}

registerPluginPlayground("runPlugin", PlaygroundIde.IDEA, prepareProject = {
    exampleCapture.set(playgroundCapture)
})

registerPluginPlayground("runPluginCLion", PlaygroundIde.CLION, prepareProject = {
    exampleCapture.set(playgroundCapture)
    cppTemplateDirectory.set(layout.projectDirectory.dir("dev/playground-clion"))
    reflectionHelperFile.set(layout.projectDirectory.file("src/main/resources/reflection/jb-slanglsp-reflection-meta.hpp"))
})

registerPluginPlayground(
    "previewUi", PlaygroundIde.CLION, suffix = "UiPreviewCLion",
    prepareProject = {
        templateDirectory.set(layout.projectDirectory.dir("dev/ui-preview"))
        connectNativeTools.set(false)
    },
    configureLaunch = {
        additionalJvmProperties.put("slang.playground.previewUi", "true")
    },
)

if (windowsHost) {
    registerPluginPlayground(
        "runPluginRider", PlaygroundIde.RIDER,
        prepareProject = {
            templateDirectory.set(layout.projectDirectory.dir("dev/playground-msbuild"))
            reflectionSourcesDirectory.set(layout.projectDirectory.dir("dev/playground-clion/reflection"))
        },
        configureLaunch = {
            projectFile.set("Reflection.sln")
        },
    )
}

val testSources = sourceSets.named("test")

tasks.register<Exec>("releaseNewVersion") {
    group = "publishing"
    description = "Check main, record Vulkan replay and request a GitHub release for approval."
    environment("JAVA_HOME", System.getProperty("java.home"))
    commandLine("python3", "-B", "dev/release.py", "--launch")
    if (providers.gradleProperty("marketplace").orNull.toBoolean()) {
        args("--marketplace")
    }
}

fun Test.configureSuite() {
    inputs.property("verifyShaderOutputs", providers.environmentVariable("SLANG_VERIFY_OUTPUT_TOOLS").orElse("0"))
    inputs.property("nativeBuildTests", providers.environmentVariable("SLANG_NATIVE_BUILD_TESTS").orElse("0"))
    providers.environmentVariable("SLANG_TARGET_REPLAY").orNull?.let { directory ->
        inputs.dir(directory).withPropertyName("recordedTargetFixtures").withPathSensitivity(PathSensitivity.RELATIVE)
    }
    val backgroundFailures = BackgroundFailures()
    doFirst { (this as Test).addTestOutputListener(backgroundFailures) }
    doLast { backgroundFailures.verify() }
    useJUnitPlatform {
        excludeEngines("junit-vintage")
    }
    inputs.dir("src/main/kotlin/slanglsp").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/main/resources/messages").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("dev/playground/renderdoc").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("dev/renderdoc/main.cpp").withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

fun Test.configureIdeSuite() {
    configureSuite()
    systemProperty("junit.jupiter.testclass.order.default", $$"org.junit.jupiter.api.ClassOrderer$ClassName")
    val loggingConfig = layout.projectDirectory.file("src/test/resources/test-log.properties")
    systemProperty("idea.log.config.properties.file", loggingConfig.asFile.absolutePath)
    inputs.file(loggingConfig).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/main/resources/renderdoc").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("captureDirectories", providers.environmentVariable("SLANG_RENDERDOC_CAPTURE_DIRS").orElse(""))
}

val fastTest = tasks.register<Test>("fastTest") {
    group = "verification"
    description = "Run fast tests without starting an IDE sandbox."
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath + testSources.get().compileClasspath
    configureSuite()
    useJUnitPlatform { includeTags("fast") }
}

tasks.register("fastCheck") {
    group = "verification"
    description = "Check the fast validation suite."
    dependsOn(fastTest)
}

val replayPreflight = tasks.register<Exec>("replayPreflight") {
    description = "Check the RenderDoc replay tools and capture fixtures."
    commandLine(if (windowsHost) "python" else "python3", "dev/renderdoc/validate.py")
    inputs.dir("dev/renderdoc").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/main/resources/renderdoc").withPathSensitivity(PathSensitivity.RELATIVE)
}

val gpuValidationSuites = listOf(
    "gpuScaleTest", "gpuStressTest", "gpuFaultTest", "gpuSoakTest", "gpuIdePerformanceTest", "gpuEngineTest",
)

fun registerGpuSuite(suite: String, tags: String) {
    intellijPlatformTesting.testIde.register(suite) {
        prepareSandboxTask { sandboxSuffix.set("_$suite") }
        task.configure {
            group = "verification"
            testClassesDirs = testSources.get().output.classesDirs
            // Retain the IDE loader and sandbox plugin jars supplied by TestIdeTask.
            classpath += testSources.get().runtimeClasspath - sourceSets.main.get().runtimeClasspath
            classpath += testSources.get().compileClasspath - sourceSets.main.get().compileClasspath - sourceSets.main.get().output
            configureIdeSuite()
            useJUnitPlatform { includeTags(tags) }
            if (suite == "validationBenchmark") {
                dependsOn(installTestDependencies)
                systemProperty("slang.test.executable", testSlangd.asFile.absolutePath)
            }
            if (suite == "gpuTest") return@configure

            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("Live replay and timings must be fresh") { true }
            if (suite in gpuValidationSuites) {
                maxHeapSize = providers.gradleProperty("gpuValidationHeap").getOrElse("3g")
                maxParallelForks = 1
                // Track the worker inputs explicitly so configuration reuse cannot replay a previous run's files.
                for (key in listOf(
                    "SLANG_GPU_VALIDATION_RUN", "SLANG_GPU_TIER", "SLANG_GPU_SOAK_SECONDS",
                    "SLANG_GPU_ENGINE_CAPTURES", "SLANG_PREVIEW_COMPILER",
                )) {
                    providers.environmentVariable(key).orNull?.let { environment(key, it) }
                }
                if (suite == "gpuIdePerformanceTest" || suite == "gpuSoakTest") {
                    for ((key, path) in mapOf(
                        "SLANG_RENDERDOC_CAPTURE" to "build/renderdoc/frame.rdc",
                        "SLANG_RENDERDOC_EXTENDED" to "build/renderdoc/extended.rdc",
                        "SLANG_RENDERDOC_FIXTURE" to "dev/playground/renderdoc",
                    )) {
                        environment(key, providers.environmentVariable(key).getOrElse(layout.projectDirectory.file(path).asFile.absolutePath))
                    }
                }
                if (providers.gradleProperty("gpuJfr").orNull.toBoolean()) {
                    val recording = layout.buildDirectory.file("gpu-validation/$suite.jfr").get().asFile
                    doFirst { recording.parentFile.mkdirs() }
                    jvmArgs("-XX:StartFlightRecording=filename=$recording,settings=profile,maxsize=256m,dumponexit=true")
                }
                return@configure
            }
            for (variable in listOf(
                "SLANG_GPU_SOURCE", "SLANG_RENDERDOC_CAPTURE", "SLANG_RENDERDOC_FIXTURE",
                "SLANG_RENDERDOC_EXTENDED", "SLANG_RENDERDOC_WINDOWS_FRAMES", "SLANG_RENDERDOC_VKCUBE",
            )) {
                val value = providers.environmentVariable(variable)
                inputs.property(variable, value.orElse(""))
                if (!value.orNull.isNullOrBlank()) {
                    inputs.files(value).withPathSensitivity(PathSensitivity.RELATIVE)
                }
            }
            if (suite == "renderDocTest" || suite == "windowsReplayTest") {
                if (suite == "renderDocTest") dependsOn(replayPreflight)
                else {
                    val nativeWindows = windowsHost
                    val frames = providers.environmentVariable("SLANG_RENDERDOC_WINDOWS_FRAMES")
                    doFirst {
                        check(nativeWindows) { "windowsReplayTest requires Windows." }
                        check(!frames.orNull.isNullOrBlank()) {
                            "Set SLANG_RENDERDOC_WINDOWS_FRAMES to a directory containing Vulkan.rdc, D3D11.rdc and D3D12.rdc."
                        }
                    }
                }
                val results = reports.junitXml.outputLocation
                doLast {
                    val reader = DocumentBuilderFactory.newDefaultInstance().apply {
                        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    }.newDocumentBuilder()
                    val passed = mutableSetOf<String>()
                    for (file in results.get().asFile.listFiles().orEmpty()) {
                        if (file.extension != "xml") continue
                        val cases = reader.parse(file).getElementsByTagName("testcase")
                        for (i in 0 until cases.length) {
                            val case = cases.item(i) as org.w3c.dom.Element
                            if (case.getElementsByTagName("skipped").length == 0 &&
                                case.getElementsByTagName("failure").length == 0 &&
                                case.getElementsByTagName("error").length == 0
                            ) passed.add(case.getAttribute("name").substringBefore('('))
                        }
                    }
                    val required = if (suite == "windowsReplayTest") listOf("nativeWindowsFrames")
                        else listOf("readsStandalonePlaygroundCapture", "outputKeepsDirectAndCopiedReadsAtTheSameDeclaration")
                    for (method in required) {
                        check(method in passed) { "Required replay case did not pass: $method" }
                    }
                }
            } else {
                environment("SLANG_GPU_BENCH", "1")
                environment("SLANG_GPU_SCALE", "1")
                maxHeapSize = "3g"
            }
        }
    }
}

registerGpuSuite("gpuTest", "gpu & (fast | platform)")
registerGpuSuite("renderDocTest", "renderdoc & !windowsReplay")
registerGpuSuite("windowsReplayTest", "windowsReplay")
registerGpuSuite("benchmarkGpu", "benchmark & gpu")
registerGpuSuite("validationBenchmark", "validationBenchmark")
gpuValidationSuites.forEach { registerGpuSuite(it, it) }

tasks {
    withType<JavaCompile> {
        options.release.set(25)
        options.compilerArgs.add("-Xlint:deprecation")
    }

    test {
        dependsOn(installTestDependencies)
        configureIdeSuite()
        if (providers.environmentVariable("SLANG_VERIFY_OUTPUT_TOOLS").orNull == "1") {
            // Validator discovery and transitive SDK dependencies can change between runs.
            outputs.upToDateWhen { false }
            // Light projects use java.io.tmpdir as their base. Keep the fixture isolated
            // from managed toolchains, which may also live under the system temp directory.
            systemProperty("java.io.tmpdir", temporaryDir.absolutePath)
        }
        useJUnitPlatform {
            excludeTags("renderdoc", "benchmark", "gpuValidation")
        }
        if (mcpSmokeTest) {
            filter {
                mcpSmokeTests.forEach { includeTestsMatching("slanglsp.mcp.$it") }
            }
        }
        systemProperty("slang.test.mcp", mcpSmokeTest)
        systemProperty("slang.test.executable", testSlangd.asFile.absolutePath)
        systemProperty("slang.test.clangFormat", testClangFormat.asFile.absolutePath)
        systemProperty("slang.test.vcpkgRoot", vcpkgRoot)
        systemProperty("slang.test.manifest", layout.projectDirectory.file("vcpkg.json").asFile.absolutePath)
        inputs.file(layout.projectDirectory.file("vcpkg.json")).withPropertyName("vcpkgManifest")
        inputs.file(testSlangd).withPropertyName("nativeSlangd")
        inputs.file(testClangFormat).withPropertyName("nativeClangFormat")
        inputs.file("dev/playground/implementing/same_file.slang").withPropertyName("sameFileNavigationFixture")
        inputs.files("dev/playground/main.slang", "dev/playground/lighting.slang", "dev/playground/lighting-options.slangh")
            .withPropertyName("shaderImpactFixtures")
        inputs.dir(layout.projectDirectory.dir("dev/playground-clion")).withPropertyName("clionPlayground")
        inputs.property("slangReflectionContractTests", providers.environmentVariable("SLANG_REFLECTION_CONTRACT_TESTS").orElse("0"))
        inputs.dir(layout.projectDirectory.dir("dev/playground-msbuild")).withPropertyName("msbuildReflectionFixture")
        inputs.property("slangMsbuildFixtureTests", providers.environmentVariable("SLANG_MSBUILD_FIXTURE_TESTS").orElse("0"))
        inputs.property("slangReflectionBenchmark", providers.environmentVariable("SLANG_REFLECTION_BENCHMARK").orElse("0"))
        for (variable in listOf("SLANG_PACKING_BENCH", "SLANG_PACKING_EXHAUSTIVE")) {
            inputs.property(variable, providers.environmentVariable(variable).orElse(""))
        }
    }

    check {
        dependsOn(test, verifyPluginProjectConfiguration, verifyPluginStructure)
    }

    register("releaseCheck") {
        group = "verification"
        description = "Run checks, build the plugin and verify IDE compatibility."
        dependsOn(check, buildPlugin, verifyPlugin)
    }
}

intellijPlatform {
    // The plugin has no UI Designer forms and does not need Ant-based bytecode instrumentation.
    instrumentCode = false

    pluginConfiguration {
        val bundle = layout.projectDirectory.file("src/main/resources/messages/SlangBundle.properties")
        description.set(
            providers.fileContents(bundle).asText.map { text ->
                val properties = Properties().apply { load(text.reader()) }
                checkNotNull(properties.getProperty("plugin.slanglsp_r.description")) {
                    "Missing plugin description in SlangBundle.properties"
                }
            })
        ideaVersion {
            sinceBuild = minimumIdeaBuild
            // Allow future IDE builds; verification still checks actual API compatibility.
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        failureLevel =
            listOf(
                VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
                VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
                VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
                VerifyPluginTask.FailureLevel.NON_EXTENDABLE_API_USAGES,
                VerifyPluginTask.FailureLevel.DEPRECATED_API_USAGES,
                VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
                VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
            )
        ides {
            val verificationIdePath = providers.gradleProperty("verificationIdePath").orNull
            if (verificationIdePath == null) {
                current()
            } else {
                local(file(verificationIdePath))
            }
        }
    }
}
