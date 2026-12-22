package slanglsp.editor.rendergraph

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.ColorUtil
import java.awt.Color
import java.awt.Graphics2D
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.binding
import slanglsp.gpu.graph.FrameEdge
import slanglsp.highlighting.SlangSyntaxHighlighter
import slanglsp.language.directiveAwareTokens

/** Tokenize once per scene. Resolve colors at paint time so scheme changes take effect immediately. */
internal class CodeLine(val text: String, val jump: SourceJump? = null, val typePrefix: String? = null) {
    private val spans = buildList {
        val lexer = SlangSyntaxHighlighter.highlightingLexer
        lexer.start(text)
        while (true) {
            val type = lexer.tokenType ?: break
            add(lexer.tokenText to SlangSyntaxHighlighter.getTokenHighlights(type).firstOrNull())
            lexer.advance()
        }
    }

    fun paint(g: Graphics2D, left: Int, baseline: Int, width: Int, foreground: Color, surface: Color, right: Boolean) {
        val scheme = EditorColorsManager.getInstance().globalScheme
        val measured = g.fontMetrics
        val clipped = g.clipText(text, width)
        var x = left + if (right) width - measured.stringWidth(clipped) else 0
        var remaining = if (clipped == text) text.length else clipped.removeSuffix("...").length
        for ((token, key: TextAttributesKey?) in spans) {
            if (remaining <= 0) break
            val part = token.take(remaining)
            val tint = key?.let { scheme.getAttributes(it)?.foregroundColor }
            g.color = when {
                tint == null -> foreground
                ColorUtil.calculateContrastRatio(tint, surface) >= 3.0 -> tint
                else -> ColorUtil.mix(tint, foreground, 0.6)
            }
            g.drawString(part, x, baseline)
            x += measured.stringWidth(part)
            remaining -= part.length
        }
        if (clipped != text) {
            g.color = foreground
            g.drawString("...", x, baseline)
        }
    }
}

internal class GraphCode(private val fragment: RuntimeFragment) {
    private val tokens = fragment.reviewSources.mapValues { (_, text) -> lazy { directiveAwareTokens(text).toList() } }
    private val cache = hashMapOf<Pair<String, Int>, CodeLine?>()

    fun declaration(path: String, offset: Int): CodeLine? = cache.getOrPut(path to offset) {
        val source = fragment.reviewSources[path] ?: return@getOrPut null
        val code = tokens.getValue(path).value
        val index = code.binarySearchBy(offset) { it.start }
        if (index < 0) return@getOrPut null
        var start = index
        while (start > 0 && index - start < 48 && code[start - 1].text !in setOf("{", "}", ";", "]")) start--
        val end = (index until minOf(index + 96, code.size)).firstOrNull { code[it].text in setOf(";", "{", "}") }
            ?: return@getOrPut null
        val stop = if (code[end].text == ";") code[end].end else code[end].start
        if (stop - code[start].start !in 1..512) return@getOrPut null
        val text = source.substring(code[start].start, stop).trim().replace(whitespace, " ")
        val prefix = source.substring(code[start].start, offset).trim().replace(whitespace, " ")
        CodeLine(text, SourceJump(path, offset, code[index].text), prefix.ifBlank { null })
    }

    fun entry(key: String): CodeLine? {
        val path = fragment.versions.matches[key]?.source ?: return null
        return declaration(path, fragment.entryOffsets[key] ?: return null)
    }

    fun port(edge: FrameEdge): CodeLine? {
        val access = edge.access
        fragment.declarations[access]?.let { site ->
            declaration(site.path, site.fact.offset)?.let { return it }
        }
        val block = fragment.byEvent[edge.operation.event]?.push?.getOrNull(
            access.resource.removePrefix("push:").toIntOrNull() ?: -1,
        )
        if (block != null && access.resource.startsWith("push:") && access.shader in fragment.entryOffsets) {
            val path = fragment.versions.matches[access.shader]?.source ?: return null
            val code = tokens[path]?.value ?: return null
            val name = code.indices.singleOrNull { i ->
                code[i].text == block.name && code.getOrNull(i - 4)?.text == "ConstantBuffer" &&
                    code[i - 3].text == "<" && code[i - 1].text == ">" &&
                    code.getOrNull(i + 1)?.text in setOf(";", ":")
            }
            if (name != null) return declaration(path, code[name].start)
        }
        val shader = fragment.versions.capture.analysis.shaders[access.shader] ?: return null
        val binding = shader.binding(access)
        val label = when {
            binding != null -> listOf(binding.resourceKind, binding.name).filter { it.isNotBlank() }.joinToString(" ")
            access.evidence == "ColorTarget" -> {
                val output = shader.outputs.singleOrNull { it.system == "ColorOutput" && it.slot == access.slot }
                val signature = entry(access.shader)
                if (signature != null && output != null) {
                    val semantic = returnTarget.find(signature.text)?.groupValues?.get(1)
                    if (semantic != null && (semantic.toLongOrNull() ?: 0L) == output.slot) return signature
                }
                val type = output?.type?.takeIf { it.isNotBlank() }?.let {
                    if (output.components > 1) "$it${output.components}" else it
                }
                listOfNotNull(type, output?.name, access.bindingLabel()).filter(String::isNotBlank).joinToString(" ")
            }
            else -> ""
        }
        return label.takeIf { it.isNotEmpty() }?.let { CodeLine("$it  ·  ${message("graph.reflected")}") }
    }
}

private val whitespace = Regex("\\s+")
private val returnTarget = Regex("""\)\s*:\s*SV_Target(\d*)$""", RegexOption.IGNORE_CASE)
