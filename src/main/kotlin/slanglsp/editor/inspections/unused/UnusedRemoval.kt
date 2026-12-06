package slanglsp.editor.inspections.unused

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService.Companion.isDumb
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import java.util.regex.Matcher
import java.util.regex.Pattern
import slanglsp.SlangBundle
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.editor.navigation.UsageSearch
import slanglsp.language.DelimiterPairs
import slanglsp.language.SlangLexer
import slanglsp.language.generics.GenericTokens

/** Finds a complete declaration without crossing siblings or dropping initializer side effects. */
internal object UnusedRemoval {
    fun quickFix(
        input: UnusedSymbolsAnnotator.Source,
        candidate: UnusedSymbolsAnnotator.Candidate,
        range: TextRange,
    ): IntentionAction {
        return RemoveUnusedFix(input, candidate, range)
    }

    @JvmStatic
    fun range(text: String, candidate: UnusedSymbolsAnnotator.Candidate): TextRange? =
        range(text, GenericTokens.lex(text), candidate)

    fun range(text: String, tokens: GenericTokens, candidate: UnusedSymbolsAnnotator.Candidate): TextRange? =
        range(text, tokens, candidate, null, null)

    /** Scratch space for the already verified candidates of one source snapshot. */
    class Ranges(private val text: String, private val tokens: GenericTokens, reuse: Boolean = true) {
        private val prefixes = if (reuse) Prefixes(text, tokens) else null
        private val groups = if (reuse) lazy(LazyThreadSafetyMode.NONE) {
            DelimiterPairs(tokens.size, { checkNotNull(tokens.type(it)) }, breaksGroup = { tokens.word(it) == "#" })
        } else null

        fun range(candidate: UnusedSymbolsAnnotator.Candidate): TextRange? =
            range(text, tokens, candidate, prefixes, groups)
    }

    private fun range(
        text: String,
        tokens: GenericTokens,
        candidate: UnusedSymbolsAnnotator.Candidate,
        prefixes: Prefixes?,
        groups: Lazy<DelimiterPairs>?,
    ): TextRange? {
        val nameIndex = tokens.tokenAt(candidate.range.startOffset)
        if (nameIndex < 0 || tokens.start(nameIndex) != candidate.range.startOffset || tokens.text(nameIndex) != candidate.name) {
            return null
        }
        val bodyDeclaration = candidate.kind in BODY_DECLARATIONS
        val rejected = if (bodyDeclaration) UNSAFE_PREFIX else UNSAFE_PREFIX or PARENTHESIZED_PREFIX
        val start = if (prefixes == null) {
            prefixStart(text, tokens, nameIndex, rejected) ?: return null
        } else {
            prefixes.start(nameIndex, rejected) ?: return null
        }

        var parens = 0
        var brackets = 0
        var braces = 0
        var body = false
        var initializer = false
        var literalMatcher: Matcher? = null
        var next = nameIndex + 1
        while (next < tokens.size) {
            ProgressManager.checkCanceled()
            val i = next++
            val word = tokens.word(i)
            if (word == "#") {
                return null
            }
            if (word == ";" && parens == 0 && brackets == 0 && braces == 0) {
                return expandLine(text, start, tokens.end(i))
            }
            if (!bodyDeclaration && word == "," && parens == 0 && brackets == 0 && braces == 0) {
                return null // Removing one declarator must not remove its siblings.
            }
            if (!bodyDeclaration && word == "=") {
                initializer = true
                continue
            }
            if (initializer && tokens.type(i) !== SlangLexer.STRING) {
                val matcher = literalMatcher ?: literalOrSign.matcher(text).also { literalMatcher = it }
                if (!matcher.region(tokens.start(i), tokens.end(i)).matches()) {
                    return null // Calls, reads, and overloaded expressions need a preserve-side-effects action.
                }
            }
            when (word) {
                "(" -> parens++
                ")" -> parens--
                "[" -> brackets++
                "]" -> brackets--
                "{" -> {
                    if (!bodyDeclaration) {
                        return null
                    }
                    braces++
                    body = true
                    // Matched groups can't change the outer depths or contain a rejecting '#'.
                    // Unmatched/recovered groups still go through the independent depth checks.
                    next = groups?.value?.closing(i) ?: next
                }

                "}" -> {
                    braces--
                    if (body && braces == 0 && parens == 0 && brackets == 0) {
                        var end = tokens.end(i)
                        if (tokens.word(i + 1) == ";") {
                            end = tokens.end(i + 1)
                        } else if (candidate.kind in TYPE_DECLARATIONS &&
                            i + 1 < tokens.size &&
                            tokens.word(i + 1) != "}") {
                            if ((end until tokens.start(i + 1)).none { text[it] == '\n' } ||
                                tokens.word(i + 1) in DECLARATOR_PREFIXES ||
                                tokens.word(i + 2) in DECLARATOR_SUFFIXES) {
                                return null
                            }
                        }
                        return expandLine(text, start, end)
                    }
                }

                else -> {}
            }
            if (parens < 0 || brackets < 0 || braces < 0) {
                return null
            }
        }
        return null
    }

    private fun prefixStart(text: String, tokens: GenericTokens, name: Int, rejected: Int): Int? {
        var token = name
        var end = tokens.start(name)
        while (token > 0 && tokens.word(token - 1) !in DECLARATION_BOUNDARIES) {
            ProgressManager.checkCanceled()
            val start = tokens.start(--token)
            if (prefixFlags(text, start, end) and rejected != 0) {
                return null
            }
            end = start
        }
        return end
    }

    private class Prefixes(private val text: String, private val tokens: GenericTokens) {
        private val starts = IntArray(tokens.size) { -1 }
        private val flags = ByteArray(tokens.size)

        fun start(name: Int, rejected: Int): Int? {
            var known = name
            while (starts[known] < 0 && known > 0 && tokens.word(known - 1) !in DECLARATION_BOUNDARIES) {
                ProgressManager.checkCanceled()
                known--
            }
            var offset = tokens.start(known)
            if (starts[known] < 0) {
                starts[known] = offset
            }
            val start = starts[known]
            var prefix = flags[known].toInt()
            for (i in known + 1..name) {
                ProgressManager.checkCanceled()
                val next = tokens.start(i)
                if (prefix and UNSAFE_PREFIX == 0) {
                    prefix = prefix or prefixFlags(text, offset, next)
                }
                starts[i] = start
                flags[i] = prefix.toByte()
                offset = next
            }
            return start.takeIf { prefix and rejected == 0 }
        }
    }

    private fun prefixFlags(text: String, start: Int, end: Int): Int {
        // The safety checks include raw trivia and literals between code tokens.
        var flags = 0
        for (i in start..<end) {
            if (i and 1023 == 0) {
                ProgressManager.checkCanceled()
            }
            when (text[i]) {
                '#', '=', ',' -> return UNSAFE_PREFIX
                '(', ')' -> flags = PARENTHESIZED_PREFIX
            }
        }
        return flags
    }

    private fun expandLine(text: String, start: Int, end: Int): TextRange {
        var left = start
        while (left > 0 && text[left - 1] != '\n') {
            if (!text[left - 1].isWhitespace()) {
                return TextRange(start, end)
            }
            left--
        }
        var right = end
        while (right < text.length && text[right] != '\n') {
            if (!text[right].isWhitespace()) {
                return TextRange(start, end)
            }
            right++
        }
        return TextRange(left, if (right < text.length) right + 1 else right)
    }
}

private val DECLARATION_BOUNDARIES = setOf(";", "{", "}")
private val TYPE_DECLARATIONS = setOf("struct", "class", "enum")
private val BODY_DECLARATIONS = TYPE_DECLARATIONS + setOf("function", "method")
private const val UNSAFE_PREFIX = 1
private const val PARENTHESIZED_PREFIX = 2
private val literalOrSign = Pattern.compile("[0-9][A-Za-z0-9_.]*|true|false|[+\\-]")
private val DECLARATOR_PREFIXES = setOf("*", "&", "(")
private val DECLARATOR_SUFFIXES = setOf(";", "=", ",", "[")

private class RemoveUnusedFix(
    private val input: UnusedSymbolsAnnotator.Source,
    private val candidate: UnusedSymbolsAnnotator.Candidate,
    private val range: TextRange,
) : IntentionAction {
    override fun getText(): String {
        return candidate.removalText()
    }

    override fun getFamilyName(): String {
        return SlangBundle.message("unused.remove")
    }

    private fun current(): Boolean {
        return input.isCurrent() && input.file.isWritable && input.document.isWritable
    }

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        return file === input.file && current() && !isDumb(project)
    }

    override fun startInWriteAction(): Boolean {
        return false
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        if (!current()) {
            return
        }
        project.service<EditorAnalysisTasks>().launch(
            text,
            compute = {
                val element = runReadActionBlocking {
                    if (current()) {
                        input.file.findElementAt(candidate.range.startOffset)
                    } else {
                        null
                    }
                }
                element != null && UsageSearch.isUnused(element)
            }) { unused ->
                if (unused) {
                    WriteCommandAction.runWriteCommandAction(
                        project,
                        SlangBundle.message("unused.remove.command"),
                        null,
                        {
                            if (current()) {
                                input.document.deleteString(range.startOffset, range.endOffset)
                                PsiDocumentManager.getInstance(project).commitAllDocuments()
                            }
                        })
                }
                if (input.file.isValid) {
                    DaemonCodeAnalyzer.getInstance(project).settingsChanged()
                }
            }
    }
}
