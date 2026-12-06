package slanglsp.editor.completion

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.LexerEditorHighlighter
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.highlighter.HighlighterIterator
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.TokenType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import it.unimi.dsi.fastutil.ints.IntList
import slanglsp.editor.documentation.SourceDocumentation
import slanglsp.highlighting.SlangSyntaxHighlighter
import slanglsp.language.CodeToken
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens

/** Only explicit, unconditional public declarations in a named module are offered as imports. */
internal object ModuleExports {
    data class Export(
        val name: String,
        private val symbol: ExportIndexValue.Symbol,
        private val file: VirtualFile,
        private val revision: FileRevision,
        private val declaration: Declaration? = null,
    ) {
        val module: String get() = symbol.module
        val kind: Kind get() = symbol.kind

        fun details(project: Project): Details? {
            if (!file.isValid || file.fileType !== SlangFileType ||
                !symbol.matchesFile(file) || revision != FileRevision.capture(file)) return null
            val document = FileDocumentManager.getInstance().getCachedDocument(file)
            if (document != null && !PsiDocumentManager.getInstance(project).isCommitted(document)) return null

            val psi = PsiManager.getInstance(project).findFile(file) ?: return null
            val source = psi.viewProvider.contents
            val current = declaration ?: declarations(psi).firstOrNull { it.name == name && it.module == module && it.kind == kind }
                ?: return null
            val (_, _, _, nameOffset, signatureStart, signatureTail) = current
            if (!source.startsWith(name, nameOffset)) return null
            val end = if (kind == Kind.FUNCTION) signatureEnd(source, signatureTail) else signatureTail
            val signature = source.subSequence(signatureStart, end).toString()
            val documentation = SourceDocumentation.forDeclaration(psi, nameOffset)?.body
            return Details(signature, documentation)
        }
    }

    data class FileRevision(val disk: Long, val unsaved: Long?) {
        companion object {
            fun capture(file: VirtualFile): FileRevision {
                val documents = FileDocumentManager.getInstance()
                val unsaved = documents.getCachedDocument(file)?.takeIf(documents::isDocumentUnsaved)
                return FileRevision(file.modificationStamp, unsaved?.modificationStamp)
            }
        }
    }

    data class Declaration(
        val name: String,
        val module: String,
        val kind: Kind,
        val nameOffset: Int,
        val signatureStart: Int,
        val signatureTail: Int,
    ) {
        fun symbol(): ExportIndexValue.Symbol = ExportIndexValue.Symbol(module, kind)
    }

    data class Details(val signature: String, val documentation: String?)

    enum class Kind { STRUCT, TYPE, FUNCTION, VARIABLE }

    data class ImportSite(val offset: Int, private val unavailable: Set<String>) {
        fun canImport(module: String): Boolean = module !in unavailable && "\"${module.replace('_', '-')}.slang\"" !in unavailable
    }

    fun inFile(file: PsiFile): List<Export> {
        val virtual = file.virtualFile ?: return emptyList()
        val revision = FileRevision.capture(virtual)
        return declarations(file).mapNotNull { declaration ->
            val symbol = declaration.symbol()
            if (!symbol.matchesFile(virtual)) return@mapNotNull null
            Export(declaration.name, symbol, virtual, revision, declaration)
        }
    }

    fun declarations(file: PsiFile): List<Declaration> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(declarations(file.viewProvider.contents), file)
    }

    fun importSite(file: PsiFile, editor: Editor?): ImportSite? {
        val highlighter = (editor as? EditorEx)?.highlighter as? LexerEditorHighlighter
        val document = editor?.document
        if (highlighter?.syntaxHighlighter === SlangSyntaxHighlighter && highlighter.isValid &&
            document != null && FileDocumentManager.getInstance().getFile(document) == file.virtualFile &&
            PsiDocumentManager.getInstance(file.project).isCommitted(document) &&
            document.modificationStamp == file.viewProvider.modificationStamp) {
            val text = document.immutableCharSequence
            return importSite(text, highlighter, service<ImportKeywords>().offsets(document, text))
        }

        return CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(importSite(file.viewProvider.contents), file)
        }
    }

    fun declarations(source: CharSequence): List<Declaration> {
        val lastDeclaration = source.lastIndexOf("public")
        if (lastDeclaration < 0) return emptyList()
        val remaining = tokens(source).iterator()
        val header = remaining.asSequence().take(3).toList()
        val module = moduleName(header) ?: return emptyList()
        // A later conditional can disqualify an export; other tokens after the last candidate cannot.
        val lastRelevant = maxOf(lastDeclaration, source.lastIndexOf('#'))

        // Hold only the lookahead needed for a declaration, not the file's token list.
        val buffered = ArrayDeque<CodeToken>()
        fun peek(index: Int): CodeToken? {
            while (buffered.size <= index && remaining.hasNext()) {
                buffered.addLast(remaining.next())
            }
            return buffered.getOrNull(index)
        }

        return buildList {
            var depth = 0
            var boundary = true
            while (true) {
                val token = buffered.removeFirstOrNull() ?: if (remaining.hasNext()) remaining.next() else break
                if (token.start > lastRelevant) break
                if (token.type === SlangLexer.DIRECTIVE && conditional.matches(token.text)) return emptyList()
                if (depth == 0 && boundary && token.text == "public") {
                    exportAt(module, token.start, ::peek)?.let(::add)
                }
                when (token.text) {
                    "{", "(", "[" -> depth++
                    "}", ")", "]" -> depth--
                }
                boundary = token.text in boundaries
            }
        }
    }

    private fun exportAt(
        module: String,
        start: Int,
        peek: (Int) -> CodeToken?,
    ): Declaration? {
        var index = 0
        while (peek(index)?.text in modifiers) {
            index++
        }
        val head = peek(index) ?: return null
        val name = peek(index + 1)?.takeIf { it.text.isAsciiIdentifier() } ?: return null
        val follower = peek(index + 2) ?: return null
        val after = follower.text
        val kind = when {
            head.text in typeDeclarations && after in typeFollowers -> if (head.text == "struct") Kind.STRUCT else Kind.TYPE
            head.text == "func" && after in callableFollowers -> Kind.FUNCTION
            head.text in bindingDeclarations && (after == ":" || after in variableFollowers) -> Kind.VARIABLE
            (head.type === SlangLexer.BUILTIN_TYPE || head.text == "void" || isIdentifier(head)) && after == "(" ->
                Kind.FUNCTION
            (head.type === SlangLexer.BUILTIN_TYPE || isIdentifier(head)) && after in variableFollowers -> Kind.VARIABLE
            else -> return null
        }
        val tail = if (kind == Kind.FUNCTION) follower.start else name.end
        return Declaration(name.text, module, kind, name.start, start, tail)
    }

    private fun signatureEnd(source: CharSequence, start: Int): Int {
        var depth = 0
        var end = start
        for (token in tokens(source, startOffset = start)) {
            when (token.text) {
                "(" -> depth++
                ")" -> depth--
            }
            if (depth <= 0 && token.text in boundaries) break
            end = token.end
        }
        return end
    }

    fun importSite(source: CharSequence): ImportSite? = importSite(source, null, null)

    private fun importSite(
        source: CharSequence,
        highlighter: EditorHighlighter?,
        offsets: ImportKeywords.Offsets?,
    ): ImportSite? {
        val tokens = tokens(source).iterator()
        val header = tokens.asSequence().take(3).toList()
        val ownModule = moduleName(header)
        if (header.firstOrNull()?.text == "implementing") return null

        val unavailable = hashSetOf<String>()
        if (highlighter != null && offsets != null) {
            if (ownModule == null) {
                forEachHeaderKeyword(highlighter, offsets.modules) { return null }
            }
            forEachHeaderKeyword(highlighter, offsets.imports) { next ->
                next.advance()
                while (!next.atEnd()) {
                    if (next.tokenType !== TokenType.WHITE_SPACE && next.tokenType !== SlangLexer.COMMENT &&
                        next.tokenType !== SlangLexer.BLOCK_COMMENT &&
                        (next.end != next.start + 1 || source[next.start] != '\uFEFF')) {
                        unavailable.add(source.subSequence(next.start, next.end).toString())
                        break
                    }
                    next.advance()
                }
            }
        } else if ("import" in source || (ownModule == null && "module" in source)) {
            var previous = ""
            for (token in header.asSequence() + tokens.asSequence()) {
                if (ownModule == null && token.text == "module") return null
                if (previous == "import") unavailable.add(token.text)
                previous = token.text
            }
        }
        ownModule?.let(unavailable::add)
        // Insert before the next declaration (or its leading comment), not before a module header.
        val offset = when {
            ownModule != null -> afterHeaderLine(source, header[2].end)
            source.startsWith('\uFEFF') -> 1
            else -> 0
        }
        return ImportSite(offset, unavailable)
    }

    /** One highlighter lookup covers all raw hits in the same comment, string, or other token. */
    private inline fun forEachHeaderKeyword(
        highlighter: EditorHighlighter,
        offsets: IntList,
        consume: (HighlighterIterator) -> Unit,
    ) {
        var index = 0
        while (index < offsets.size) {
            ProgressManager.checkCanceled()
            val offset = offsets.getInt(index++)
            val token = highlighter.createIterator(offset)
            if (token.atEnd() || token.start > offset) continue

            val end = token.end
            if (index < offsets.size && offsets.getInt(index) < end) {
                index = offsets.lowerBound(end, index)
            }
            // Both "module" and "import" are six characters long.
            if (token.start == offset && end - offset == 6) consume(token)
        }
    }

    private fun afterHeaderLine(source: CharSequence, end: Int): Int {
        var offset = end
        while (offset < source.length && (source[offset] == ' ' || source[offset] == '\t')) {
            offset++
        }
        if (source.startsWith("//", offset)) {
            offset = source.indexOf('\n', offset).takeIf { it >= 0 } ?: source.length
        }
        return if (offset < source.length && source[offset] == '\n') offset + 1 else offset
    }

    private fun moduleName(tokens: List<CodeToken>): String? =
        tokens.getOrNull(1)?.text?.takeIf {
            tokens.first().text == "module" && tokens.getOrNull(2)?.text == ";" && it.isAsciiIdentifier()
        }

    private fun tokens(source: CharSequence, startOffset: Int = 0): Sequence<CodeToken> =
        sourceTokens(source, startOffset = startOffset).filter { it.text != "\uFEFF" }

    private fun isIdentifier(token: CodeToken): Boolean =
        token.type !== SlangLexer.KEYWORD && token.text.isAsciiIdentifier()

    private val conditional = Regex("""#[ \t]*(?:if|ifdef|ifndef|elif|else|endif)""")
    private val boundaries = setOf(";", "{", "}")
    private val modifiers = setOf("static", "const", "inline", "extern")
    private val typeDeclarations = setOf("struct", "enum", "class", "interface", "typealias")
    private val typeFollowers = setOf("{", "<", ":", "=")
    private val callableFollowers = setOf("(", "<")
    private val bindingDeclarations = setOf("let", "var")
    private val variableFollowers = setOf(";", "=")
}
