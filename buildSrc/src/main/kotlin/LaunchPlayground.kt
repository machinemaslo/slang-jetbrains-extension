import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.Path
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction

/** Starts the installed native launcher after sandbox preparation, without a Gradle-owned IDE process. */
@Suppress("unused") // Registered in the root build.gradle.kts.
abstract class LaunchPlayground : DefaultTask() {
    @get:Internal abstract val installation: DirectoryProperty
    @get:Internal abstract val playgroundDirectory: DirectoryProperty
    @get:Internal abstract val configDirectory: DirectoryProperty
    @get:Internal abstract val pluginsDirectory: DirectoryProperty
    @get:Internal abstract val systemDirectory: DirectoryProperty
    @get:Internal abstract val logDirectory: DirectoryProperty
    @get:Internal abstract val vcpkgSlangd: RegularFileProperty

    @get:Input abstract val ideName: Property<String>
    @get:Input abstract val configureCMake: Property<Boolean>
    @get:Input @get:Optional abstract val projectFile: Property<String>
    @get:Input @get:Optional abstract val fileToOpen: Property<String>
    @get:Input abstract val additionalJvmProperties: MapProperty<String, String>
    @get:Input abstract val vmOptionsVariable: Property<String>
    @get:Input abstract val hostOs: Property<String>
    @get:Input abstract val hostArchitecture: Property<String>
    @get:Input abstract val logTask: Property<String>

    @TaskAction
    fun launch() {
        val home = installation.get().asFile.toPath()
        val launcher = nativeIdeLauncher(home, hostOs.get(), hostArchitecture.get())
        val config = configDirectory.get().asFile.toPath()
        val plugins = pluginsDirectory.get().asFile.toPath()
        val system = systemDirectory.get().asFile.toPath()
        val logs = logDirectory.get().asFile.toPath()
        val playground = playgroundDirectory.get().asFile.toPath()
        val project = projectFile.orNull?.let(playground::resolve) ?: playground
        if (configureCMake.get()) {
            CMakePlaygroundState.configureSandbox(
                config, useSharedRunConfigurations = Files.isDirectory(playground.resolve(".idea/runConfigurations")),
            )
            CMakePlaygroundState.invalidateStaleModel(playground, system)
        }
        val vmOptions = config.resolve("slang-playground.vmoptions")
        val arguments = linkedMapOf(
            "idea.config.path" to config.toString(),
            "idea.plugins.path" to plugins.toString(),
            "idea.system.path" to system.toString(),
            "idea.log.path" to logs.toString(),
            "slang.playground.shutdown.enabled" to "true",
            "platform.make.plugin.update.source.visible.in.ui" to "false",
        )
        val extraProperties = additionalJvmProperties.get()
        check(extraProperties.keys.none(arguments::containsKey)) { "Additional JVM properties must not override playground defaults" }
        arguments.putAll(extraProperties)
        check(arguments.values.none { '\r' in it || '\n' in it }) { "Playground paths must not contain newlines" }
        Files.write(vmOptions, arguments.map { (key, value) -> "-D$key=$value" })

        val console = logs.resolve("launcher.log")
        val command = listOf(launcher.toString(), project.toString()) +
            listOfNotNull(fileToOpen.orNull?.let { playground.resolve(it).toString() })
        ProcessBuilder(command)
            .directory(playground.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(console.toFile()))
            .also {
                val environment = it.environment()
                environment[vmOptionsVariable.get()] = vmOptions.toString()
                vcpkgSlangd.orNull?.asFile?.toPath()?.takeIf(Files::isExecutable)?.let { executable ->
                    // The executable is under <install root>/<triplet>/tools/shader-slang.
                    environment["VCPKG_INSTALLED_DIR"] = executable.parent.parent.parent.parent.toString()
                }
            }
            .start()
            .outputStream.close()
        logger.lifecycle("Launched the {} playground. Slang log task: {}. Full IDE logs: {}", ideName.get(), logTask.get(), logs)
    }
}

internal fun nativeIdeLauncher(home: Path, os: String, architecture: String): Path {
    val productOs = when (os) {
        "osx" -> "macOS"
        else -> os
    }
    val metadata = ideProductInfoPath(home)
    val product = JsonSlurper().parse(metadata.toFile()) as? Map<*, *>
    val launches = product?.get("launch") as? List<*>
    val entry = launches.orEmpty().filterIsInstance<Map<*, *>>().singleOrNull {
        (it["os"] as? String).equals(productOs, ignoreCase = true) &&
            (it["arch"] as? String)?.let(::normalizeIdeArchitecture) == normalizeIdeArchitecture(architecture)
    }
    val relative = entry?.get("launcherPath") as? String
        ?: throw GradleException("No Toolbox IDE launcher for $productOs/$architecture in $metadata")
    val launcher = metadata.parent.resolve(relative).normalize()
    if (!launcher.startsWith(home) || !Files.isRegularFile(launcher) || !Files.isExecutable(launcher)) {
        throw GradleException("Toolbox IDE launcher is missing or not executable: $launcher")
    }
    return launcher
}

private fun normalizeIdeArchitecture(architecture: String): String = when (architecture.lowercase()) {
    "x64", "x86_64", "amd64" -> "x64"
    "arm64", "aarch64" -> "arm64"
    else -> architecture
}
