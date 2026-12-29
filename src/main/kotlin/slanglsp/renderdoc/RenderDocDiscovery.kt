package slanglsp.renderdoc

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Win32Exception
import com.sun.jna.platform.win32.WinReg
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.discovery.ExecutableFinder
import slanglsp.discovery.ExecutableFinder.absolutePath

/** Machine settings only. Never resolve a replay executable relative to a shader project. */
internal data class RenderDocSettings(
    val installation: String? = EnvironmentUtil.getValue("SLANG_RENDERDOC_HOME"),
    val python: String? = EnvironmentUtil.getValue("SLANG_RENDERDOC_PYTHON"),
    val modules: String? = EnvironmentUtil.getValue("SLANG_RENDERDOC_MODULES"),
    val searchPath: String = EnvironmentUtil.getValue("PATH").orEmpty(),
    val retain: Boolean = true,
)

internal data class RenderDocInstallation(
    val host: ReplayHost,
    val version: String,
    val qrenderdoc: Path?,
    val renderdoccmd: Path?,
    val compiledApis: Set<String>,
    val localApis: Set<String>,
    val localGpus: List<String>,
    val images: Boolean,
    val vulkanDriver: String = "",
)

private val cliVersion = Regex("""(?im)^renderdoccmd\b[^\r\n]*?\bv(\d+\.\d+(?:\.\d+)?)""")
private val apiList = Regex("""(?im)^APIs supported at compile-time:\s*([^\r\n]+)""")

internal fun discoverRenderDoc(settings: RenderDocSettings): RenderDocInstallation {
    val path = ExecutableFinder.directories(settings.searchPath, absoluteOnly = true)
    val configured = settings.installation?.takeIf { it.isNotBlank() }
    val directories = if (configured != null) {
        val location = absolutePath(configured) ?: throw RenderDocException(Failure.UNAVAILABLE, configured)
        if (!Files.exists(location)) throw RenderDocException(Failure.UNAVAILABLE, configured)
        val directory = if (Files.isRegularFile(location)) location.parent else location
        listOf(directory, directory.resolve("bin"))
    } else {
        path + standardLocations()
    }
    val gui = ExecutableFinder.find(directories, ExecutableFinder.filename("qrenderdoc"))
    val cli = ExecutableFinder.find(listOfNotNull(gui?.parent) + directories, ExecutableFinder.filename("renderdoccmd"))
    val command = try {
        cli?.let(RenderDocWorker::commandVersion).orEmpty()
    } catch (_: IOException) {
        ""
    }
    val version = cliVersion.find(command)?.groupValues?.get(1)
    val compiled = apiList.find(command)?.groupValues?.get(1)?.trimEnd('.')?.split(',')
        ?.map { it.trim() }?.toSet().orEmpty()
    val python = if (!settings.python.isNullOrBlank()) {
        absolutePath(settings.python)?.takeIf(ExecutableFinder::isExecutable)
    } else if (SystemInfo.isWindows) {
        val interpreters = path.filterNot { it.fileName.toString().equals("WindowsApps", true) }
        ExecutableFinder.find(interpreters, "python.exe")
    } else {
        ExecutableFinder.find(path, "python3")
    }
    val modules = settings.modules?.let(::absolutePath) ?: listOfNotNull(gui?.parent, cli?.parent)
        .map { it.resolve("pymodules") }.firstOrNull(Files::isDirectory)
    val hosts = listOfNotNull(
        python?.takeIf { configured == null || modules != null || settings.python != null }
            ?.let { ReplayHost(it, standalone = true, modules) },
        gui?.let { ReplayHost(it, standalone = false) },
    )
    var failure: IOException? = null
    for (host in hosts) {
        try {
            val probe = RenderDocWorker.request(host, RenderDocOperation.Probe)
            val matchesCli = version == probe.version
            if (host.standalone && version != null && !matchesCli && gui != null) continue
            return RenderDocInstallation(
                host, probe.version, gui, cli.takeIf { matchesCli },
                if (matchesCli) compiled else emptySet(), probe.apis, probe.gpus, probe.images,
                if (settings.retain) probe.vulkanDriver else "",
            )
        } catch (error: IOException) {
            failure = error
        }
    }
    if (gui == null && cli == null && settings.python == null && failure is RenderDocException &&
        failure.reason == Failure.BINDINGS
    ) throw RenderDocException(Failure.UNAVAILABLE, cause = failure)
    throw failure ?: RenderDocException(Failure.UNAVAILABLE)
}

private fun standardLocations(): List<Path> = buildList {
    if (SystemInfo.isWindows) {
        // The RenderDoc MSI registers the full GUI executable as the capture file icon.
        try {
            val key = """Software\Classes\RenderDoc.RDCCapture.1\DefaultIcon"""
            val icon = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, key, "")
            absolutePath(icon)?.parent?.let(::add)
        } catch (_: Win32Exception) {
            // Portable installs need not register a shell association.
        }
        for (variable in listOf("ProgramFiles", "ProgramFiles(x86)")) {
            EnvironmentUtil.getValue(variable)?.let(::absolutePath)?.resolve("RenderDoc")?.let(::add)
        }
    } else if (SystemInfo.isLinux) {
        add(Path.of("/usr/local/bin"))
        add(Path.of("/usr/bin"))
        add(Path.of("/opt/renderdoc/bin"))
        add(Path.of("/opt/renderdoc"))
    }
}
