package slanglsp.editor.rendergraph

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import java.awt.Color
import java.awt.Graphics2D
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.colorOutput
import slanglsp.gpu.graph.FrameEdge
import slanglsp.highlighting.SlangSyntaxHighlighter
import slanglsp.language.directiveAwareTokens
import slanglsp.renderdoc.Binding

/** Resolve colors at paint time so cached declarations follow editor scheme changes. */
internal class CodeLine(
    code: String,
    val jump: SourceJump? = null,
    val type: CodeLine? = null,
    suffix: String = "",
    highlight: Boolean = jump != null,
) {
    val text = code + suffix
    private val spans = buildList {
        if (!highlight) {
            add(text to null)
            return@buildList
        }
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(code)
        while (true) {
            val type = lexer.tokenType ?: break
            add(lexer.tokenText to SlangSyntaxHighlighter.getTokenHighlights(type).firstOrNull())
            lexer.advance()
        }
        if (suffix.isNotEmpty()) add(suffix to null)
    }

    fun paint(g: Graphics2D, left: Int, baseline: Int, width: Int, foreground: Color, surface: Color, right: Boolean) {
        val scheme = EditorColorsManager.getInstance().globalScheme
        val textColor = foreground.readableOn(surface, foreground)
        val measured = g.fontMetrics
        val clipped = g.clipText(text, width)
        var x = left + if (right) width - measured.stringWidth(clipped) else 0
        var remaining = if (clipped == text) text.length else clipped.removeSuffix("...").length
        for ((token, key: TextAttributesKey?) in spans) {
            if (remaining <= 0) break
            val part = token.take(remaining)
            val tint = key?.let { scheme.getAttributes(it)?.foregroundColor }
            g.color = tint?.readableOn(surface, textColor) ?: textColor
            g.drawString(part, x, baseline)
            x += measured.stringWidth(part)
            remaining -= part.length
        }
        if (clipped != text) {
            g.color = textColor
            g.drawString("...", x, baseline)
        }
    }
}

internal class GraphCode(private val fragment: RuntimeFragment) {
    private val tokens = fragment.reviewSources.mapValues { (_, text) -> lazy { directiveAwareTokens(text).toList() } }
    // Projections are built in the background while the current inspector still resolves declarations.
    private val cache = ConcurrentHashMap<Pair<String, Int>, Optional<CodeLine>>()

    fun declaration(path: String, offset: Int): CodeLine? =
        cache.computeIfAbsent(path to offset) { Optional.ofNullable(resolve(path, offset)) }.orElse(null)

    private fun resolve(path: String, offset: Int): CodeLine? {
        val source = fragment.reviewSources[path] ?: return null
        val code = tokens.getValue(path).value
        val index = code.binarySearchBy(offset) { it.start }
        if (index < 0) return null
        var start = index
        while (start > 0 && index - start < 48 && code[start - 1].text !in setOf("{", "}", ";", "]")) start--
        val end = (index until minOf(index + 96, code.size)).firstOrNull { code[it].text in setOf(";", "{", "}") }
            ?: return null
        val stop = if (code[end].text == ";") code[end].end else code[end].start
        if (stop - code[start].start !in 1..512) return null
        val text = source.substring(code[start].start, stop).trim().replace(whitespace, " ")
        val prefix = source.substring(code[start].start, offset).trim().replace(whitespace, " ")
        val suffix = source.substring(code[index].end, stop).trimStart()
        val array = if (suffix.startsWith('[')) suffix.substringBefore(':').removeSuffix(";").replace(whitespace, "") else ""
        val jump = SourceJump(path, offset, code[index].text)
        return CodeLine(text, jump, prefix.takeIf(String::isNotBlank)?.let { CodeLine(it + array, jump) })
    }

    fun entry(key: String) = fragment.entries[key]?.let { declaration(it.path, it.offset) }

    fun port(edge: FrameEdge): CodeLine? {
        val access = edge.access
        fragment.declarations[access]?.let { site ->
            declaration(site.path, site.fact.offset)?.let { return it }
        }
        if (access.resource.startsWith("push:")) {
            val index = access.resource.substringAfter(':').toIntOrNull() ?: return null
            val block = fragment.byEvent[edge.operation.event]?.push?.getOrNull(index) ?: return null
            val site = fragment.pushDeclarations[block.shader to block.name] ?: return null
            return declaration(site.path, site.offset)
        }
        val shader = fragment.frame.shaders[access.shader] ?: return null
        if (access.evidence == "ColorTarget") {
            val output = shader.colorOutput(access)
            val signature = entry(access.shader)
            if (signature != null && output != null) {
                val semantic = returnTarget.find(signature.text)?.groupValues?.get(1)
                if (semantic != null && (semantic.toLongOrNull() ?: 0L) == output.slot) return signature
            }
            val type = output?.let { scalarType(it.type, it.components) }
            val target = access.bindingLabel()
            return reflected(type, output?.type.orEmpty(), output?.name.orEmpty(), target)
        }
        val binding = shader.binding(access) ?: return null
        return reflected(binding.reflectedType(), binding.resourceKind, binding.name)
    }

    private fun reflected(type: String?, fallback: String, name: String, semantic: String = ""): CodeLine? {
        val spelling = type ?: fallback
        val label = listOf(spelling, name, semantic).filter(String::isNotBlank).joinToString(" ")
        if (label.isEmpty()) return null
        val reflected = message("graph.reflected")
        val summary = if (spelling.isBlank()) CodeLine(reflected) else {
            CodeLine(spelling, suffix = " · $reflected", highlight = type != null)
        }
        return CodeLine("$label  ·  $reflected", type = summary)
    }
}

// SPIR-V reflects the scalar sampled by an image, even for a four-channel fetch.
// Only a verified source declaration can supply the original Slang generic argument.
internal fun Binding.reflectedType(): String? {
    if (resourceType.isBlank() || resourceType == "Unknown") return null
    if (resourceKind == "Buffer") {
        return if (resourceType.endsWith("StructuredBuffer") && record.isNotBlank()) "$resourceType<$record>" else resourceType
    }
    val shape = if (kind == "storage") "RW$resourceType" else resourceType
    val element = scalarType(scalar, columns) ?: return shape
    return "$shape<$element>"
}

private fun scalarType(scalar: String, columns: Int): String? {
    val name = when (scalar) {
        "Float", "Half", "Double", "UInt", "Bool" -> scalar.lowercase()
        "SInt" -> "int"
        else -> return null
    }
    return when (columns) {
        1 -> name
        in 2..4 -> "$name$columns"
        else -> null
    }
}

private val whitespace = Regex("\\s+")
private val returnTarget = Regex("""\)\s*:\s*SV_Target(\d*)$""", RegexOption.IGNORE_CASE)
