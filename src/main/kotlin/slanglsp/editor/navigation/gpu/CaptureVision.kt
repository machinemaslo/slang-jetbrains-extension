package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.CodeInsightBundle
import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.settings.PlatformCodeVisionIds
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.SlangBundle.message
import slanglsp.editor.inspections.packing.PackingFile
import slanglsp.editor.navigation.DeclarationCounts
import slanglsp.editor.navigation.USAGE_SEARCH_LIMIT
import slanglsp.editor.navigation.UsageNavigationTarget
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isAsciiIdentifier

private const val GROUP = "slang.gpu.capture"

/** Conservative local fallback while waiting for the language server or when references are unsupported. */
private fun localUsageCounts(file: PsiFile): Map<Int, Int> = CachedValuesManager.getCachedValue(file) {
    val tokens = directiveAwareTokens(file.viewProvider.contents).toList()
    val declarations = ShaderDeclarations(tokens)
    val counts = mutableMapOf<Int, Int>()
    if (tokens.none { it.type === SlangLexer.DIRECTIVE }) {
        val bindings = declarations.resources.mapNotNull { declarations.unique(it.name) }.associateBy { it.name }
        val records = PackingFile(file.viewProvider.contents).records.groupBy { it.name.text }
        val fields = mutableMapOf<Pair<String, String>, Int>()
        for ((type, candidates) in records) {
            val record = candidates.singleOrNull() ?: continue
            for (member in record.members) {
                val name = file.findElementAt(member.offset)?.text ?: continue
                fields[type to name] = member.offset
            }
        }
        val owners = bindings.mapValues { it.value.argument }.toMutableMap()
        val uncertain = mutableSetOf<String>()
        val globals = bindings.mapValues { it.value.offset }.toMutableMap()
        var braces = 0
        var parentheses = 0
        var brackets = 0
        var initializer = false
        for ((index, token) in tokens.withIndex()) {
            when (token.text) {
                "{" -> braces++
                "}" -> braces--
                "(" -> parentheses++
                ")" -> parentheses--
                "[" -> brackets++
                "]" -> brackets--
                ";" -> initializer = false
                "=" -> if (braces == 0 && parentheses == 0 && brackets == 0) initializer = true
            }
            if (braces != 0 || parentheses != 0 || brackets != 0 || initializer || !token.text.isAsciiIdentifier()) continue
            val previous = tokens.getOrNull(index - 1)?.text ?: continue
            val next = tokens.getOrNull(index + 1)?.text
            if (previous !in setOf("struct", "interface", "class", "enum") &&
                (next !in setOf(";", "=", "(", ":", "[") || !previous.isAsciiIdentifier() ||
                    previous in setOf("import", "module", "namespace", "using", "return"))) continue
            val prior = globals.put(token.text, token.start)
            if (prior != null && prior != token.start) uncertain.add(token.text)
        }
        // A local record can be the receiver too, e.g. Tile tile = tiles[0]; tile.tint.
        for ((index, token) in tokens.withIndex()) {
            if (token.text !in records) continue
            val name = tokens.getOrNull(index + 1)?.text ?: continue
            if (!name.isAsciiIdentifier()) continue
            if (name in owners) uncertain.add(name)
            owners[name] = token.text
        }
        val subscripts = mutableMapOf<Int, Int>()
        val openings = ArrayDeque<Int>()
        val references = mutableListOf<Int>()
        for ((index, token) in tokens.withIndex()) {
            when (token.text) {
                "[" -> openings.addLast(index)
                "]" -> openings.removeLastOrNull()?.let { subscripts[it] = index }
            }
            if (token.text !in owners && token.text !in globals) continue
            val previous = tokens.getOrNull(index - 1)?.text
            if (token.start == globals[token.text] || previous == "." || previous == owners[token.text]) continue
            // A parameter or local declaration can shadow this binding. Avoid a speculative count.
            // A receiver in `color * tile.tint` cannot be a pointer declaration.
            if (tokens.getOrNull(index + 1)?.text != "." &&
                (previous in setOf(">", ":", "*", "&", "]") ||
                    previous != null && previous.isAsciiIdentifier() && previous != "return")
            ) {
                uncertain.add(token.text)
            } else {
                references.add(index)
            }
        }
        fun count(offset: Int) {
            counts[offset] = counts.getOrDefault(offset, 0) + 1
        }
        for (index in references) {
            val name = tokens[index].text
            if (name in uncertain) continue
            globals[name]?.let(::count)
            val owner = owners[name] ?: continue
            var next = index + 1
            while (next in subscripts) next = subscripts.getValue(next) + 1
            if (tokens.getOrNull(next)?.text != ".") continue
            val field = tokens.getOrNull(next + 1)?.text ?: continue
            fields[owner to field]?.let(::count)
        }
    }
    CachedValueProvider.Result.create(counts, file)
}

internal class VisionSettings : CodeVisionGroupSettingProvider {
    override val groupId = GROUP
    override val groupName get() = message("vision.name")
    override val description get() = message("vision.description")
}

internal class UsageVision : CaptureVision("usage")
internal class PreviewVision : CaptureVision("preview")

internal abstract class CaptureVision(private val kind: String) : DaemonBoundCodeVisionProvider {
    override val id = "$GROUP.$kind"
    override val groupId = if (kind == "usage") PlatformCodeVisionIds.USAGES.key else GROUP
    override val name get() = if (kind == "usage") CodeInsightBundle.message("settings.inlay.hints.usages") else message("vision.name")
    override val defaultAnchor = if (kind == "usage") CodeVisionAnchorKind.Right else CodeVisionAnchorKind.Top
    override val relativeOrderings = emptyList<CodeVisionRelativeOrdering>()

    override fun computeForEditor(editor: Editor, file: PsiFile): List<Pair<TextRange, CodeVisionEntry>> {
        if (file.language !== SlangLanguage.INSTANCE) return emptyList()
        val path = file.virtualFile?.path ?: return emptyList()
        val document = editor.document
        val stamp = document.modificationStamp
        val result = mutableListOf<Pair<TextRange, CodeVisionEntry>>()
        val index = if (kind == "usage") null else file.project.service<RuntimeIndex>()
        val snapshot = index?.snapshot
        val rows = snapshot?.files?.get(path)
        fun hint(offset: Int, text: String, click: (Editor) -> Unit) {
            if (offset !in 0 until document.textLength) return
            var line = document.getLineNumber(offset)
            // Include the contiguous shader attributes above a declaration.
            val first = if (kind == "usage") line else maxOf(0, line - 8)
            while (line > first) {
                val previous = document.getLineStartOffset(line - 1)
                val end = document.getLineEndOffset(line - 1)
                if (end - previous > 256 || !document.charsSequence.subSequence(previous, end).trimStart().startsWith("[")) break
                line--
            }
            var start = document.getLineStartOffset(line)
            while (start < offset && document.charsSequence[start].isWhitespace()) start++
            val range = TextRange(start, file.findElementAt(offset)?.textRange?.endOffset ?: return)
            result.add(range to ClickableTextCodeVisionEntry(text, id, { _, target ->
                if (!target.isDisposed && target.document.modificationStamp == stamp && index?.file(path) === rows) click(target)
            }))
        }
        fun choices(offset: Int) = captureChoices(file, offset)
        if (kind == "usage") {
            val counts = file.project.service<DeclarationCounts>().resolved(file, document) ?: localUsageCounts(file)
            for ((offset, count) in counts) {
                if (count <= 0) continue
                val variable = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: continue
                val label = when (count) {
                    1 -> message("vision.usage.single")
                    Int.MAX_VALUE -> message("vision.usage.limit", USAGE_SEARCH_LIMIT)
                    else -> message("vision.usage.count", count)
                }
                hint(offset, label) { target ->
                    if (variable.isValid) UsageNavigationTarget(variable, target).navigate(true)
                }
            }
            return result
        }
        if (rows == null) return result
        for (offset in rows.previews) {
            if (offset !in rows.invocations) continue
            hint(offset, message("vision.preview")) { target -> openPreview(target, choices(offset), path, offset) }
        }
        return result
    }
}
