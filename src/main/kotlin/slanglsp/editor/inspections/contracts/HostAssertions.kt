package slanglsp.editor.inspections.contracts

import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens

internal const val MAX_HEADER_SIZE = 128 * 1024
private val allowedDirective = Regex("""#[ \t]*(?:include[ \t]*(?:<[^>\n]+>|"[^"\n]+")|pragma[ \t]+once)[ \t\r]*""")

/** Only unconditional, file-scope assertions. Never evaluate C++ expressions or follow includes. */
internal fun hostAssertions(source: CharSequence, host: String): HostLayout? {
    if (source.length > MAX_HEADER_SIZE || "static_assert" !in source || "\\\n" in source ||
        "\\\r" in source || "R\"" in source
    ) return null
    val tokens = mutableListOf<CodeToken>()
    val assertions = mutableListOf<Int>()
    var depth = 0
    for (token in sourceTokens(source, skipDirectiveBodies = true)) {
        if (tokens.size >= 16384) return null
        if (token.type === SlangLexer.DIRECTIVE) {
            val end = source.indexOf('\n', token.start).takeIf { it >= 0 } ?: source.length
            if (!allowedDirective.matches(source.subSequence(token.start, end))) return null
            continue
        }
        when (token.text) {
            "{" -> depth++
            "}" -> if (--depth < 0) return null
            "static_assert" -> if (depth == 0) {
                if (assertions.size >= 256) return null
                if (tokens.isEmpty() || tokens.last().text in setOf(";", "}")) assertions.add(tokens.size)
            }
        }
        tokens.add(token)
    }
    if (depth != 0) return null
    val type = host.split("::")
    val table by lazy { generatedOffsets(tokens, host) }
    var stride: HostValue? = null
    val offsets = mutableMapOf<String, HostValue>()
    for (index in assertions) {
        val input = HeaderCursor(tokens, index + 1)
        if (!input.take("(")) continue
        val size = input.take("sizeof")
        if (!size && !input.take("offsetof")) continue
        if (!input.take("(") || !input.take(type.first())) continue
        if ((1 until type.size).any { !input.operator("::") || !input.take(type[it]) }) continue
        val member = if (size) null else {
            if (!input.take(",")) continue
            input.next()?.text?.takeIf { it.isAsciiIdentifier() } ?: continue
        }
        if (!input.take(")") || !input.operator("==")) continue
        val value = if (!size && input.take(host)) {
            if (!input.operator("::") || !input.take("fieldOffsets", "[")) continue
            val slot = input.number()?.bytes?.toInt() ?: continue
            if (!input.take("]")) continue
            table?.getOrNull(slot) ?: continue
        } else {
            input.number() ?: continue
        }
        if (input.take(",")) {
            val message = input.next() ?: continue
            if (message.type !== SlangLexer.STRING || !message.text.startsWith('"') || !message.text.endsWith('"')) continue
        }
        if (!input.take(")", ";")) continue
        if (member == null) {
            if (stride != null) return null
            stride = value
        } else if (offsets.put(member, value) != null || offsets.size > 64) return null
    }
    if (stride == null && offsets.isEmpty()) return null
    return HostLayout(stride, offsets).takeIf { it.valid() }
}

private class HeaderCursor(private val tokens: List<CodeToken>, private var pos: Int) {
    fun next() = tokens.getOrNull(pos++)

    fun take(vararg words: String): Boolean {
        if (words.indices.any { tokens.getOrNull(pos + it)?.text != words[it] }) return false
        pos += words.size
        return true
    }

    fun operator(spelling: String): Boolean {
        val first = next() ?: return false
        val second = next() ?: return false
        return first.end == second.start && first.text + second.text == spelling
    }

    fun number(): HostValue? {
        val token = next()?.takeIf { layoutDecimal.matches(it.text) } ?: return null
        return HostValue(token.text.toLong(), token.start)
    }
}

/** Exact struct and constexpr array emitted by playground-clion/reflection/GenerateBindings.cpp. */
private fun generatedOffsets(tokens: List<CodeToken>, host: String): List<HostValue>? {
    var result: List<HostValue>? = null
    var depth = 0
    for ((index, token) in tokens.withIndex()) {
        when (token.text) {
            "{" -> depth++
            "}" -> depth--
            "struct" -> if (depth == 0) {
                val input = HeaderCursor(tokens, index + 1)
                if (!input.take("alignas", "(") || input.number() == null || !input.take(")", host, "{")) continue
                if (result != null) return null
                var fields = 0
                while (input.take("float")) {
                    if (input.next()?.text?.isAsciiIdentifier() != true || !input.take(";") || ++fields > 64) return null
                }
                if (!input.take("static", "constexpr", "std") || !input.operator("::") ||
                    !input.take("size_t", "fieldOffsets", "[", "]", "=", "{")
                ) return null
                result = List(fields) {
                    val value = input.number() ?: return null
                    if (!input.take(",")) return null
                    value
                }
                if (!input.take("}", ";", "}", ";")) return null
            }
        }
    }
    return result
}
