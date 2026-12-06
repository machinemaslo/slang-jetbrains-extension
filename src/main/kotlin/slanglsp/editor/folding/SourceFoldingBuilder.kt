package slanglsp.editor.folding

import com.intellij.lang.ASTNode
import com.intellij.lang.folding.CustomFoldingBuilder
import com.intellij.lang.folding.CustomFoldingProvider
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.TokenType
import slanglsp.language.Directive
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.SlangLexer

private val MODULE_PATH = Regex("""[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*""")

/** Source folding is independent of which Slang configuration is active. */
internal class SourceFoldingBuilder : CustomFoldingBuilder() {
    override fun buildLanguageFoldRegions(
        descriptors: MutableList<FoldingDescriptor>,
        root: PsiElement,
        document: Document,
        quick: Boolean,
    ) {
        val stamp = document.modificationStamp
        val text = document.immutableCharSequence
        if (document.modificationStamp != stamp) return
        val directives = PreprocessorDirectives.scan(document, stamp, text).directives
        Collector(document, text, descriptors).collect(root.node, directives.iterator())
    }

    override fun isCustomFoldingCandidate(node: ASTNode): Boolean =
        node.elementType == SlangLexer.COMMENT ||
            (node.elementType == SlangLexer.BLOCK_COMMENT && '\n' !in node.chars)

    override fun getLanguagePlaceholderText(node: ASTNode, range: TextRange): String = "..."

    override fun isRegionCollapsedByDefault(node: ASTNode): Boolean = false

    private class Collector(
        private val document: Document,
        private val text: CharSequence,
        private val folds: MutableList<FoldingDescriptor>,
    ) {
        private val conditionals = ArrayDeque<Conditional>()
        private val rootBraces = Braces()
        private val braces: Braces get() = conditionals.lastOrNull()?.braces ?: rootBraces
        private var run: Run? = null

        fun collect(root: ASTNode, directives: Iterator<Directive>) {
            var directive = directives.nextOrNull()
            var skipUntil = 0
            var node = root.firstChildNode
            while (node != null) {
                ProgressManager.checkCanceled()
                val next = node.treeNext
                val start = node.startOffset
                val end = start + node.textLength
                while (directive != null && directive.hash < end) {
                    onDirective(directive, node)
                    skipUntil = directive.end
                    directive = directives.nextOrNull()
                }
                if (start >= skipUntil && node.elementType != TokenType.WHITE_SPACE) {
                    skipUntil = onToken(node, start, end)
                }
                node = next
            }
            finishRun()
        }

        private fun onDirective(directive: Directive, node: ASTNode) {
            if (directive.name == "include") {
                addToRun(node, "#include", directive.hash, beforeLineBreak(directive.end))
                return
            }
            finishRun()
            when (directive.name) {
                "if", "ifdef", "ifndef" -> conditionals.addLast(Conditional(Arm(node, directive.end)))
                "elif", "else", "endif" -> {
                    val group = conditionals.lastOrNull()
                    if (group == null) {
                        braces.invalidate()
                        return
                    }
                    val arm = group.arm
                    val end = beforeLineBreak(directive.start)
                    if (end > arm.bodyStart && text.subSequence(arm.bodyStart, end).any { !it.isWhitespace() }) {
                        // Fold from the directive's final newline so even a one-line body has a gutter mark.
                        // Keep the newline before the next directive outside the range.
                        val start = beforeLineBreak(arm.bodyStart)
                        group.folds.add(descriptor(arm.node, start, end, " ..."))
                    }
                    group.unbalanced = group.unbalanced || group.braces.unbalanced || group.braces.open.isNotEmpty()
                    if (directive.name == "endif") {
                        conditionals.removeLast()
                        if (!group.invalid) folds.addAll(group.folds)
                        // An unmatched brace in any arm could pair with a brace outside the group.
                        if (group.unbalanced || group.invalid) braces.invalidate()
                    } else {
                        group.invalid = group.invalid || group.seenElse
                        group.seenElse = group.seenElse || directive.name == "else"
                        group.arm = Arm(node, directive.end)
                        group.braces = Braces()
                    }
                }
            }
        }

        private fun onToken(node: ASTNode, start: Int, end: Int): Int {
            if (node.elementType == SlangLexer.COMMENT && atLineStart(start) &&
                !isCustomRegionElement(node.psi) && !node.isRegionMarker()) {
                addToRun(node, "//", start, end)
                return end
            }
            if (node.elementType == SlangLexer.KEYWORD) {
                val chars = node.chars
                val keyword = when {
                    chars.contentEquals("import") -> "import"
                    chars.contentEquals("__include") -> "__include"
                    chars.contentEquals("__exported") -> "__exported import"
                    else -> null
                }
                if (keyword != null && atLineStart(start)) {
                    val last = moduleStatementEnd(node, keyword)
                    if (last != null) {
                        val statementEnd = withTrailingComment(last)
                        addToRun(node, keyword, start, statementEnd)
                        return statementEnd
                    }
                }
            }
            finishRun()
            when (node.elementType) {
                SlangLexer.LBRACE -> braces.open.addLast(node)
                SlangLexer.RBRACE -> {
                    val opening = braces.open.removeLastOrNull()
                    if (opening == null) braces.unbalanced = true
                    else addMultiline(opening, opening.startOffset, end, "{...}")
                }
                SlangLexer.BLOCK_COMMENT -> {
                    val placeholder = when {
                        node.chars.startsWith("/**") -> "/**...*/"
                        node.chars.startsWith("/*!") -> "/*!...*/"
                        else -> "/*...*/"
                    }
                    addMultiline(node, start, end, placeholder)
                }
            }
            return end
        }

        private fun moduleStatementEnd(node: ASTNode, keyword: String): ASTNode? {
            val command = if (keyword == "__exported import") {
                node.nextNonSpace()?.takeIf { it.chars.contentEquals("import") } ?: return null
            } else {
                node
            }
            var path = command.nextNonSpace() ?: return null
            if (path.elementType == SlangLexer.STRING && path.text.startsWith('"')) {
                return path.nextNonSpace()?.takeIf { it.elementType == SlangLexer.SEMICOLON }
            }
            while (MODULE_PATH.matches(path.chars)) {
                val separator = path.nextNonSpace() ?: return null
                if (separator.elementType == SlangLexer.SEMICOLON) return separator
                if (separator.elementType != SlangLexer.DOT) return null
                path = separator.nextNonSpace() ?: return null
            }
            return null
        }

        private fun withTrailingComment(node: ASTNode): Int {
            val end = node.startOffset + node.textLength
            val comment = node.nextNonSpace() ?: return end
            return if (comment.elementType == SlangLexer.COMMENT && line(comment.startOffset) == line(end - 1) &&
                !comment.isRegionMarker()) comment.startOffset + comment.textLength else end
        }

        private fun addToRun(node: ASTNode, kind: String, start: Int, end: Int) {
            val current = run
            if (current != null && current.kind == kind && line(current.end - 1) + 1 == line(start)) {
                current.end = end
                current.count++
            } else {
                finishRun()
                run = Run(node, kind, start, end)
            }
        }

        private fun finishRun() {
            val current = run ?: return
            if (current.count > 1 || current.kind == "//") {
                addMultiline(current.node, current.start, current.end, "${current.kind} ...")
            }
            run = null
        }

        private fun addMultiline(node: ASTNode, start: Int, end: Int, placeholder: String) {
            if (line(start) < line(end - 1)) folds.add(descriptor(node, start, end, placeholder))
        }

        private fun descriptor(node: ASTNode, start: Int, end: Int, placeholder: String) =
            FoldingDescriptor(node, TextRange(start, end), null, placeholder)

        private fun line(offset: Int) = document.getLineNumber(offset)

        private fun beforeLineBreak(offset: Int) = if (text.getOrNull(offset - 1) == '\n') offset - 1 else offset

        private fun atLineStart(start: Int): Boolean {
            val lineStart = document.getLineStartOffset(line(start))
            return (lineStart until start).all { text[it] == ' ' || text[it] == '\t' }
        }

        private fun ASTNode.isRegionMarker(): Boolean {
            // The platform records only paired markers from the selected provider.
            val comment = text
            return CustomFoldingProvider.getAllProviders().any {
                it.isCustomRegionStart(comment) || it.isCustomRegionEnd(comment)
            }
        }

        private fun ASTNode.nextNonSpace(): ASTNode? {
            var next = treeNext
            while (next?.elementType == TokenType.WHITE_SPACE) next = next.treeNext
            return next
        }

        private fun <T> Iterator<T>.nextOrNull(): T? = if (hasNext()) next() else null
    }

    private class Braces {
        val open = ArrayDeque<ASTNode>()
        var unbalanced = false

        fun invalidate() {
            open.clear()
            unbalanced = true
        }
    }

    private class Conditional(var arm: Arm) {
        val folds = mutableListOf<FoldingDescriptor>()
        var braces = Braces()
        var unbalanced = false
        var seenElse = false
        var invalid = false
    }

    private data class Arm(val node: ASTNode, val bodyStart: Int)

    private data class Run(val node: ASTNode, val kind: String, val start: Int, var end: Int, var count: Int = 1)
}
