package slanglsp.discovery

import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.useDirectoryEntries
import slanglsp.discovery.buildsystems.BuildSystemDiscovery

/** Bounded, read-only discovery. Never invokes vcpkg or descends into installed packages. */
internal class VcpkgDiscovery(
    private val executableName: String,
    os: String,
    arch: String,
) {
    private val hostTriplet = "${hostCpu(arch)}-${hostSystem(os)}"
    private val vcpkgExecutable = if (executableName.endsWith(".exe")) "vcpkg.exe" else "vcpkg"

    fun find(projectRoot: Path, environment: Map<String, String> = emptyMap()): String? =
        newAttempt(projectRoot, environment).findExecutable()

    fun newAttempt(projectRoot: Path, environment: Map<String, String>): Attempt =
        Attempt(DiscoveryContext(projectRoot, environment))

    /** Shares bounded metadata reads between executable and manifest discovery in a single attempt. */
    inner class Attempt(private val context: DiscoveryContext) {
        private var buildInstallations: Map<Path, String?>? = null
        private var fallbackDiscovered = false

        fun findExecutable(): String? {
            // Prefer the project's conventional installations before reading build metadata.
            val configuredHost = context.environment["VCPKG_HOST_TRIPLET"]
            val conventional = conventionalInstallations.firstNotNullOfOrNull { directory ->
                findInstalledTool(context.root.resolve(directory), configuredHost)
            }
            if (conventional != null) {
                return conventional.toString()
            }

            // Environment metadata can fill in a host for an earlier installation with no host.
            // In that case, keep the full discovery order before choosing an executable.
            val environmentCanSupplyHost = configuredHost != null && configuredHost != hostTriplet &&
                validTriplet.matches(configuredHost) &&
                ("VCPKG_INSTALLED_DIR" in context.environment || "_VCPKG_INSTALLED_DIR" in context.environment)
            val checked = if (environmentCanSupplyHost) emptyMap() else discoverBuildInstallations()
            checked.entries.firstNotNullOfOrNull { (root, host) ->
                findInstalledTool(root, host)
            }?.let { return it.toString() }

            discoverFallback()
            return context.installations.entries.firstNotNullOfOrNull { (root, host) ->
                if (root in checked && checked[root] == host) null else findInstalledTool(root, host)
            }?.toString()
        }

        fun importManifest(source: Path?): Path? {
            val root = context.root
            val sourceDirectory = source?.toAbsolutePath()?.normalize()?.parent?.takeIf { it.startsWith(root) }
            generateSequence(sourceDirectory) { it.parent?.takeIf { parent -> parent.startsWith(root) } }
                .map { it.resolve("vcpkg.json") }
                .firstOrNull { it.isRegularFile() }
                ?.let { return it }

            val rootManifest = root.resolve("vcpkg.json")
            if (rootManifest.isRegularFile()) {
                return rootManifest
            }

            discoverFallback()
            context.manifestDirectories.asSequence().filter { it.startsWith(root) }
                .map { it.resolve("vcpkg.json") }.firstOrNull { it.isRegularFile() }?.let { return it }

            val vcpkgDetected = root.resolve("vcpkg-configuration.json").isRegularFile() ||
                conventionalInstallations.any { root.resolve(it).isDirectory() } ||
                context.installations.keys.any { it.isDirectory() } ||
                context.vcpkgRoots.any {
                    it.resolve(".vcpkg-root").isRegularFile() || ExecutableLocator.isExecutable(it.resolve(vcpkgExecutable))
                }
            return rootManifest.takeIf { vcpkgDetected }
        }

        private fun discoverBuildInstallations(): Map<Path, String?> {
            buildInstallations?.let { return it }
            BuildSystemDiscovery.discover(context)
            return context.installations.toMap().also { buildInstallations = it }
        }

        private fun discoverFallback() {
            if (!fallbackDiscovered) {
                discoverBuildInstallations()
                findFallbackInstallations(context)
                fallbackDiscovered = true
            }
        }
    }

    private fun findFallbackInstallations(context: DiscoveryContext) {
        findSubmodules(context)
        context.variables(context.root, context.environment)
        findOnPath(context)

        val localAppData = context.resolve(context.root, context.environment["LOCALAPPDATA"]) ?: return
        val root = context.read(localAppData.resolve("vcpkg/vcpkg.path.txt")).trim { it <= ' ' }
        context.vcpkgRoot(context.root, root)
    }

    private fun findSubmodules(context: DiscoveryContext) {
        // Explicit submodules and environment are fallbacks after build-system metadata.
        for (match in submodulePath.findAll(context.read(context.root.resolve(".gitmodules")))) {
            val (submodule) = match.destructured
            val path = context.resolve(context.root, submodule) ?: continue

            if (path.resolve(".vcpkg-root").isRegularFile()) {
                context.vcpkgRoot(context.root, path.toString())
            }
        }
    }

    private fun findOnPath(context: DiscoveryContext) {
        val path = context.environment["PATH"] ?: return
        for (entry in path.splitToSequence(File.pathSeparatorChar).take(128)) {
            val directory = context.resolve(context.root, entry) ?: continue
            val executable = directory.resolve(vcpkgExecutable)

            if (ExecutableLocator.isExecutable(executable)) {
                realParent(executable)?.let { context.vcpkgRoot(context.root, it.toString()) }
            }
        }
    }

    private fun findInstalledTool(installed: Path, configuredHost: String?): Path? {
        // Host tools must not come from the target triplet when cross-compiling.
        val triplets = sequence {
            configuredHost?.takeIf(validTriplet::matches)?.let { yield(it) }
            yield(hostTriplet)
            yieldAll(hostVariants(installed))
        }.distinct()

        return triplets.firstNotNullOfOrNull { triplet ->
            ports.firstNotNullOfOrNull { port ->
                installed
                    .resolve(triplet)
                    .resolve("tools")
                    .resolve(port)
                    .resolve(executableName)
                    .takeIf(ExecutableLocator::isExecutable)
                    ?.absolute()
            }
        }
    }

    private fun hostVariants(installed: Path): List<String> {
        return try {
            installed.useDirectoryEntries { children ->
                children
                    .take(256)
                    .map { it.name }
                    .filter { it.startsWith("$hostTriplet-") }
                    .sorted()
                    .toList()
            }
        } catch (_: IOException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    private companion object {
        val conventionalInstallations = listOf("vcpkg_installed", "vcpkg/installed", "extern/vcpkg/installed")

        // shader-slang is the official port; slang supports existing overlay ports.
        val ports = listOf("shader-slang", "slang")
        val validTriplet = Regex("[A-Za-z0-9_-]+")
        val submodulePath = Regex("""(?m)^\s*path\s*=\s*(.+?)\s*$""")

        fun hostCpu(arch: String): String {
            return when (val cpu = arch.lowercase()) {
                "amd64",
                "x86_64" -> "x64"
                "aarch64",
                "arm64" -> "arm64"
                "x86",
                "i386",
                "i686" -> "x86"
                else -> cpu
            }
        }

        fun hostSystem(os: String): String {
            val system = os.lowercase()

            return when {
                "win" in system && "darwin" !in system -> "windows"
                "mac" in system || "darwin" in system -> "osx"
                else -> "linux"
            }
        }
    }
}
