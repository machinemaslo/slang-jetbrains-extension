import java.util.Properties
import org.jetbrains.intellij.platform.gradle.tasks.BuildPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.PatchPluginXmlTask
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

version = "0.0.24"

group = "slang"

plugins {
    id("java")
    idea
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

val minimumIdeaVersion = "2026.2.5"
val minimumIdeaBuild = "262.12573.28"
val coreOnly = providers.gradleProperty("coreOnly").map(String::toBoolean).getOrElse(false)
val toolboxInventory = ToolboxInstallations.inventory(providers, layout)

idea {
    module {
        excludeDirs.add(file("vcpkg_installed"))
    }
}

repositories {
    maven("https://cache-redirector.jetbrains.com/intellij-dependencies")
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
        jetbrainsRuntime()
    }
}

dependencies {
    if (!coreOnly) {
        runtimeOnly(project(":mcp-skills"))
    }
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
        task {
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

registerPluginPlayground("runPlugin", PlaygroundIde.IDEA)

registerPluginPlayground("runPluginCLion", PlaygroundIde.CLION, prepareProject = {
    cppTemplateDirectory.set(layout.projectDirectory.dir("dev/playground-clion"))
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

tasks.named<PatchPluginXmlTask>("patchPluginXml") {
    inputs.property("coreOnly", coreOnly)
    if (coreOnly) {
        doLast {
            val descriptor = outputFile.get().asFile
            val xml = descriptor.readText()
            val skillsModule = Regex("""<content>\s*<module name="slanglsp\.mcp\.skills" loading="optional"\s*/>\s*</content>""")
            check(skillsModule.containsMatchIn(xml)) { "Could not remove the optional skill module from plugin.xml" }
            descriptor.writeText(xml.replace(skillsModule, ""))
        }
    }
}

if (coreOnly) {
    tasks.named<BuildPluginTask>("buildPlugin") {
        archiveClassifier.set("core-only")
    }
}

tasks {
    withType<JavaCompile> {
        options.release.set(25)
        options.compilerArgs.add("-Xlint:deprecation")
    }

    test {
        dependsOn(installTestDependencies)
        useJUnitPlatform {
            excludeEngines("junit-vintage")
        }
        if (mcpSmokeTest) {
            filter {
                mcpSmokeTests.forEach { includeTestsMatching("slanglsp.mcp.$it") }
            }
        }
        systemProperty("junit.jupiter.testclass.order.default", $$"org.junit.jupiter.api.ClassOrderer$ClassName")
        systemProperty("slang.test.mcp", mcpSmokeTest)
        systemProperty(
            "idea.log.config.properties.file",
            layout.projectDirectory.file("src/test/resources/test-log.properties").asFile.absolutePath)
        inputs.file("src/test/resources/test-log.properties").withPropertyName("testLoggingConfig")
        systemProperty("slang.test.executable", testSlangd.asFile.absolutePath)
        systemProperty("slang.test.clangFormat", testClangFormat.asFile.absolutePath)
        systemProperty("slang.test.vcpkgRoot", vcpkgRoot)
        systemProperty("slang.test.manifest", layout.projectDirectory.file("vcpkg.json").asFile.absolutePath)
        inputs.file(layout.projectDirectory.file("vcpkg.json")).withPropertyName("vcpkgManifest")
        inputs.file(testSlangd).withPropertyName("nativeSlangd")
        inputs.file(testClangFormat).withPropertyName("nativeClangFormat")
        inputs.dir(layout.projectDirectory.dir("dev/playground-clion")).withPropertyName("clionPlayground")
        inputs.property("slangReflectionContractTests", providers.environmentVariable("SLANG_REFLECTION_CONTRACT_TESTS").orElse("0"))
        inputs.dir(layout.projectDirectory.dir("dev/playground-msbuild")).withPropertyName("msbuildReflectionFixture")
        inputs.property("slangMsbuildFixtureTests", providers.environmentVariable("SLANG_MSBUILD_FIXTURE_TESTS").orElse("0"))
        inputs.property("slangReflectionBenchmark", providers.environmentVariable("SLANG_REFLECTION_BENCHMARK").orElse("0"))
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }

    check {
        dependsOn(verifyPlugin)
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
            when {
                verificationIdePath != null -> local(file(verificationIdePath))
                coreOnly -> current()
                else -> local(toolboxInventory.map { ToolboxInstallations.find(it, "CLion", listOf("CL")) })
            }
        }
    }
}
