package slanglsp.discovery

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.EnvironmentUtil
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.Path
import slanglsp.discovery.ExecutableFinder.inDirectory
import slanglsp.discovery.managed.managedSlang
import slanglsp.settings.ExternalSlangSettings
import slanglsp.settings.project.SourceAnalysisSettings

object ExecutableLocator {
    // BUNDLED is the saved ID for the now-managed distribution.
    enum class Source { VCPKG, CONFIGURED, PATH, BUNDLED }

    internal data class Executable(val path: String, val source: Source)

    internal val slangdName: String
        get() = ExecutableFinder.filename("slangd")

    internal fun findSlangd(project: Project, settings: SourceAnalysisSettings): String? =
        locateSlangd(project, settings)?.path

    internal fun locateSlangd(
        project: Project,
        settings: SourceAnalysisSettings,
        findVcpkg: () -> String? = { project.service<VcpkgDiscoveryService>().findExecutable() },
    ): Executable? =
        locate(
            order = settings.serverSourceOrder,
            explicitDirectory = settings.explicitSlangdLocation,
            vcpkg = {
                if (settings.useLocalVcpkgSlangd) findVcpkg() else null
            },
            path = EnvironmentUtil.getValue("PATH"),
            executableName = slangdName,
            projectBasePath = project.basePath,
            defaultDirectory = ExternalSlangSettings.getInstance().directory,
            managed = { managedSlang()?.installed()?.toString() },
        )

    internal fun locate(
        order: List<Source>,
        explicitDirectory: String?,
        vcpkg: () -> String?,
        path: String?,
        executableName: String,
        projectBasePath: String? = null,
        defaultDirectory: String? = null,
        managed: () -> String? = { null },
    ): Executable? =
        order.firstNotNullOfOrNull { source ->
            val candidate = when (source) {
                Source.CONFIGURED -> {
                    val directory = explicitDirectory?.takeUnless(String::isBlankPath)?.let {
                        resolveAgainstProject(it, projectBasePath)
                    }
                    val candidate = inDirectory(ExecutableFinder.path(directory), executableName)
                        ?: inDirectory(ExecutableFinder.path(defaultDirectory), executableName)
                    candidate?.toString()
                }
                Source.VCPKG -> vcpkg()
                Source.PATH -> onPath(path, executableName)?.toString()
                Source.BUNDLED -> managed()
            }
            candidate?.let { Executable(it, source) }
        }

    private fun onPath(path: String?, executableName: String): Path? {
        val entries = ExecutableFinder.directories(path, absoluteOnly = false)
        val direct = ExecutableFinder.find(entries, executableName)

        if (direct != null) {
            return direct
        }

        // A PATH entry can expose only the compiler symlink from a full SDK.
        val compilerName = if (executableName.endsWith(".exe")) "slangc.exe" else "slangc"
        return entries.firstNotNullOfOrNull { entry ->
            val compiler = inDirectory(entry, compilerName) ?: return@firstNotNullOfOrNull null
            inDirectory(realParent(compiler), executableName)
        }
    }

    private fun resolveAgainstProject(directory: String, projectBasePath: String?): String {
        if (projectBasePath == null) {
            return directory
        }

        return try {
            Path(projectBasePath).resolve(directory).normalize().toString()
        } catch (_: InvalidPathException) {
            directory
        }
    }

    fun isExecutable(executable: Path): Boolean = ExecutableFinder.isExecutable(executable)
}

private fun String.isBlankPath() = all(Character::isWhitespace)

/** Broken or inaccessible links must not block later discovery candidates. */
internal fun realParent(executable: Path): Path? {
    return try {
        executable.toRealPath().parent
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
