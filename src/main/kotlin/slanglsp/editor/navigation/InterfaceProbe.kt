package slanglsp.editor.navigation

import com.intellij.openapi.util.TextRange
import java.nio.file.Path
import java.util.UUID
import slanglsp.compiler.ModuleWitnesses

/** Source candidates. Only markers found in the compiler's active interface are used. */
internal class InterfaceProbe(private val path: Path, private val text: String) {
    private data class Member(
        val name: String,
        val offset: Int,
        val range: TextRange,
        val accessors: Map<String, List<Int>>? = null,
    )

    private data class Contract(val offset: Int, val name: String, val members: Map<String, Member>)

    private val prefix = "jbWitness" + UUID.randomUUID().toString().replace("-", "")
    private val markers = mutableMapOf<String, Contract>()
    private val insertions = sortedMapOf<Int, StringBuilder>()
    val properties = mutableMapOf<Int, NavigationSite>()

    init {
        if ("interface" in text || "property" in text || "__subscript" in text) scan()
    }

    val markedText: String? get() {
        if (insertions.isEmpty()) return null
        return buildString {
            var start = 0
            for ((offset, insertion) in insertions) {
                append(text, start, offset)
                append(insertion)
                start = offset
            }
            append(text, start, text.length)
        }
    }

    fun bind(
        original: ModuleWitnesses.Contract,
        marked: ModuleWitnesses.Contract,
        types: MutableMap<String, NavigationSite>,
        requirements: MutableMap<String, NavigationSite>,
        propertySites: MutableMap<NavigationSite, NavigationSite>,
    ) {
        val keys = marked.keys
        val contract = keys.mapNotNull { markers[it.name.substringAfterLast('.')] }.singleOrNull() ?: return
        if (original.keys != keys.filterNot { it.name.substringAfterLast('.').startsWith(prefix) }) return
        types[original.link] = NavigationSite(path, contract.offset, contract.name)
        val ends = buildMap {
            for ((index, key) in keys.withIndex()) {
                val name = key.name.substringAfterLast('.')
                if (name.startsWith(prefix) && name.endsWith("End")) put(name.removeSuffix("End"), index)
            }
        }
        for ((i, key) in keys.withIndex()) {
            val marker = key.name.substringAfterLast('.')
            val member = contract.members[marker] ?: continue
            val end = ends[marker] ?: continue
            if (end <= i + 1) continue
            val between = keys.subList(i + 1, end)
            val property = NavigationSite(path, member.offset, member.name)
            for (entry in between) {
                if (member.accessors == null) {
                    if (between.size == 1 && entry.name.endsWith(".${member.name}")) requirements[entry.link] = property
                } else {
                    val accessor = entry.name.substringAfterLast('.')
                    val propertyName = if (member.name == "__subscript") "operator[]" else member.name
                    val implicit = between.size == 1 && member.accessors.isEmpty() && entry.name.isEmpty()
                    if (!implicit && (!entry.name.endsWith(".$propertyName.$accessor") || accessor !in ACCESSORS)) continue
                    // Conditional branches may spell an accessor twice. The witness verifies the
                    // property, but cannot distinguish those source locations.
                    val site = member.accessors[accessor]?.singleOrNull()?.let { NavigationSite(path, it, accessor) } ?: property
                    requirements[entry.link] = site
                    propertySites[site] = property
                }
            }
        }
    }

    private fun scan() {
        val tokens = FunctionRedeclarations.tokenize(text)
        val scanner = FunctionRedeclarations.Scanner(tokens)
        fun terminator(start: Int): Int? =
            (start until tokens.size).firstOrNull { tokens[it].text in TERMINATORS }

        val propertiesByStart = mutableMapOf<Int, Member>()
        for ((i, token) in tokens.withIndex()) {
            if (token.text !in PROPERTY_KEYWORDS) continue
            val end = terminator(i + 1) ?: continue
            val last = scanner.closingToken(end) ?: end
            if (tokens[end].text !in setOf("{", ";")) continue
            val name = when {
                token.text == "__subscript" -> token
                tokens.getOrNull(i + 2)?.text == ":" -> tokens[i + 1]
                else -> tokens[end - 1]
            }
            val accessors = mutableMapOf<String, MutableList<Int>>()
            var j = end + 1
            while (j < last) {
                val accessor = tokens[j]
                if (accessor.text in ACCESSORS) {
                    accessors.getOrPut(accessor.text, ::mutableListOf).add(accessor.offset)
                    properties[accessor.offset] = NavigationSite(path, name.offset, name.text)
                }
                j = (scanner.closingToken(j) ?: j) + 1
            }
            var start = i
            while (start > 0 && tokens[start - 1].text !in TERMINATORS) {
                start--
            }
            val range = TextRange(tokens[start].offset, tokens[last].offset + tokens[last].text.length)
            propertiesByStart[i] = Member(name.text, name.offset, range, accessors)
        }
        for ((i, keyword) in tokens.withIndex()) {
            if (keyword.text != "interface") continue
            val name = tokens.getOrNull(i + 1)?.takeIf { it.identifier } ?: continue
            val open = terminator(i + 2) ?: continue
            val close = scanner.closingToken(open) ?: continue
            val members = mutableListOf<Member>()
            var j = open + 1
            while (j < close) {
                val property = propertiesByStart[j]
                if (property != null) {
                    members.add(property)
                    while (j < close && tokens[j].offset < property.range.endOffset) j++
                    continue
                }
                val token = tokens[j]
                if (token.identifier && tokens.getOrNull(j + 1)?.text in setOf("(", "<")) {
                    val range = scanner.at(token.offset)?.declarationRange
                    if (range != null) members.add(Member(token.text, token.offset, range))
                }
                j = (scanner.closingToken(j) ?: j) + 1
            }
            val tag = "${prefix}T${name.offset}"
            mark(tokens[open].offset + 1, tag)
            markers[tag] = Contract(name.offset, name.text, members.associateBy { member ->
                val marker = "${prefix}M${member.offset}"
                mark(member.range.startOffset, marker)
                mark(member.range.endOffset, "${marker}End")
                marker
            })
        }
    }

    private fun mark(offset: Int, marker: String) {
        insertions.getOrPut(offset, ::StringBuilder).append(" int $marker() { return 0; } ")
    }

    private companion object {
        val ACCESSORS = setOf("get", "set", "ref")
        val PROPERTY_KEYWORDS = setOf("property", "__subscript")
        val TERMINATORS = setOf("{", "}", ";", "#")
    }
}
