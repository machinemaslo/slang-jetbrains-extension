package slanglsp.discovery.buildsystems

import java.nio.file.Path
import kotlin.io.path.name
import slanglsp.discovery.DiscoveryContext

private const val MAX_PROJECTS = 32
private val solutionProject = Regex("(?m)^Project\\([^\\r\\n]+?=\\s*\"[^\"]*\",\\s*\"([^\"]+\\.(?:vcxproj|csproj))\"")

/** Reads literal MSBuild properties and imports without evaluating conditions or property functions. */
internal class MsbuildDiscoveryAdapter : DiscoveryAdapter() {
    override fun discoverMetadata(context: DiscoveryContext) {
        val projects = findProjects(context).ifEmpty { setOf(context.root.resolve("Directory.Build.props")) }
        val files = PropertyFiles(context)

        for (project in projects) {
            findInstallations(context, project.parent, readProjectProperties(context, project, files))
        }
    }

    private fun findProjects(context: DiscoveryContext): Set<Path> = buildSet {
        for (glob in listOf("*.vcxproj", "*.csproj")) {
            addAll(context.children(context.root, glob).take(MAX_PROJECTS - size))
            if (size == MAX_PROJECTS) {
                return@buildSet
            }
        }

        for (solution in context.children(context.root, "*.slnx")) {
            val xml = context.xml(solution) ?: continue
            for (element in xml.getElementsByTagName("Project").elements()) {
                val path = element.getAttribute("Path")
                context.resolve(solution.parent, path)?.let(::add)
                if (size == MAX_PROJECTS) {
                    return@buildSet
                }
            }
        }

        for (solution in context.children(context.root, "*.sln")) {
            for (match in solutionProject.findAll(context.read(solution))) {
                val (projectPath) = match.destructured
                context.resolve(solution.parent, projectPath)?.let(::add)
                if (size == MAX_PROJECTS) {
                    return@buildSet
                }
            }
        }
    }

    private fun readProjectProperties(context: DiscoveryContext, project: Path, files: PropertyFiles): Map<String, String?> {
        val directory = project.parent
        val properties =
            mutableMapOf<String, String?>().apply {
                putAll(context.environment)
                put("MSBuildProjectDirectory", directory.toString())
                put("SolutionDir", "${context.root}/")
            }
        val reader = PropertiesReader(context, properties, files)

        // Use the nearest props before the project and the nearest targets after it.
        nearestBuildFile(context, directory, "Directory.Build.props")?.let(reader::read)
        reader.read(project)
        nearestBuildFile(context, directory, "Directory.Build.targets")?.let(reader::read)
        return properties
    }

    private fun nearestBuildFile(context: DiscoveryContext, directory: Path, name: String): Path? =
        generateSequence(directory) { it.parent }
            .take(8)
            .map { it.resolve(name) }
            .firstOrNull { context.read(it).isNotBlank() }

    private fun findInstallations(context: DiscoveryContext, directory: Path, properties: Map<String, String?>) {
        fun expanded(key: String) = DiscoveryContext.expand(properties[key], properties)

        val host = properties["VcpkgHostTriplet"]

        context.resolve(directory, expanded("VcpkgInstalledDir"))?.let { installed ->
            // MSBuild manifest mode includes the target triplet in this path.
            val target = properties["VcpkgTriplet"]
            val root =
                if (!target.isNullOrEmpty() && installed.name == target) {
                    installed.parent
                } else {
                    installed
                }
            context.installed(root, ".", host)
        }

        context.installed(directory, expanded("VcpkgManifestInstalledBaseDir"), host)

        context.resolve(directory, expanded("VcpkgManifestRoot"))?.let { manifest ->
            context.manifestDirectories.add(manifest)
            context.registerDefaultVcpkgInstallation(manifest, host)
        }

        context.registerDefaultVcpkgInstallation(directory, host)
        context.vcpkgRoot(directory, expanded("VcpkgRoot"))
    }

    private sealed interface Entry {
        data class Property(val name: String, val expression: String) : Entry
        data class Import(val expression: String) : Entry
    }

    /** Keep the raw entries in file order; their values depend on the importing project. */
    private class PropertyFiles(private val context: DiscoveryContext) {
        private val entries = mutableMapOf<Path, List<Entry>>()

        fun read(file: Path): List<Entry> = entries.getOrPut(file) {
            val document = context.xml(file) ?: return@getOrPut emptyList()
            buildList {
                for (element in document.documentElement.childElements()) {
                    if (element.getAttribute("Condition").isNotBlank()) {
                        continue
                    }
                    when (element.tagName) {
                        "PropertyGroup" -> {
                            for (property in element.childElements()) {
                                if (property.getAttribute("Condition").isBlank()) {
                                    add(Entry.Property(property.tagName, property.textContent.trim { it <= ' ' }))
                                }
                            }
                        }
                        "Import" -> add(Entry.Import(element.getAttribute("Project")))
                    }
                }
            }
        }
    }

    private class PropertiesReader(
        private val context: DiscoveryContext,
        private val properties: MutableMap<String, String?>,
        private val files: PropertyFiles,
    ) {
        private val visited = mutableSetOf<Path>()

        fun read(path: Path) {
            val file = path.toAbsolutePath().normalize()
            if (visited.size >= 24 || !visited.add(file)) {
                return
            }
            val entries = files.read(file)
            if (entries.isEmpty()) {
                return
            }

            val previousDirectory = properties.put(FILE_DIRECTORY_KEY, "${file.parent}/")
            try {
                for (entry in entries) {
                    when (entry) {
                        is Entry.Property -> properties[entry.name] = expand(entry.expression)
                        is Entry.Import -> readImport(file.parent, entry.expression)
                    }
                }
            } finally {
                if (previousDirectory == null) {
                    properties.remove(FILE_DIRECTORY_KEY)
                } else {
                    properties[FILE_DIRECTORY_KEY] = previousDirectory
                }
            }
        }

        private fun readImport(directory: Path, expression: String) {
            val imported = context.resolve(directory, expand(expression)) ?: return
            val normalized = imported.toString().replace('\\', '/')
            if (normalized.endsWith(VCPKG_PROPS_SUFFIX)) {
                properties["VcpkgRoot"] = normalized.removeSuffix(VCPKG_PROPS_SUFFIX)
            } else {
                read(imported)
            }
        }

        private fun expand(value: String): String? = DiscoveryContext.expand(value, properties)
    }

    private companion object {
        const val FILE_DIRECTORY_KEY = "MSBuildThisFileDirectory"
        const val VCPKG_PROPS_SUFFIX = "/scripts/buildsystems/msbuild/vcpkg.props"
    }
}
