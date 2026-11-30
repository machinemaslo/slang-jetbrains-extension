import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.invariantSeparatorsPathString
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element

internal object CMakePlaygroundState {
    fun migrateProjectName(project: Path) {
        val idea = project.resolve(".idea")
        val name = idea.resolve(".name")
        if (Files.notExists(name) || Files.isRegularFile(name) && Files.readString(name).trim() == OLD_PROJECT) {
            Files.createDirectories(idea)
            Files.writeString(name, "Playground\n")
        }

        val modules = idea.resolve("modules.xml")
        val oldModule = idea.resolve("$OLD_PROJECT.iml")
        val newModule = idea.resolve("Playground.iml")
        if (Files.isRegularFile(oldModule) && Files.notExists(newModule) &&
            Files.isRegularFile(modules) && OLD_PROJECT in Files.readString(modules)) {
            updateXml(modules, "project") { root ->
                val path = "\$PROJECT_DIR\$/.idea/$OLD_PROJECT.iml"
                val module = root.child("component", "name", "ProjectModuleManager")?.child("modules")
                    ?.child("module", "filepath", path)
                if (module == null || module.getAttribute("fileurl") != "file://$path") {
                    false
                } else {
                    Files.move(oldModule, newModule)
                    module.setAttribute("filepath", "\$PROJECT_DIR\$/.idea/Playground.iml")
                    module.setAttribute("fileurl", "file://\$PROJECT_DIR\$/.idea/Playground.iml")
                    true
                }
            }
        }

        val workspace = idea.resolve("workspace.xml")
        if (Files.isRegularFile(workspace) && "Reflection Playground" in Files.readString(workspace)) {
            updateXml(workspace, "project") { root ->
                val configs = root.child("component", "name", "CMakeSettings")?.child("configurations")
                var changed = false
                for ((preset, label) in listOf("playground" to "Playground", "playground-release" to "Playground Release")) {
                    val profile = configs?.child("configuration", "PROFILE_NAME", preset) ?: continue
                    if (profile.getAttribute("FROM_PRESET") == "true" && profile.getAttribute("PROFILE_DISPLAY_NAME") == "Reflection $label") {
                        profile.setAttribute("PROFILE_DISPLAY_NAME", label)
                        changed = true
                    }
                }
                changed
            }
        }
    }

    fun hideBuildOnlyTargets(project: Path) {
        val workspace = project.resolve(".idea/workspace.xml")
        if (!Files.isRegularFile(project.resolve("CMakePresets.json"))) {
            return
        }
        updateXml(workspace, "project") { root ->
            // CLion remembers generated configurations even after they are removed from the menu.
            // Seed that history for the helpers so a CMake reload does not recreate them.
            val generated = root.ensure("component", "name", "CMakeRunConfigurationManager").ensure("generated")
            var changed = false
            for (target in buildOnlyTargets) {
                if (generated.elements("config").none {
                        it.getAttribute("projectName") == "Playground" && it.getAttribute("targetName") == target
                    }) {
                    generated.appendChild(generated.ownerDocument.createElement("config").apply {
                        setAttribute("projectName", "Playground")
                        setAttribute("targetName", target)
                    })
                    changed = true
                }
            }
            if (!root.hasAttribute("version")) {
                root.setAttribute("version", "4")
                changed = true
            }
            val runs = root.child("component", "name", "RunManager") ?: return@updateXml changed
            val removedNames = runs.elements("configuration").filter {
                val target = it.getAttribute("TARGET_NAME")
                it.getAttribute("type") == "CMakeRunConfiguration" &&
                    it.getAttribute("PROJECT_NAME") in setOf("Playground", OLD_PROJECT) &&
                    it.getAttribute("name") == target &&
                    (target in buildOnlyTargets || target == "reflection_playground_bindings")
            }.map {
                runs.removeChild(it)
                "CMake Application.${it.getAttribute("name")}"
            }.toSet()
            if (removedNames.isEmpty()) {
                return@updateXml changed
            }
            runs.child("list")?.let { list ->
                list.elements("item").filter { it.getAttribute("itemvalue") in removedNames }.forEach(list::removeChild)
            }
            if (runs.getAttribute("selected") in removedNames) {
                if (runs.elements("configuration").any {
                        it.getAttribute("name") == "playground" && it.getAttribute("type") == "CMakeRunConfiguration"
                    }) {
                    runs.setAttribute("selected", "CMake Application.playground")
                } else {
                    runs.removeAttribute("selected")
                }
            }
            true
        }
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

        // CLion can reuse this model after a build directory is cleaned, skipping CMake generation.
        val projectPrefix = "\$PROJECT_DIR\$/"
        val profiles = readXml(shared).documentElement.child("component", "name", "CMakeSharedSettings")
            ?.child("configurations")?.elements("configuration").orEmpty()
        val missingCache = profiles.filter { it.getAttribute("ENABLED") == "true" }
            .map { it.getAttribute("GENERATION_DIR") }
            .filter { it.startsWith(projectPrefix) }
            .any { !Files.isRegularFile(projectPath.resolve(it.removePrefix(projectPrefix)).resolve("CMakeCache.txt")) }
        if (missingCache) {
            Files.deleteIfExists(model)
        }
    }

    fun disableWizard(sandboxConfig: Path) {
        updateXml(sandboxConfig.resolve("options/advancedSettings.xml"), "application") { root ->
            val settings = root.ensure("component", "name", "AdvancedSettings").ensure("option", "name", "settings").ensure("map")
            val wizard = settings.ensure("entry", "key", "cmake.initial.project.configuration")
            if (wizard.getAttribute("value") == "false") {
                false
            } else {
                wizard.setAttribute("value", "false")
                true
            }
        }
    }

    private fun readXml(path: Path): Document {
        val builder = DocumentBuilderFactory.newDefaultInstance().apply {
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }.newDocumentBuilder()
        return if (Files.exists(path)) readAppearanceXml(path, builder) else builder.newDocument()
    }

    private fun updateXml(path: Path, rootName: String, edit: (Element) -> Boolean) {
        val document = readXml(path)
        val root = document.documentElement ?: document.createElement(rootName).also { document.appendChild(it) }
        check(root.tagName == rootName) { "Expected <$rootName> in $path" }
        if (!edit(root)) {
            return
        }
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, ".slang-playground-", ".xml")
        try {
            TransformerFactory.newDefaultInstance().newTransformer().transform(DOMSource(document), StreamResult(temporary.toFile()))
            try {
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun Element.elements(tag: String): Sequence<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.asSequence().filter { it.tagName == tag }

    private fun Element.child(tag: String, key: String = "", value: String = ""): Element? =
        elements(tag).firstOrNull { key.isEmpty() || it.getAttribute(key) == value }

    private fun Element.ensure(tag: String, key: String = "", value: String = ""): Element =
        child(tag, key, value) ?: ownerDocument.createElement(tag).also {
            if (key.isNotEmpty()) {
                it.setAttribute(key, value)
            }
            appendChild(it)
        }

    private const val OLD_PROJECT = "SlangReflectionPlayground"
    private val buildOnlyTargets = setOf("playground_generator", "playground_bindings", "reflection_preview_bindings")
}
