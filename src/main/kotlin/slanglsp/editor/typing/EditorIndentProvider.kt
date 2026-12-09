package slanglsp.editor.typing

import com.intellij.application.options.CodeStyle
import com.intellij.lang.Language
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.highlighter.HighlighterIterator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.psi.TokenType
import com.intellij.psi.codeStyle.joinLines.JoinedLinesSpacingCalculator
import com.intellij.psi.codeStyle.lineIndent.LineIndentProvider
import com.intellij.psi.tree.IElementType
import java.lang.ref.WeakReference
import java.util.TreeMap
import kotlin.math.max
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer

/** Local editor indentation; document formatting remains owned by clang-format. */
class EditorIndentProvider : LineIndentProvider, JoinedLinesSpacingCalculator {
    override fun isSuitableFor(language: Language?): Boolean {
        return language != null && language.isKindOf(SlangLanguage.INSTANCE)
    }

    override fun getLineIndent(project: Project, editor: Editor, language: Language?, offset: Int): String? {
        if (!isSuitableFor(language)) {
            return null
        }
        val scan = IndentScan(project, editor, checkpoints = CheckpointStorage.forEditor(editor))
        val columns = scan.columns(offset) ?: return LineIndentProvider.DO_NOT_ADJUST
        return scan.whitespace(columns)
    }

    internal data class Edit(val start: Int, val end: Int, val indent: String)

    internal fun edits(project: Project, editor: Editor, lines: IntRange): List<Edit> = buildList {
        val document = editor.document
        val text = document.immutableCharSequence
        val scan = if (lines.first < lines.last) {
            IndentScan(project, editor, cache = IndentCache())
        } else {
            IndentScan(project, editor, checkpoints = CheckpointStorage.forEditor(editor))
        }
        for (line in lines) {
            ProgressManager.checkCanceled()
            val start = document.getLineStartOffset(line)
            val end = skipSpaces(text, start)
            val columns = scan.columns(end) ?: continue
            scan.plannedIndent(line, columns)
            val indent = scan.whitespace(columns)
            if (!indent.contentEquals(text.subSequence(start, end))) {
                add(Edit(start, end, indent))
            }
        }
    }

    private data class Block(val opener: Int = -1, val caseBody: Boolean = false, val balanced: Boolean = true)
    private data class SavedCheckpoint(val block: Block, val angleRevision: Any?)

    private class Checkpoints(private val document: Document, highlighter: EditorHighlighter) : DocumentListener, Disposable {
        private val highlighter = WeakReference(highlighter)
        private val blocks = TreeMap<Int, SavedCheckpoint>()
        private var stamp: Long? = document.modificationStamp

        fun belongsTo(highlighter: EditorHighlighter): Boolean = this.highlighter.get() === highlighter

        override fun dispose() {
            CheckpointStorage.forget(document, this)
        }

        @Synchronized
        fun refreshStamp() {
            val current = document.modificationStamp
            if (stamp != null && stamp != current) {
                blocks.clear()
                stamp = current
            }
        }

        @Synchronized
        override fun beforeDocumentChange(event: DocumentEvent) {
            stamp = null
            // These semicolons and their enclosing delimiters are before the edited text.
            blocks.tailMap(event.offset).clear()
        }

        @Synchronized
        override fun documentChanged(event: DocumentEvent) {
            stamp = event.document.modificationStamp
        }

        @Synchronized
        fun atOrBefore(offset: Int, stamp: Long): Map.Entry<Int, SavedCheckpoint>? =
            if (stamp == this.stamp) blocks.floorEntry(offset) else null

        @Synchronized
        fun save(
            stamp: Long,
            samples: List<Checkpoint>,
            block: Block,
            cases: Int,
            angles: Int,
            angleRevision: Any?,
            inheritedAngles: Boolean,
        ) {
            if (stamp != this.stamp || !block.balanced) return

            for ((offset, precedingCases, precedingAngles) in samples) {
                // Even an operator that was not a delimiter may change after a declaration edit.
                val revision = angleRevision.takeIf { inheritedAngles || precedingAngles != angles }
                val sampled = block.copy(caseBody = block.caseBody || cases > precedingCases)
                blocks[offset] = SavedCheckpoint(sampled, revision)
            }
            while (blocks.size > MAX_INDENT_CHECKPOINTS) {
                blocks.pollFirstEntry()
            }
        }
    }

    private data class Checkpoint(val offset: Int, val cases: Int, val angles: Int)

    private object CheckpointStorage {
        private val key = Key.create<Checkpoints>("slang.indent.checkpoints")

        fun forEditor(editor: Editor): Checkpoints {
            val document = editor.document
            val highlighter = editor.highlighter
            return synchronized(key) {
                val previous = document.getUserData(key)
                if (previous != null && previous.belongsTo(highlighter)) {
                    previous.refreshStamp()
                    previous
                } else {
                    previous?.let(Disposer::dispose)
                    Checkpoints(document, highlighter).also { checkpoints ->
                        document.addDocumentListener(checkpoints, checkpoints)
                        document.putUserData(key, checkpoints)
                        EditorUtil.disposeWithEditor(editor, checkpoints)
                        if (editor is EditorEx) {
                            editor.addPropertyChangeListener({ event ->
                                if (event.propertyName == EditorEx.PROP_HIGHLIGHTER) {
                                    Disposer.dispose(checkpoints)
                                }
                            }, checkpoints)
                        }
                    }
                }
            }
        }

        fun forget(document: Document, checkpoints: Checkpoints) {
            synchronized(key) {
                if (document.getUserData(key) === checkpoints) {
                    document.putUserData(key, null)
                }
            }
        }
    }

    private class IndentCache {
        val blocks = mutableMapOf<Int, Block>()
        val openers = mutableMapOf<Int, Int>()
        val controls = mutableMapOf<Int, Int>()
        val widths = mutableMapOf<Int, Int>()
    }

    private class IndentScan(
        project: Project,
        private val editor: Editor,
        private val cache: IndentCache? = null,
        private val checkpoints: Checkpoints? = null,
    ) {
        private val document = editor.document
        private val stamp = document.modificationStamp
        private val text = document.immutableCharSequence
        private val options = CodeStyle.getIndentOptions(project, document)
        private val tabSize = max(1, options.TAB_SIZE)
        private val generics by lazy(LazyThreadSafetyMode.NONE) { GenericResolver.context(editor) }

        fun columns(offset: Int): Int? {
            val line = document.getLineNumber(offset)
            val start = document.getLineStartOffset(line)
            val next = skipSpaces(text, offset)
            var memberAccess = false
            if (next < text.length) {
                val token = editor.highlighter.createIterator(next)
                if (protectedToken(token.tokenType)) {
                    return null
                }
                memberAccess = token.tokenType === SlangLexer.DOT && token.end - token.start == 1
            }
            if (line > 0 && protectedPreviousLine(line - 1)) {
                return null
            }

            val previous = previousToken(start)
            val previousOffset = previous?.start ?: -1
            val previousChar = previous?.let { text[it.end - 1] } ?: '\u0000'
            val block = if (previous == null) Block() else {
                cache?.blocks?.getOrPut(previousOffset) { blockAt(previous) } ?: blockAt(previous)
            }
            if (!block.balanced) {
                return null
            }

            val nextChar = text.getOrNull(next) ?: '\u0000'
            val opener = text.getOrNull(block.opener)
            val inContinuation = opener != null && opener != '{'
            var columns = if (opener == null) 0 else width(document.getLineNumber(block.opener))
            if (opener != null && nextChar != closing(opener)) {
                columns += if (inContinuation) options.CONTINUATION_INDENT_SIZE else options.INDENT_SIZE
            }

            val caseLabel = text.startsWith("case ", next) || text.startsWith("default:", next)
            if (block.caseBody && !inContinuation && !caseLabel && nextChar != '}') {
                columns += options.INDENT_SIZE
            }

            val controlLine = if (inContinuation || previousOffset < 0) -1 else {
                cache?.controls?.getOrPut(previousOffset) { controlLine(previousOffset) } ?: controlLine(previousOffset)
            }
            if (controlLine >= 0 && nextChar != '{' && nextChar != '}') {
                columns = width(controlLine) + options.INDENT_SIZE
            }

            // A trailing operator starts a continuation; retain it until the statement ends.
            val expressionContinuation = previousChar in "=+-*/&|?,:"
            if (!inContinuation && controlLine < 0 && expressionContinuation && !block.caseBody) {
                columns += options.CONTINUATION_INDENT_SIZE
            }

            if (!inContinuation && !memberAccess && nextChar !in "{}" && controlLine < 0 &&
                !expressionContinuation && !block.caseBody && previousChar !in "\u0000;{}") {
                return null
            }

            if (memberAccess && !inContinuation) {
                columns += options.CONTINUATION_INDENT_SIZE
            }
            return max(0, columns)
        }

        fun plannedIndent(line: Int, columns: Int) {
            cache?.widths?.put(line, columns)
        }

        fun whitespace(columns: Int): String = if (options.USE_TAB_CHARACTER) {
            "\t".repeat(columns / tabSize) + " ".repeat(columns % tabSize)
        } else {
            " ".repeat(columns)
        }

        private fun blockAt(previous: HighlighterIterator): Block {
            var cases = 0
            var angles = 0
            val samples = checkpoints?.let { mutableListOf<Checkpoint>() }
            var checkpoint = checkpoints?.atOrBefore(previous.start, stamp)
            val closers = ArrayDeque<Int>()
            var token = previous

            fun finish(block: Block, inherited: Any? = null): Block {
                if (!samples.isNullOrEmpty()) {
                    val revision = inherited ?: if (angles > 0) generics.prefixAngleRevision else null
                    checkpoints.save(stamp, samples, block, cases, angles, revision, inheritedAngles = inherited != null)
                }
                return if (cases > 0) block.copy(caseBody = true) else block
            }

            while (!token.atEnd()) {
                ProgressManager.checkCanceled()
                val start = token.start
                val type = token.tokenType
                val previousCheckpoint = checkpoint
                if (previousCheckpoint != null && start <= previousCheckpoint.key) {
                    if (start == previousCheckpoint.key && closers.isEmpty() && type === SlangLexer.SEMICOLON) {
                        val saved = previousCheckpoint.value
                        val revision = saved.angleRevision
                        if (revision == null || revision === generics.prefixAngleRevision) {
                            return finish(saved.block, revision)
                        }
                    }
                    checkpoint = checkpoints?.atOrBefore(start - 1, stamp)
                }
                if (closers.isEmpty()) {
                    cache?.blocks?.get(start)?.let { return finish(it) }
                    if (type === SlangLexer.KEYWORD && tokenWord(start, token.end) in CASE_KEYWORDS) {
                        cases++
                    }
                    if (samples != null && type === SlangLexer.SEMICOLON &&
                        (samples.isEmpty() || samples.last().offset - start >= INDENT_CHECKPOINT_SPACING)) {
                        samples.add(Checkpoint(start, cases, angles))
                    }
                }

                val c = text[start]
                val angle = if (type === SlangLexer.OPERATOR && c in "<>") {
                    angles++
                    val index = generics.tokenAt(start)
                    if (c == '<') generics.isOpening(index) else generics.isClosing(index)
                } else {
                    false
                }
                if (angle || type in DELIMITERS) {
                    if (c in "})]>") {
                        val matched = cache?.openers?.get(start)
                        if (matched == null) {
                            closers.addLast(start)
                        } else {
                            token = editor.highlighter.createIterator(matched)
                        }
                    } else {
                        val close = closers.removeLastOrNull() ?: return finish(Block(start))
                        if (closing(c) != text[close]) {
                            return Block(balanced = false)
                        }
                        cache?.openers?.put(close, start)
                    }
                }
                token.retreat()
            }
            return finish(Block(balanced = closers.isEmpty()))
        }

        private fun previousToken(start: Int): HighlighterIterator? {
            if (start == 0) return null

            val token = editor.highlighter.createIterator(start - 1)
            while (!token.atEnd() && token.tokenType in TRIVIA) token.retreat()
            return token.takeUnless { it.atEnd() }
        }

        private fun protectedPreviousLine(line: Int): Boolean {
            val start = document.getLineStartOffset(line)
            val end = document.getLineEndOffset(line)
            val token = editor.highlighter.createIterator(start)
            while (!token.atEnd() && token.start < end) {
                if (protectedToken(token.tokenType) && token.tokenType !== SlangLexer.STRING) {
                    return true
                }
                token.advance()
            }
            return end > start && text[end - 1] == '\\'
        }

        private fun controlLine(previous: Int): Int {
            var token = editor.highlighter.createIterator(previous)
            if (token.tokenType === SlangLexer.RPAREN) {
                val matched = cache?.openers?.get(previous)
                if (matched != null) {
                    token = editor.highlighter.createIterator(matched)
                    token.retreat()
                } else {
                    var depth = 1
                    token.retreat()
                    while (!token.atEnd() && depth > 0) {
                        if (token.tokenType === SlangLexer.RPAREN) {
                            depth++
                        } else if (token.tokenType === SlangLexer.LPAREN) {
                            depth--
                        }
                        token.retreat()
                    }
                }
                while (!token.atEnd() && token.tokenType === TokenType.WHITE_SPACE) token.retreat()
            }
            return if (!token.atEnd() && token.tokenType === SlangLexer.KEYWORD &&
                tokenWord(token.start, token.end) in CONTROL_KEYWORDS) {
                document.getLineNumber(token.start)
            } else {
                -1
            }
        }

        private fun tokenWord(start: Int, end: Int): String = text.subSequence(start, end).toString()

        private fun width(line: Int): Int = cache?.widths?.getOrPut(line) { measureWidth(line) } ?: measureWidth(line)

        private fun measureWidth(line: Int): Int =
            indentationWidth(text, document.getLineStartOffset(line), tabSize)
    }

    override fun getJoinedLinesSpacing(project: Project, editor: Editor, language: Language?, offset: Int): Int {
        if (!isSuitableFor(language)) {
            return -1
        }

        val text = editor.document.immutableCharSequence
        var previous = offset - 1

        while (previous >= 0 && Character.isWhitespace(text[previous])) {
            previous--
        }

        if (previous < 0 || offset >= text.length) {
            return 0
        }

        val left = text[previous]
        val right = text[offset]

        if (right == '.' ||
            right == ',' ||
            right == ';' ||
            right == ')' ||
            right == ']' ||
            left == '(' ||
            left == '[' ||
            left == '.') {
            return 0
        }

        return 1
    }
}

private const val INDENT_CHECKPOINT_SPACING = 512
private const val MAX_INDENT_CHECKPOINTS = 4096
private val CASE_KEYWORDS = setOf("case", "default")
private val CONTROL_KEYWORDS = setOf("if", "for", "while", "else", "do")
private val TRIVIA = setOf(TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT)
private val DELIMITERS = setOf(
    SlangLexer.LBRACE, SlangLexer.RBRACE, SlangLexer.LPAREN, SlangLexer.RPAREN, SlangLexer.LBRACKET, SlangLexer.RBRACKET,
)

private fun protectedToken(type: IElementType?): Boolean =
    type === SlangLexer.COMMENT ||
        type === SlangLexer.BLOCK_COMMENT ||
        type === SlangLexer.STRING ||
        type === SlangLexer.DIRECTIVE

private fun closing(opener: Char): Char = when (opener) {
    '{' -> '}'
    '(' -> ')'
    '[' -> ']'
    '<' -> '>'
    else -> '\u0000'
}

private fun skipSpaces(text: CharSequence, offset: Int): Int {
    var end = offset
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) {
        end++
    }
    return end
}
