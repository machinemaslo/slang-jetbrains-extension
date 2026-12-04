import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

internal object CMakePlaygroundState {
    fun buildDirectories(project: Path): Set<Path> {
        val root = project.toAbsolutePath().normalize()
        val shared = root.resolve(".idea/cmake.xml")
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(shared.parent, NOFOLLOW_LINKS) ||
            !Files.isRegularFile(shared, NOFOLLOW_LINKS)) {
            return emptySet()
        }

        val profiles = readXml(shared).documentElement?.child("component", "name", "CMakeSharedSettings")
            ?.child("configurations")?.elements("configuration").orEmpty()
        return profiles.filter { it.getAttribute("ENABLED") == "true" }
            .mapNotNull { profile ->
                val value = profile.getAttribute("GENERATION_DIR").removePrefix("\$PROJECT_DIR\$/")
                if (value.isBlank() || '$' in value) {
                    return@mapNotNull null
                }
                try {
                    root.resolve(value).normalize().takeIf { it != root && it.startsWith(root) }
                } catch (_: InvalidPathException) {
                    null
                }
            }.toSet()
    }

    fun invalidateStaleModel(project: Path, sandboxSystem: Path) {
        val projectPath = project.toAbsolutePath().normalize()
        // Match IntelliJ's getProjectCacheFileName for the directory-based playground.
        val hash = Integer.toHexString(projectPath.invariantSeparatorsPathString.hashCode())
        val cacheName = "${projectPath.fileName.toString().lowercase()}.$hash"
        val model = sandboxSystem.resolve("projects").resolve(cacheName).resolve("cmake/CMakeModel")
        val shared = projectPath.resolve(".idea/cmake.xml")
        if (!Files.isRegularFile(model, NOFOLLOW_LINKS) || !Files.isRegularFile(shared)) {
            return
        }

        // CLion can reuse a model after a build directory is cleaned or shared profiles change.
        val missingCache = buildDirectories(projectPath).any { !Files.isRegularFile(it.resolve("CMakeCache.txt")) }
        val profilesChanged = Files.getLastModifiedTime(shared) > Files.getLastModifiedTime(model)
        if (missingCache || profilesChanged) {
            Files.deleteIfExists(model)
        }
    }

    fun configureSandbox(sandboxConfig: Path, useSharedRunConfigurations: Boolean) {
        updateXml(sandboxConfig.resolve("options/advancedSettings.xml"), "application") { root ->
            val settings = root.ensure("component", "name", "AdvancedSettings").ensure("option", "name", "settings").ensure("map")
            val disabled = mutableListOf("cmake.initial.project.configuration")
            if (useSharedRunConfigurations) {
                disabled.add("run.shouldGenerateConfigs")
            }
            val changes = disabled.filter { settings.child("entry", "key", it)?.getAttribute("value") != "false" }
            for (key in changes) {
                settings.ensure("entry", "key", key).setAttribute("value", "false")
            }
            changes.isNotEmpty()
        }
    }
}
