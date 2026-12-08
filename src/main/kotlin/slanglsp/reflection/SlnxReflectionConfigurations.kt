package slanglsp.reflection

import com.intellij.openapi.progress.ProgressIndicator
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLResolver
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/** Resolves the configuration dimensions that contribute to a native C++ reflection pack identity. */
internal object SlnxReflectionConfigurations {
    private enum class Element { SOLUTION, FOLDER, CONFIGURATIONS, PROJECT, DEFAULT_TYPE, IGNORED }

    private data class Project(val path: String, val type: String?, val rules: Rules = Rules())

    private data class Rule(val configuration: String?, val platform: String?, val value: String) {
        fun matches(configuration: String, platform: String): Boolean =
            (this.configuration == null || this.configuration.equals(configuration, ignoreCase = true)) &&
                (this.platform == null || canonicalPlatform(this.platform).equals(platform, ignoreCase = true))
    }

    private class Rules {
        val configurations = mutableListOf<Rule>()
        val platforms = mutableListOf<Rule>()

        fun read(tag: String, xml: XMLStreamReader): Boolean {
            val rules = when (tag) {
                "BuildType" -> configurations
                "Platform" -> platforms
                else -> return false
            }
            val selector = xml.attribute("Solution").orEmpty()
            val dimensions = if (selector.isEmpty()) emptyList() else selector.split('|', limit = 3)
            requireMetadata(dimensions.isEmpty() || dimensions.size == 2 && dimensions.all(::validDimension))
            val value = xml.attribute("Project")
            requireMetadata(value != null && validDimension(value))
            rules.add(Rule(
                dimensions.getOrNull(0)?.takeUnless { it == "*" },
                dimensions.getOrNull(1)?.takeUnless { it == "*" },
                checkNotNull(value),
            ))
            return true
        }
    }

    private class Solution {
        val configurations = mutableListOf<String>()
        val platforms = mutableListOf<String>()
        val projects = mutableListOf<Project>()
        val defaultRules = Rules()
        val customNames = mutableSetOf<String>()
        val customIds = mutableSetOf<String>()
        var overridesCppExtension = false
        var hasConfigurations = false
        var hasDefaultType = false

        fun projectType(xml: XMLStreamReader): Element {
            val name = xml.attribute("Name").orEmpty()
            val extension = xml.attribute("Extension").orEmpty().removePrefix(".")
            val id = typeId(xml.attribute("TypeId").orEmpty())
            if (name.isEmpty() && extension.isEmpty() && (id.isEmpty() || id == EMPTY_TYPE_ID)) {
                requireMetadata(!hasDefaultType && xml.attribute("BasedOn").isNullOrEmpty())
                hasDefaultType = true
                // A type without an identity supplies solution-wide defaults, after the built-in VC rules.
                if (xml.attribute("IsBuildable").equals("false", ignoreCase = true)) return Element.IGNORED
                if (xml.attribute("SupportsPlatform").equals("false", ignoreCase = true)) {
                    defaultRules.platforms.add(Rule(null, null, "?"))
                }
                return Element.DEFAULT_TYPE
            }
            if (name.isNotEmpty()) requireMetadata(customNames.add(name.lowercase()))
            if (name.isNotEmpty() && id.isNotEmpty() && id != EMPTY_TYPE_ID) requireMetadata(customIds.add(id))
            if (extension.equals("vcxproj", ignoreCase = true)) {
                requireMetadata(!overridesCppExtension)
                overridesCppExtension = true
            }
            return Element.IGNORED
        }

        private fun usesBuiltInCppType(project: Project): Boolean {
            // Do not guess the rules of custom project-type aliases and inheritance chains.
            val type = project.type ?: return !overridesCppExtension
            return when {
                type.equals("VC", ignoreCase = true) -> "vc" !in customNames && !overridesCppExtension
                typeId(type) == CPP_TYPE_ID -> CPP_TYPE_ID !in customIds && !overridesCppExtension
                else -> false
            }
        }

        fun variants(indicator: ProgressIndicator, maxVariants: Int): Map<ReflectionBuildIdentity, List<String>> {
            val buildTypes = configurations.ifEmpty { listOf("Debug", "Release") }
            val solutionPlatforms = platforms.ifEmpty { listOf("Any CPU") }
            val nativeProjects = projects.filter(::usesBuiltInCppType)
            if (nativeProjects.isEmpty()) return emptyMap()
            val combinations = buildTypes.size.toLong() * solutionPlatforms.size
            requireMetadata(combinations * nativeProjects.size <= MAX_ASSIGNMENTS)
            val totalRules = nativeProjects.sumOf { it.rules.configurations.size + it.rules.platforms.size } +
                nativeProjects.size.toLong() * (defaultRules.configurations.size + defaultRules.platforms.size)
            requireMetadata(combinations * totalRules <= MAX_RULE_CHECKS)

            val variants = linkedMapOf<ReflectionBuildIdentity, MutableList<String>>()
            for (configuration in buildTypes) {
                for (platform in solutionPlatforms) {
                    indicator.checkCanceled()
                    val label = "$configuration|$platform"
                    val canonical = canonicalPlatform(platform)
                    val defaultConfiguration = defaultRules.configurations.lastOrNull { it.matches(configuration, canonical) }?.value
                    val defaultPlatform = defaultRules.platforms.lastOrNull { it.matches(configuration, canonical) }?.value
                    for ((path, _, rules) in nativeProjects) {
                        indicator.checkCanceled()
                        val buildType = mappedDimension(rules.configurations, configuration, canonical, defaultConfiguration)
                        val projectPlatform = mappedDimension(rules.platforms, configuration, canonical, defaultPlatform)
                        val resolvedBuildType = if (buildType == null || buildType == "*") configuration else buildType
                        val resolvedPlatform = when (projectPlatform) {
                            null -> when {
                                canonical.equals("AnyCPU", ignoreCase = true) -> "x64"
                                canonical.equals("x86", ignoreCase = true) -> "Win32"
                                else -> platform
                            }
                            "*" -> platform
                            else -> projectPlatform
                        }
                        if (resolvedBuildType == "?" || resolvedPlatform == "?") continue
                        val identity = ReflectionBuildIdentity("msbuild", path, resolvedBuildType, resolvedPlatform)
                        variants.getOrPut(identity, ::mutableListOf).add(label)
                        requireMetadata(variants.size <= maxVariants)
                    }
                }
            }
            return variants
        }
    }

    fun parse(bytes: ByteArray, indicator: ProgressIndicator, maxVariants: Int): Map<ReflectionBuildIdentity, List<String>> {
        try {
            val factory = XMLInputFactory.newDefaultFactory().apply {
                setProperty(XMLInputFactory.SUPPORT_DTD, false)
                setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
                setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                xmlResolver = XMLResolver { _, _, _, _ -> throw XMLStreamException("External XML is disabled") }
            }
            val xml = factory.createXMLStreamReader(ByteArrayInputStream(bytes))
            try {
                return readSolution(xml, indicator).variants(indicator, maxVariants)
            } finally {
                xml.close()
            }
        } catch (_: XMLStreamException) {
            throw InvalidReflectionMetadata()
        }
    }

    private fun readSolution(xml: XMLStreamReader, indicator: ProgressIndicator): Solution {
        val solution = Solution()
        val stack = ArrayDeque<Element>()
        val paths = hashSetOf<String>()
        var seenRoot = false
        var count = 0
        var rules = 0
        while (xml.hasNext()) {
            indicator.checkCanceled()
            when (xml.next()) {
                XMLStreamConstants.DTD -> throw InvalidReflectionMetadata()
                XMLStreamConstants.END_ELEMENT -> stack.removeLast()
                XMLStreamConstants.START_ELEMENT -> {
                    requireMetadata(++count <= MAX_ELEMENTS && stack.size < MAX_DEPTH)
                    val tag = xml.localName.takeIf { xml.namespaceURI.isNullOrEmpty() }.orEmpty()
                    val element = when (val parent = stack.lastOrNull()) {
                        null -> {
                            requireMetadata(!seenRoot && tag == "Solution")
                            seenRoot = true
                            Element.SOLUTION
                        }
                        Element.SOLUTION, Element.FOLDER -> when (tag) {
                            "Folder" -> Element.FOLDER
                            "Configurations" -> {
                                if (parent == Element.SOLUTION) {
                                    requireMetadata(!solution.hasConfigurations)
                                    solution.hasConfigurations = true
                                    Element.CONFIGURATIONS
                                } else {
                                    Element.IGNORED
                                }
                            }
                            "Project" -> {
                                val path = xml.attribute("Path").orEmpty().replace('\\', '/')
                                if (path.endsWith(".vcxproj", ignoreCase = true)) {
                                    requireMetadata(isReflectionPath(path) && path.none { it in ":<>\"|?*" })
                                    requireMetadata(paths.add(path.lowercase()))
                                    solution.projects.add(Project(path, xml.attribute("Type")?.takeUnless(String::isEmpty)))
                                    Element.PROJECT
                                } else {
                                    Element.IGNORED
                                }
                            }
                            else -> Element.IGNORED
                        }
                        Element.CONFIGURATIONS -> when (tag) {
                            "BuildType", "Platform" -> {
                                val name = xml.attribute("Name").orEmpty()
                                requireMetadata(validDimension(name) && name != "*" && name != "?")
                                val dimensions = if (tag == "BuildType") solution.configurations else solution.platforms
                                requireMetadata(dimensions.size < MAX_DIMENSIONS && dimensions.none {
                                    it.equals(name, ignoreCase = true) ||
                                        tag == "Platform" && canonicalPlatform(it).equals(canonicalPlatform(name), ignoreCase = true)
                                })
                                dimensions.add(name)
                                Element.IGNORED
                            }
                            "ProjectType" -> solution.projectType(xml)
                            else -> Element.IGNORED
                        }
                        Element.PROJECT, Element.DEFAULT_TYPE -> {
                            val target = if (parent == Element.PROJECT) solution.projects.last().rules else solution.defaultRules
                            if (target.read(tag, xml)) requireMetadata(++rules <= MAX_RULES)
                            Element.IGNORED
                        }
                        Element.IGNORED -> Element.IGNORED
                    }
                    stack.addLast(element)
                }
            }
        }
        requireMetadata(seenRoot)
        return solution
    }

    private fun mappedDimension(rules: List<Rule>, configuration: String, platform: String, default: String?): String? =
        rules.lastOrNull { it.matches(configuration, platform) }?.value ?: default

    private fun XMLStreamReader.attribute(name: String): String? = getAttributeValue("", name)

    private fun canonicalPlatform(platform: String): String =
        if (platform.equals("Any CPU", ignoreCase = true)) "AnyCPU" else platform

    private fun typeId(type: String): String = type.removeSurrounding("{", "}").lowercase()

    private fun validDimension(value: String): Boolean =
        value.isNotBlank() && value.length <= 256 && value.none { it == '|' || it < ' ' || it == '\u007f' }

    private const val CPP_TYPE_ID = "8bc9ceb8-8b4a-11d0-8d11-00a0c91bc942"
    private const val EMPTY_TYPE_ID = "00000000-0000-0000-0000-000000000000"
    private const val MAX_DEPTH = 64
    private const val MAX_ELEMENTS = 65_536
    private const val MAX_DIMENSIONS = 256
    private const val MAX_RULES = 8192
    private const val MAX_ASSIGNMENTS = 32_768
    private const val MAX_RULE_CHECKS = 2_000_000
}
