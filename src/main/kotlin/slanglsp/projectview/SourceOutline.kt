package slanglsp.projectview

import com.intellij.icons.AllIcons
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import javax.swing.Icon
import slanglsp.build.ShaderTargets
import slanglsp.build.discoveryTracker
import slanglsp.editor.navigation.FunctionRedeclarations
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.language.CodeToken
import slanglsp.language.NodeIcons
import slanglsp.language.ShaderEntryPoint
import slanglsp.language.SlangLexer
import slanglsp.language.SourceDeclarations
import slanglsp.language.isSlangIdentifierToken
import slanglsp.language.shaderDeclarationModifiers

internal data class OutlineItem(
    val name: CodeToken,
    val range: TextRange,
    val icon: Icon,
    val label: String = name.text,
    val detail: String? = null,
    val children: List<OutlineItem> = emptyList(),
)

/** Only the Structure view needs the full outline. Retain names and ranges, never the token stream. */
internal fun sourceOutline(file: PsiFile): List<OutlineItem> = CachedValuesManager.getCachedValue(file) {
    val scanner = OutlineScanner(file.viewProvider.contents, ShaderTargets.entries(file))
    CachedValueProvider.Result.create(scanner.declarations(), file, discoveryTracker(file.project))
}

private class OutlineScanner(private val text: CharSequence, entries: List<ShaderEntryPoint>) {
    private val tokens = SourceDeclarations(text).tokens().toList()
    private val functions = FunctionRedeclarations.Scanner(tokens, indexHeaders = false)
    private val resources = ShaderDeclarations(tokens).resources.associateBy { it.offset }
    private val shaders = entries.associateBy { it.offset }

    private fun word(index: Int): String? = tokens.getOrNull(index)?.text

    fun declarations(start: Int = 0, end: Int = tokens.size, depth: Int = 0): List<OutlineItem> = buildList {
        var first = start
        while (first < end) {
            ProgressManager.checkCanceled()
            var boundary = first
            while (boundary < end) {
                when (tokens[boundary].type) {
                    SlangLexer.LBRACE, SlangLexer.RBRACE, SlangLexer.SEMICOLON, SlangLexer.DIRECTIVE -> break
                    SlangLexer.LBRACKET, SlangLexer.LPAREN -> boundary = functions.closingToken(boundary) ?: boundary
                }
                boundary++
            }
            val body = word(boundary) == "{"
            val last = if (body) functions.closingToken(boundary) ?: end else boundary
            if (first < boundary) {
                val range = TextRange(tokens[first].start, tokens.getOrNull(last)?.end ?: text.length)
                declaration(first, boundary, last, range, depth)?.let(::add)
            }
            first = last + 1
        }
    }

    private fun declaration(first: Int, end: Int, last: Int, range: TextRange, depth: Int): OutlineItem? {
        var head = first
        while (head < end) {
            when (word(head)) {
                "[" -> head = functions.closingToken(head) ?: return null
                in modifiers -> Unit
                else -> break
            }
            head++
        }
        if (head >= end) return null
        val keyword = tokens[head].text
        val typeIcon = when (keyword) {
            "namespace" -> AllIcons.Nodes.Module
            "struct" -> NodeIcons.struct
            "class" -> AllIcons.Nodes.Class
            "interface" -> AllIcons.Nodes.Interface
            "enum" -> AllIcons.Nodes.Enum
            "extension" -> AllIcons.Nodes.Type
            "typealias", "typedef", "associatedtype" -> AllIcons.Nodes.Alias
            "cbuffer", "tbuffer" -> AllIcons.Nodes.Variable
            else -> null
        }
        if (typeIcon != null) {
            val name = when (keyword) {
                "enum" if word(head + 1) == "class" -> head + 2
                "typedef" -> end - 1
                else -> head + 1
            }
            if (name !in head + 1 until end || !tokens[name].type.isSlangIdentifierToken()) return null
            val children = if (keyword in containers && last > end && depth < MAX_DEPTH) {
                declarations(end + 1, last, depth + 1)
            } else {
                emptyList()
            }
            return OutlineItem(tokens[name], range, typeIcon, detail = keyword, children = children)
        }

        for (index in head until end) {
            val token = tokens[index]
            shaders[token.start]?.let { return OutlineItem(token, range, NodeIcons.stage(it.stages), it.label) }
            if (token.text == "=") break
            if (token.text == "(") {
                val name = functionName(head, index)
                if (name != null && functions.at(name.start) != null) {
                    val close = functions.closingToken(index) ?: return null
                    val label = name.text + compact(name.end, tokens[close].end)
                    return OutlineItem(name, range, AllIcons.Nodes.Function, label)
                }
                break
            }
        }
        return resource(head, end, range)
    }

    private fun functionName(head: Int, open: Int): CodeToken? {
        var index = open - 1
        if (word(index) == ">") {
            var angles = 1
            while (--index >= head) {
                when (word(index)) {
                    ">" -> angles++
                    "<" -> if (--angles == 0) break
                }
            }
            index--
        }
        return tokens.getOrNull(index)?.takeIf { index >= head }
    }

    private fun resource(head: Int, end: Int, range: TextRange): OutlineItem? {
        // The reflection reader recognizes register and Vulkan bindings. Also show unbound
        // parameter blocks, resource arrays, nested generic types and `var name: Type`.
        val named = word(head) == "var" || word(head) == "let"
        val type = if (named && word(head + 2) == ":") head + 3 else head
        if (type >= end) return null
        var after = type + 1
        if (word(after) == "<") {
            var angles = 1
            while (++after < end) {
                when (word(after)) {
                    "<" -> angles++
                    ">" -> if (--angles == 0) break
                }
            }
            after++
        }
        val index = if (named) head + 1 else after
        if (index >= end || after > end || word(index + 1) == "(") return null
        val name = tokens[index]
        if (!name.type.isSlangIdentifierToken()) return null
        if (name.start !in resources && !resourceType.matches(tokens[type].text)) return null
        val detail = compact(tokens[type].start, tokens[after - 1].end)
        return OutlineItem(name, range, AllIcons.Nodes.Variable, detail = detail)
    }

    private fun compact(start: Int, end: Int): String {
        val limit = minOf(end, start + MAX_DETAIL)
        val snippet = text.subSequence(start, limit).toString().trim().replace(whitespace, " ")
        return if (limit == end) snippet else "$snippet…"
    }
}

private const val MAX_DEPTH = 64
private const val MAX_DETAIL = 120
private val whitespace = Regex("""\s+""")
private val modifiers = shaderDeclarationModifiers + setOf("open", "sealed", "noncopyable", "mutating", "nonmutating")
private val containers = setOf("namespace", "struct", "class", "interface", "extension")
private val resourceType = Regex(
    """(?:RW|RasterizerOrdered|Append|Consume)?(?:StructuredBuffer|ByteAddressBuffer|Buffer|Texture\w*)""" +
        """|ConstantBuffer|ParameterBlock|Sampler\w*|RaytracingAccelerationStructure|SubpassInput\w*""",
)
