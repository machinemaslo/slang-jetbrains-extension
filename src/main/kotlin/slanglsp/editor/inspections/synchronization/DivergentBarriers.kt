package slanglsp.editor.inspections.synchronization

import com.intellij.openapi.progress.ProgressManager
import slanglsp.language.CodeToken
import slanglsp.language.DelimiterPairs
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.SourceDeclarations
import slanglsp.language.isAsciiIdentifier

internal const val MAX_SOURCE_LENGTH = 512 * 1024
private const val MAX_TOKENS = 40_000
private val barriers = setOf(
    "GroupMemoryBarrierWithGroupSync",
    "DeviceMemoryBarrierWithGroupSync",
    "AllMemoryBarrierWithGroupSync",
)
private val externalBindings = setOf("import", "__include", "implementing", "using")
private val functionModifiers = setOf("public", "export", "static", "internal")
private val inputModifiers = setOf("in", "const")

internal data class DivergentBarrier(val offset: Int, val semantic: String)

internal fun divergentBarriers(source: CharSequence): List<DivergentBarrier> {
    if (source.length > MAX_SOURCE_LENGTH || "MemoryBarrierWithGroupSync" !in source) return emptyList()
    val directives = PreprocessorDirectives.scan(source).completeDirectives ?: return emptyList()
    val tokens = SourceDeclarations(source, directives).tokens().take(MAX_TOKENS + 1).toList()
    if (tokens.size > MAX_TOKENS) return emptyList()

    // Known dead branches are already masked. Includes can redefine even a parameter
    // name, and imported declarations can hide a built-in anywhere in the file.
    if (tokens.any { it.type === SlangLexer.DIRECTIVE || it.text in externalBindings }) return emptyList()
    return GroupSyncScan(tokens).find()
}

private class GroupSyncScan(private val tokens: List<CodeToken>) {
    private val pairs = DelimiterPairs(tokens.size, { tokens[it].type })
    private val findings = mutableListOf<DivergentBarrier>()
    private val visibleBarriers = barriers.toMutableSet()

    private fun text(index: Int) = tokens.getOrNull(index)?.text

    fun find(): List<DivergentBarrier> {
        // A same-file declaration or alias makes the built-in identity uncertain.
        for ((i, token) in tokens.withIndex()) {
            if (token.text !in barriers) continue
            if (!isCallStatement(i)) {
                visibleBarriers.remove(token.text)
            }
        }

        var start = 0
        var i = 0
        while (i < tokens.size) {
            ProgressManager.checkCanceled()
            when (text(i)) {
                ";" -> start = i + 1
                "{" -> {
                    val end = pairs.closing(i) ?: break
                    inspectFunction(start, i, end)
                    i = end
                    start = end + 1
                }
                "}" -> break
            }
            i++
        }
        return findings
    }

    private fun isCallStatement(index: Int): Boolean {
        if (text(index + 1) != "(" || text(index + 2) != ")" || text(index + 3) != ";") return false
        return when (text(index - 1)) {
            "{", ";", "}", "else", ".", ":" -> true
            ")" -> pairs.opening(index - 1)?.let { text(it - 1) == "if" } == true
            else -> false
        }
    }

    private fun inspectFunction(start: Int, body: Int, end: Int) {
        if (text(body - 1) != ")") return
        val params = pairs.opening(body - 1) ?: return
        var i = start
        var compute = false
        var dimensions: List<Int>? = null
        while (text(i) == "[") {
            val close = pairs.closing(i) ?: return
            when (text(i + 1)) {
                "shader" -> {
                    if (compute || close != i + 5 || text(i + 2) != "(" ||
                        text(i + 3) != "\"compute\"" || text(i + 4) != ")") return
                    compute = true
                }
                "numthreads" -> {
                    if (dimensions != null || close != i + 9 || text(i + 2) != "(" ||
                        text(i + 4) != "," || text(i + 6) != "," || text(i + 8) != ")") return
                    dimensions = listOf(3, 5, 7).map { offset ->
                        literal(i + offset)?.takeIf { it in 1..1024 } ?: return
                    }
                }
                else -> return
            }
            i = close + 1
        }
        if (!compute) return
        val size = dimensions ?: return
        while (text(i) in functionModifiers) i++
        if (params != i + 2 || (text(i) != "void" && text(i) != "func")) return

        val inputs = mutableMapOf<String, String>()
        i = params + 1
        while (i < body - 1) {
            while (text(i) in inputModifiers) i++
            val name = text(i + 1) ?: return
            if (!name.isAsciiIdentifier() || text(i + 2) != ":") return
            val semantic = text(i + 3) ?: return
            val expectedType = when (semantic.uppercase()) {
                "SV_GROUPINDEX" -> "uint"
                "SV_GROUPTHREADID", "SV_DISPATCHTHREADID", "SV_GROUPID" -> "uint3"
                else -> return
            }
            if (text(i) != expectedType) return
            if (inputs.put(name, semantic) != null) return
            i += 4
            if (i == body - 1) break
            if (text(i++) != ",") return
        }

        // Only inspect direct statements. An earlier use outside a recognized comparison
        // might rebind the parameter or pass it by reference, so retire that input.
        i = body + 1
        while (i < end && inputs.isNotEmpty()) {
            ProgressManager.checkCanceled()
            if (text(i) == "if" && text(i + 1) == "(") {
                val close = pairs.closing(i + 1) ?: return
                val semantic = comparison(i + 2, close, inputs, size)
                if (semantic == null) {
                    for (j in i + 2 until close) inputs.remove(text(j))
                }
                i = branch(close + 1, end, semantic, inputs) ?: return
                if (text(i) == "else") i = branch(i + 1, end, semantic, inputs) ?: return
            } else {
                i = statement(i, end, null, inputs) ?: return
            }
        }
    }

    private fun branch(start: Int, end: Int, semantic: String?, inputs: MutableMap<String, String>): Int? {
        if (text(start) != "{") return statement(start, end, semantic, inputs)
        val close = pairs.closing(start) ?: return null
        var i = start + 1
        while (i < close) {
            i = statement(i, close, semantic, inputs) ?: return null
        }
        return close + 1
    }

    private fun statement(start: Int, end: Int, semantic: String?, inputs: MutableMap<String, String>): Int? {
        for (i in start until end) {
            when (val word = text(i)) {
                "{", "}", "if", "for", "while", "do", "switch", "return", "discard", "break", "continue" -> return null
                ";" -> {
                    if (semantic != null && i == start + 3 && text(start) in visibleBarriers) {
                        findings.add(DivergentBarrier(tokens[start].start, semantic))
                    }
                    return i + 1
                }
                else -> inputs.remove(word)
            }
        }
        return null
    }

    private fun literal(index: Int): Int? {
        val digits = text(index)?.removeSuffix("U")?.removeSuffix("u") ?: return null
        if (digits.length > 1 && digits.startsWith('0')) return null
        return digits.toIntOrNull()
    }

    private fun comparison(start: Int, end: Int, inputs: Map<String, String>, size: List<Int>): String? {
        if (end - start !in 3..6) return null
        val semantic = inputs[text(start)] ?: return null
        var operator = start + 1
        val kind = semantic.uppercase()
        val extent = when (kind) {
            "SV_GROUPINDEX" -> size[0] * size[1] * size[2]
            "SV_GROUPTHREADID", "SV_DISPATCHTHREADID" -> {
                if (text(start + 1) != ".") return null
                val axis = text(start + 2)?.singleOrNull() ?: return null
                operator += 2
                size.getOrNull("xyz".indexOf(axis)) ?: return null
            }
            else -> return null
        }
        if (extent == 1 || end - operator !in 2..3) return null
        val value = literal(end - 1) ?: return null
        val op = if (end - operator == 3 && tokens[operator].end == tokens[operator + 1].start) {
            text(operator) + text(operator + 1)
        } else if (end - operator == 2) {
            text(operator)
        } else return null

        // For dispatch IDs a threshold on a group boundary is uniform in every group.
        val dispatch = kind == "SV_DISPATCHTHREADID"
        val splits = when (op) {
            "==", "!=" -> dispatch || value < extent
            "<", ">=" -> if (dispatch) value % extent != 0 else value in 1 until extent
            "<=", ">" -> if (dispatch) value % extent != extent - 1 else value < extent - 1
            else -> false
        }
        return semantic.takeIf { splits }
    }
}
