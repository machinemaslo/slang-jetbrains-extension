package slanglsp.editor.navigation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import java.nio.file.Path
import java.util.UUID
import slanglsp.analysis.WeightedCache
import slanglsp.compiler.ModuleWitnesses
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.isSlangIdentifierToken

/** Source candidates. Only markers found in the compiler's active interface are used. */
internal class InterfaceProbe(private val path: Path, text: CharSequence) {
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
        if ("interface" in text || "property" in text || "__subscript" in text) scan(text)
    }

    fun markedText(source: () -> CharSequence): String? {
        if (insertions.isEmpty()) return null
        val text = source()
        return buildString(text.length) {
            var start = 0
            for ((offset, insertion) in insertions) {
                append(text, start, offset)
                append(insertion)
                start = offset
            }
            append(text, start, text.length)
        }
    }

    val contractMarkers: Set<String> get() = markers.keys

    fun bind(
        marker: String,
        original: ModuleWitnesses.Contract,
        marked: ModuleWitnesses.Contract,
        types: MutableMap<String, NavigationSite>,
        requirements: MutableMap<String, NavigationSite>,
        propertySites: MutableMap<NavigationSite, NavigationSite>,
    ) {
        val keys = marked.keys
        val contract = markers.getValue(marker)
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
            for ((link, name) in between) {
                if (member.accessors == null) {
                    if (between.size == 1 && name.endsWith(".${member.name}")) requirements[link] = property
                } else {
                    val accessor = name.substringAfterLast('.')
                    val propertyName = if (member.name == "__subscript") "operator[]" else member.name
                    val implicit = between.size == 1 && member.accessors.isEmpty() && name.isEmpty()
                    if (!implicit && (!name.endsWith(".$propertyName.$accessor") || accessor !in ACCESSORS)) continue
                    // Conditional branches may spell an accessor twice. The witness verifies the
                    // property, but cannot distinguish those source locations.
                    val site = member.accessors[accessor]?.singleOrNull()?.let { NavigationSite(path, it, accessor) } ?: property
                    requirements[link] = site
                    propertySites[site] = property
                }
            }
        }
    }

    private fun scan(text: CharSequence) {
        val tokens = FunctionRedeclarations.tokenize(text)
        val scanner = FunctionRedeclarations.Scanner(tokens)
        val terminators = IntArray(tokens.size + 1) { -1 }
        for (index in tokens.indices.reversed()) {
            ProgressManager.checkCanceled()
            terminators[index] = if (isTerminator(tokens[index])) index else terminators[index + 1]
        }

        val propertiesByStart = mutableMapOf<Int, Member>()
        var start = 0
        var lastProperty: CodeToken? = null
        var accessors: Map<String, List<Int>>? = null
        for ((i, token) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            if (isTerminator(token)) {
                lastProperty?.let { name ->
                    val site = NavigationSite(path, name.start, name.text)
                    for (offsets in accessors.orEmpty().values) {
                        for (offset in offsets) {
                            properties[offset] = site
                        }
                    }
                }
                start = i + 1
                lastProperty = null
                accessors = null
                continue
            }
            if (token.text !in PROPERTY_KEYWORDS) continue
            val end = terminators[i + 1]
            if (end < 0 || tokens[end].text !in PROPERTY_ENDS) continue

            val last = scanner.closingToken(end) ?: end
            val name = when {
                token.text == "__subscript" -> token
                tokens.getOrNull(i + 2)?.text == ":" -> tokens[i + 1]
                else -> tokens[end - 1]
            }
            val locations = accessors ?: accessorLocations(tokens, scanner, end + 1, last).also {
                accessors = it
            }
            lastProperty = name
            val range = TextRange(tokens[start].start, tokens[last].end)
            propertiesByStart[i] = Member(name.text, name.start, range, locations)
        }
        for ((i, keyword) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            if (keyword.text != "interface") continue
            val name = tokens.getOrNull(i + 1)?.takeIf { it.type.isSlangIdentifierToken() } ?: continue
            val open = terminators[i + 2]
            if (open < 0) continue
            val close = scanner.closingToken(open) ?: continue
            val members = mutableListOf<Member>()
            var j = open + 1
            while (j < close) {
                ProgressManager.checkCanceled()
                val property = propertiesByStart[j]
                if (property != null) {
                    members.add(property)
                    while (j < close && tokens[j].start < property.range.endOffset) j++
                    continue
                }
                val token = tokens[j]
                if (token.type.isSlangIdentifierToken() && tokens.getOrNull(j + 1)?.text in FUNCTION_FOLLOWERS) {
                    val range = scanner.at(token.start)?.declarationRange
                    if (range != null) members.add(Member(token.text, token.start, range))
                }
                j = (scanner.closingToken(j) ?: j) + 1
            }
            val tag = "${prefix}T${name.start}"
            mark(tokens[open].end, tag)
            markers[tag] = Contract(name.start, name.text, members.associateBy { member ->
                val marker = "${prefix}M${member.offset}"
                mark(member.range.startOffset, marker)
                mark(member.range.endOffset, "${marker}End")
                marker
            })
        }
    }

    private fun accessorLocations(
        tokens: List<CodeToken>,
        scanner: FunctionRedeclarations.Scanner,
        start: Int,
        end: Int,
    ): Map<String, List<Int>> {
        val accessors = mutableMapOf<String, MutableList<Int>>()
        var index = start
        while (index < end) {
            ProgressManager.checkCanceled()
            val accessor = tokens[index]
            if (accessor.text in ACCESSORS) {
                accessors.getOrPut(accessor.text, ::mutableListOf).add(accessor.start)
            }
            index = (scanner.closingToken(index) ?: index) + 1
        }
        return accessors
    }

    private fun mark(offset: Int, marker: String) {
        insertions.getOrPut(offset, ::StringBuilder).append(" int $marker() { return 0; } ")
    }

    private fun isTerminator(token: CodeToken): Boolean = token.type === SlangLexer.DIRECTIVE || token.text in TERMINATORS

    private companion object {
        val ACCESSORS = setOf("get", "set", "ref")
        val PROPERTY_KEYWORDS = setOf("property", "__subscript")
        val PROPERTY_ENDS = setOf("{", ";")
        val FUNCTION_FOLLOWERS = setOf("(", "<")
        val TERMINATORS = setOf("{", "}", ";", "#")
    }
}

/** Shares probe construction and instrumented text within a rebuild of one source snapshot. */
internal class MarkedProbeSources {
    private val probes = mutableMapOf<Path, InterfaceProbe>()
    private val texts = WeightedCache<InterfaceProbe, String>(MAX_BYTES, MAX_FILES)

    fun probe(path: Path, source: () -> CharSequence): InterfaceProbe =
        probes.getOrPut(path) { InterfaceProbe(path, source()) }

    @Synchronized
    fun text(probe: InterfaceProbe, source: () -> CharSequence): String? {
        texts[probe]?.let { return it }
        val marked = probe.markedText(source) ?: return null
        texts.put(probe, marked, 64L + 2L * marked.length)
        return marked
    }

    private companion object {
        const val MAX_BYTES = 16L * 1024 * 1024
        const val MAX_FILES = 64
    }
}
