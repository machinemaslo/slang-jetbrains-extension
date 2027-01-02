package slanglsp.editor.inspections.contracts

import slanglsp.editor.inspections.packing.BufferLayout
import slanglsp.gpu.validation.CompiledBufferLayout
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens

internal data class LayoutMismatch(
    val declaration: CodeToken,
    val evidence: Int,
    val host: String,
    val buffer: String,
    val layout: String,
    val member: String?,
    val expected: Long,
    val actual: Long,
    val header: String?,
)

private const val MARKER = "// @host-layout "
private const val MAX_FIELDS = 64
private val word = Regex("""\S+""")
internal val layoutDecimal = Regex("0|[1-9][0-9]{0,8}")
private val numeric = Regex("(float|uint|int)[2-4]?")

/** A contract is authoritative for one immediately following record and buffer pair. */
internal fun layoutMismatches(
    source: CharSequence,
    emitted: (String, Int) -> CompiledBufferLayout? = { _, _ -> null },
    assertions: (String, String) -> HostLayout? = { _, _ -> null },
): List<LayoutMismatch> {
    if (source.length > 256 * 1024 || MARKER !in source) return emptyList()
    val tokens = mutableListOf<CodeToken>()
    val contracts = mutableListOf<Int>()
    val records = mutableSetOf<String>()
    val buffers = mutableSetOf<String>()
    var depth = 0
    for (token in sourceTokens(source, includeComments = true)) {
        if (token.type === SlangLexer.DIRECTIVE || tokens.size >= 32768) return emptyList()
        if (token.isComment) {
            if (token.type !== SlangLexer.COMMENT || !token.text.startsWith(MARKER)) continue
            if (depth != 0 || contracts.size >= 32 || token.text.length > 4096) return emptyList()
            if (tokens.lastOrNull()?.text?.let { it != ";" && it != "}" } == true) return emptyList()
            contracts.add(tokens.size)
        } else {
            when (token.text) {
                "{" -> depth++
                "}" -> if (--depth < 0) return emptyList()
            }
            if (tokens.lastOrNull()?.text == "struct" && !records.add(token.text)) return emptyList()
            if (depth == 0 && tokens.lastOrNull()?.text == ">" && token.text.isAsciiIdentifier() &&
                !buffers.add(token.text)
            ) return emptyList()
        }
        tokens.add(token)
    }
    if (depth != 0) return emptyList()
    return contracts.flatMap { compare(tokens, it, emitted, assertions).orEmpty() }
}

internal data class HostValue(val bytes: Long, val offset: Int)

internal data class HostLayout(val stride: HostValue?, val offsets: Map<String, HostValue>) {
    fun valid(): Boolean =
        (stride == null || stride.bytes > 0 && offsets.values.all { it.bytes < stride.bytes }) &&
            offsets.values.map { it.bytes }.distinct().size == offsets.size
}

private fun inlineLayout(comment: CodeToken, words: List<MatchResult>): HostLayout? {
    fun value(entry: MatchResult, name: String): HostValue? {
        val number = entry.value.substringAfter('=')
        if (entry.value.substringBefore('=') != name || !layoutDecimal.matches(number)) return null
        return HostValue(number.toLong(), comment.start + entry.range.last + 1 - number.length)
    }

    val stride = value(words[3], "stride") ?: return null
    val offsets = mutableMapOf<String, HostValue>()
    for (entry in words.drop(4)) {
        val name = entry.value.substringBefore('=')
        val offset = value(entry, name) ?: return null
        if (!name.isAsciiIdentifier() || offsets.put(name, offset) != null) return null
    }
    return HostLayout(stride, offsets).takeIf { it.valid() }
}

private fun compare(
    tokens: List<CodeToken>,
    index: Int,
    emitted: (String, Int) -> CompiledBufferLayout?,
    assertions: (String, String) -> HostLayout?,
): List<LayoutMismatch>? {
    val comment = tokens[index]
    val words = word.findAll(comment.text, MARKER.length).toList()
    if (words.size !in 4..(4 + MAX_FIELDS) || words[1].value != "->") return null
    val host = words[0].value
    if (host.length > 256 || host.split("::").any { !it.isAsciiIdentifier() }) return null
    val buffer = words[2].value
    if (!buffer.isAsciiIdentifier()) return null

    var cursor = index + 1
    fun next() = tokens.getOrNull(cursor++)
    fun decoration(kind: String): Boolean {
        for (part in listOf("[", "[", "vk", ":", ":", kind, "(")) {
            if (next()?.text != part) return false
        }
        if (next()?.text?.matches(layoutDecimal) != true) return false
        if (kind == "binding" && (next()?.text != "," || next()?.text?.matches(layoutDecimal) != true)) return false
        return next()?.text == ")" && next()?.text == "]" && next()?.text == "]"
    }
    if (next()?.text != "struct") return null
    val record = next()?.takeIf { it.text.isAsciiIdentifier() } ?: return null
    if (next()?.text != "{") return null
    val fields = mutableListOf<Pair<String, CodeToken>>()
    val names = mutableSetOf<String>()
    var decorated = false
    while (tokens.getOrNull(cursor)?.text != "}") {
        if (fields.size >= MAX_FIELDS) return null
        if (tokens.getOrNull(cursor)?.text == "[") {
            if (!decoration("offset")) return null
            decorated = true
        }
        val type = next()?.text?.takeIf(numeric::matches) ?: return null
        val field = next() ?: return null
        if (!field.text.isAsciiIdentifier() || !names.add(field.text) || next()?.text != ";") return null
        fields.add(type to field)
    }
    if (fields.isEmpty() || next()?.text != "}" || next()?.text != ";") return null
    if (tokens.getOrNull(cursor)?.text == "[" && !decoration("binding")) return null
    when (next()?.text) {
        "StructuredBuffer", "RWStructuredBuffer" -> Unit
        else -> return null
    }
    if (next()?.text != "<" || next()?.text != record.text) return null
    val layout = if (tokens.getOrNull(cursor)?.text == ">") null else {
        if (next()?.text != ",") return null
        when (next()?.text) {
            "Std430DataLayout" -> BufferLayout.STD430
            "Std140DataLayout" -> BufferLayout.STD140
            "ScalarDataLayout" -> BufferLayout.SCALAR
            else -> return null
        }
    }
    if (next()?.text != ">") return null
    val resource = next()?.takeIf { it.text == buffer } ?: return null
    if (next()?.text != ";") return null
    val header = words[3].value.takeIf { it.startsWith("header=") }?.substringAfter('=')
    val cpu = if (header == null) {
        val values = inlineLayout(comment, words) ?: return null
        if (!names.containsAll(values.offsets.keys)) return null
        // A shader edit can make a previously complete inline map stale. The stride is
        // independent, but only explicit C++ assertions stand alone as field evidence.
        if (values.offsets.size == names.size) values else values.copy(offsets = emptyMap())
    } else {
        if (words.size != 4) return null
        assertions(header, host)
    } ?: return null
    val compiled = emitted(buffer, resource.start)
    val label = compiled?.target ?: layout?.label ?: return null
    val stride: Long
    val offsets: List<Long>
    if (compiled == null) {
        if (decorated || layout == null) return null
        val gpu = layout.record(fields.map { layout.numeric(it.first, rowMajor = false) ?: return null })
        stride = gpu.stride
        offsets = gpu.offsets
    } else {
        if (compiled.record.memberCount != fields.size) return null
        stride = compiled.record.stride
        offsets = fields.map { (type, token) ->
            compiled.record.member(token.text, type)?.offset?.toLong() ?: return null
        }
    }
    return buildList {
        fun check(token: CodeToken, value: HostValue?, actual: Long, member: String?) {
            if (value != null && value.bytes != actual) {
                add(LayoutMismatch(token, value.offset, host, buffer, label, member, value.bytes, actual, header))
            }
        }
        check(record, cpu.stride, stride, null)
        fields.forEachIndexed { i, (_, field) ->
            check(field, cpu.offsets[field.text], offsets[i], field.text)
        }
    }
}
