package slanglsp.editor.completion

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.editor.documentation.SourceDocumentation
import slanglsp.language.SlangLexer

/** Only explicit, unconditional public declarations in a named module are offered as imports. */
internal object ModuleExports {
    data class Export(
        val name: String,
        val signature: String,
        val module: String,
        val kind: Kind,
        val documentation: String?,
    )

    enum class Kind { STRUCT, TYPE, FUNCTION, VARIABLE }

    data class ImportSite(val offset: Int, private val unavailable: Set<String>) {
        fun canImport(module: String): Boolean = module !in unavailable && "\"${module.replace('_', '-')}.slang\"" !in unavailable
    }

    private data class Token(val text: String, val start: Int, val end: Int, val type: IElementType)

    fun inFile(file: PsiFile): List<Export> = CachedValuesManager.getCachedValue(file) {
        val source = file.viewProvider.contents
        CachedValueProvider.Result.create(exports(file, source, file.virtualFile.nameWithoutExtension), file)
    }

    fun importSite(file: PsiFile): ImportSite? = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(importSite(file.viewProvider.contents), file)
    }

    private fun exports(file: PsiFile, source: CharSequence, fileName: String): List<Export> {
        val tokens = tokens(source)
        val module = moduleName(tokens) ?: return emptyList()
        if (module.replace('_', '-') != fileName ||
            tokens.any { it.type === SlangLexer.DIRECTIVE && conditional.matches(it.text) }
        ) {
            return emptyList()
        }

        return buildList {
            var depth = 0
            var boundary = true
            for ((index, token) in tokens.withIndex()) {
                ProgressManager.checkCanceled()
                if (depth == 0 && boundary && token.text == "public") {
                    exportAt(file, source, tokens, index, module)?.let(::add)
                }
                when (token.text) {
                    "{", "(", "[" -> depth++
                    "}", ")", "]" -> depth--
                }
                boundary = token.text in boundaries
            }
        }
    }

    private fun exportAt(file: PsiFile, source: CharSequence, tokens: List<Token>, start: Int, module: String): Export? {
        var index = start + 1
        while (tokens.getOrNull(index)?.text in modifiers) {
            index++
        }
        val head = tokens.getOrNull(index) ?: return null
        val name = tokens.getOrNull(index + 1)?.takeIf { identifier.matches(it.text) } ?: return null
        val after = tokens.getOrNull(index + 2)?.text ?: return null
        val kind = when {
            head.text in typeDeclarations && after in typeFollowers -> if (head.text == "struct") Kind.STRUCT else Kind.TYPE
            head.text == "func" && after in callableFollowers -> Kind.FUNCTION
            head.text in bindingDeclarations && (after == ":" || after in variableFollowers) -> Kind.VARIABLE
            (head.type === SlangLexer.BUILTIN_TYPE || head.text == "void" || isIdentifier(head)) && after == "(" ->
                Kind.FUNCTION
            (head.type === SlangLexer.BUILTIN_TYPE || isIdentifier(head)) && after in variableFollowers -> Kind.VARIABLE
            else -> return null
        }
        val end = if (kind == Kind.FUNCTION) {
            var depth = 0
            tokens.asSequence().drop(index + 2).takeWhile { token ->
                when (token.text) {
                    "(" -> depth++
                    ")" -> depth--
                }
                depth > 0 || token.text !in boundaries
            }.lastOrNull()?.end ?: return null
        } else {
            name.end
        }
        val docs = if (kind == Kind.STRUCT) null else SourceDocumentation.forDeclaration(file, name.start)?.body
        return Export(name.text, source.subSequence(tokens[start].start, end).toString(), module, kind, docs)
    }

    fun importSite(source: CharSequence): ImportSite? {
        val tokens = tokens(source)
        val ownModule = moduleName(tokens)
        if (tokens.firstOrNull()?.text == "implementing" || (ownModule == null && tokens.any { it.text == "module" })) {
            return null
        }
        val unavailable = tokens.asSequence().zipWithNext().filter { (keyword, _) -> keyword.text == "import" }
            .mapTo(hashSetOf()) { (_, name) -> name.text }
        ownModule?.let(unavailable::add)
        // Insert before the next declaration (or its leading comment), not before a module header.
        val offset = when {
            ownModule != null -> afterHeaderLine(source, tokens[2].end)
            source.startsWith('\uFEFF') -> 1
            else -> 0
        }
        return ImportSite(offset, unavailable)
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

    private fun moduleName(tokens: List<Token>): String? =
        tokens.getOrNull(1)?.text?.takeIf {
            tokens.first().text == "module" && tokens.getOrNull(2)?.text == ";" && identifier.matches(it)
        }

    private fun tokens(source: CharSequence): List<Token> = buildList {
        val lexer = SlangLexer()
        lexer.start(source)
        while (true) {
            ProgressManager.checkCanceled()
            val type = lexer.tokenType ?: break
            if (type !in trivia && !lexer.tokenText.equals("\uFEFF")) {
                add(Token(lexer.tokenText, lexer.tokenStart, lexer.tokenEnd, type))
            }
            lexer.advance()
        }
    }

    private fun isIdentifier(token: Token): Boolean = token.type !== SlangLexer.KEYWORD && identifier.matches(token.text)

    private val identifier = Regex("""[A-Za-z_][A-Za-z_0-9]*""")
    private val conditional = Regex("""#[ \t]*(?:if|ifdef|ifndef|elif|else|endif)""")
    private val trivia = setOf(TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT)
    private val boundaries = setOf(";", "{", "}")
    private val modifiers = setOf("static", "const", "inline", "extern")
    private val typeDeclarations = setOf("struct", "enum", "class", "interface", "typealias")
    private val typeFollowers = setOf("{", "<", ":", "=")
    private val callableFollowers = setOf("(", "<")
    private val bindingDeclarations = setOf("let", "var")
    private val variableFollowers = setOf(";", "=")
}
