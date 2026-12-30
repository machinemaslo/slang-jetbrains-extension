package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

internal data class ShaderEntryPoint(val name: String, val offset: Int, val stages: List<String>)

internal enum class DeclarationKind {
    ENTRY_POINT,
    STRUCT,
    INTERFACE,
    ENUM,
    CLASS,
}

/** Reads source declarations for presentation without resolving build flags or running Slang. */
internal class SourceDeclarations(
    text: CharSequence,
    directives: List<Directive> = PreprocessorDirectives.scan(text).directives,
) {
    private val source = withoutInactiveBranches(text, directives)

    /** Preserve source offsets and both sides of unresolved conditions for the native views. */
    fun tokens(): Sequence<CodeToken> = directiveAwareTokens(source)

    fun entryPoints(): List<ShaderEntryPoint> {
        if (SHADER_ATTRIBUTE !in source && SHADER_ATTRIBUTE_ALIAS !in source) {
            return emptyList()
        }
        val cursor = Cursor(source)
        val entries = mutableListOf<ShaderEntryPoint>()

        while (cursor.type != null) {
            when (cursor.type) {
                SlangLexer.LBRACKET -> {
                    val stages = cursor.readAttributes()
                    if (stages.isEmpty()) continue

                    val name = cursor.functionName() ?: continue
                    entries.add(ShaderEntryPoint(name.subSequence(source).toString(), name.startOffset, stages))
                }
                SlangLexer.DIRECTIVE -> cursor.skipDirective()
                else -> cursor.advance()
            }
        }

        return entries
    }

    fun singleTypeKind(): DeclarationKind? {
        val cursor = Cursor(source)
        var publicType: DeclarationKind? = null
        var soleType: DeclarationKind? = null
        var declarationCount = 0

        while (true) {
            if (!cursor.skipFileDirectives()) return null
            if (cursor.type == null) return publicType ?: soleType

            cursor.readAttributes()
            val isPublic = cursor.readPublicModifier()
            if (cursor.text in TYPE_ALIASES) {
                if (cursor.finishDeclaration(requireSemicolon = true) == null) return null
                continue
            }

            val kind = cursor.readTypeKind()
            if (isPublic && (publicType != null || kind == null)) return null
            val end = cursor.finishDeclaration() ?: return null
            val definedKind = kind.takeIf { end == DeclarationEnd.BODY }
            declarationCount++
            soleType = definedKind.takeIf { declarationCount == 1 }
            if (isPublic) {
                publicType = definedKind ?: return null
            }
        }
    }

    private enum class DeclarationEnd { BODY, SEMICOLON }

    private class Cursor(private val source: CharSequence) {
        private val lexer = SlangLexer().apply { start(source) }
        val type: IElementType?
            get() = lexer.tokenType
        val text: String?
            get() = if (type == null) null else lexer.tokenText

        init {
            skipTrivia()
        }

        fun advance() {
            ProgressManager.checkCanceled()
            lexer.advance()
            skipTrivia()
        }

        fun skipDirective() {
            ProgressManager.checkCanceled()
            lexer.start(source, afterPreprocessorDirective(source, lexer.tokenEnd), source.length, 0)
            skipTrivia()
        }

        fun skipFileDirectives(): Boolean {
            while (type != null) {
                when {
                    type === SlangLexer.SEMICOLON || (lexer.tokenStart == 0 && text == "\uFEFF") -> advance()
                    type === SlangLexer.DIRECTIVE -> {
                        if (!isModuleHeaderDirective(lexer.tokenText)) return false
                        skipDirective()
                    }
                    text in FILE_DIRECTIVES -> {
                        advance()
                        if (type !in FILE_DIRECTIVE_OPERANDS) return false
                        while (type in FILE_DIRECTIVE_OPERANDS) advance()
                        if (!take(SlangLexer.SEMICOLON)) return false
                    }
                    else -> return true
                }
            }
            return true
        }

        fun readPublicModifier(): Boolean {
            var isPublic = false
            while (text in DECLARATION_MODIFIERS) {
                if (text == "public") isPublic = true
                advance()
                readAttributes()
            }
            return isPublic
        }

        fun readTypeKind(): DeclarationKind? {
            val kind = when (text) {
                "struct" -> DeclarationKind.STRUCT
                "interface" -> DeclarationKind.INTERFACE
                "enum" -> DeclarationKind.ENUM
                "class" -> DeclarationKind.CLASS
                else -> return null
            }

            advance()
            if (kind == DeclarationKind.ENUM && text == "class") advance()
            if (type !in NAME_TOKENS) return null
            advance()
            return kind.takeIf { type === SlangLexer.LBRACE || text in TYPE_HEADER_STARTS }
        }

        fun finishDeclaration(requireSemicolon: Boolean = false): DeclarationEnd? {
            while (type != null) {
                when (type) {
                    SlangLexer.DIRECTIVE, SlangLexer.RBRACE -> return null
                    SlangLexer.SEMICOLON -> {
                        advance()
                        return DeclarationEnd.SEMICOLON
                    }
                    SlangLexer.LBRACE -> {
                        if (!skipGroup(SlangLexer.LBRACE, SlangLexer.RBRACE)) return null
                        if (!requireSemicolon) return DeclarationEnd.BODY
                    }
                    SlangLexer.LPAREN -> if (!skipGroup(SlangLexer.LPAREN, SlangLexer.RPAREN)) return null
                    SlangLexer.LBRACKET -> if (!skipGroup(SlangLexer.LBRACKET, SlangLexer.RBRACKET)) return null
                    else -> advance()
                }
            }
            return null
        }

        private fun skipGroup(open: IElementType, close: IElementType): Boolean {
            if (!take(open)) return false

            var depth = 1
            while (type != null) {
                when (type) {
                    open -> depth++
                    close -> depth--
                    SlangLexer.DIRECTIVE -> {
                        if (open !== SlangLexer.LBRACE) return false
                        skipDirective()
                        continue
                    }
                }
                advance()
                if (depth == 0) return true
            }
            return false
        }

        private fun skipTrivia() {
            while (type === TokenType.WHITE_SPACE || type === SlangLexer.COMMENT || type === SlangLexer.BLOCK_COMMENT) {
                lexer.advance()
            }
        }

        private fun take(expected: IElementType): Boolean {
            if (type !== expected) {
                return false
            }

            advance()
            return true
        }

        fun readAttributes(): List<String> {
            if (type !== SlangLexer.LBRACKET) return emptyList()

            val stages = mutableListOf<String>()

            while (take(SlangLexer.LBRACKET)) {
                if (take(SlangLexer.LBRACKET)) {
                    readAttributeList(stages)
                    continue
                }
                val stage = readShaderStage()
                if (take(SlangLexer.RBRACKET)) {
                    stage?.let(stages::add)
                } else {
                    skipAttribute()
                }
            }

            return stages.distinct()
        }

        private fun readShaderStage(): String? {
            if (text != SHADER_ATTRIBUTE && text != SHADER_ATTRIBUTE_ALIAS) return null
            advance()
            if (!take(SlangLexer.LPAREN) || type !== SlangLexer.STRING) return null
            val stage = stageName(lexer.tokenText)
            advance()
            return if (take(SlangLexer.RPAREN)) stage else null
        }

        private fun readAttributeList(stages: MutableList<String>) {
            val initialSize = stages.size
            do {
                val stage = readShaderStage()
                if (type === SlangLexer.COMMA || type === SlangLexer.RBRACKET) stage?.let(stages::add)
                if (!seekAttributeSeparator()) break
            } while (take(SlangLexer.COMMA))

            if ((!take(SlangLexer.RBRACKET) || !take(SlangLexer.RBRACKET)) && stages.size > initialSize) {
                stages.subList(initialSize, stages.size).clear()
            }
        }

        private fun seekAttributeSeparator(): Boolean {
            while (type != null) {
                when (type) {
                    SlangLexer.COMMA, SlangLexer.RBRACKET -> return true
                    SlangLexer.LPAREN -> if (!skipGroup(SlangLexer.LPAREN, SlangLexer.RPAREN)) return false
                    SlangLexer.SEMICOLON, SlangLexer.LBRACE, SlangLexer.RBRACE, SlangLexer.DIRECTIVE -> return false
                    else -> advance()
                }
            }
            return false
        }

        private fun skipAttribute() {
            var depth = 1
            while (type != null && depth > 0) {
                when (type) {
                    SlangLexer.LBRACKET -> depth++
                    SlangLexer.RBRACKET -> depth--
                    SlangLexer.SEMICOLON, SlangLexer.LBRACE, SlangLexer.RBRACE -> {
                        if (depth == 1) {
                            return
                        }
                    }
                }
                advance()
            }
        }

        fun functionName(): TextRange? {
            var words = 0
            var angles = 0
            var name: TextRange? = null

            while (type != null) {
                when {
                    type === SlangLexer.LPAREN && angles == 0 -> return name.takeIf { words >= 2 }
                    text == "<" -> angles++
                    text == ">" && angles > 0 -> angles--
                    angles > 0 && (type === SlangLexer.COMMA || type === SlangLexer.NUMBER) -> Unit
                    type in DECLARATION_WORDS && text !in NON_FUNCTION_KEYWORDS -> {
                        if (angles == 0) {
                            words++
                            name = if (type in NAME_TOKENS) TextRange(lexer.tokenStart, lexer.tokenEnd) else null
                        }
                    }
                    text == ":" && angles == 0 -> {
                        // A single colon introduces a semantic or register, not a qualified name.
                        advance()
                        if (text != ":") return null
                        name = null
                    }
                    text == ":" || type === SlangLexer.DOT -> if (angles == 0) name = null
                    else -> return null
                }
                advance()
            }

            return null
        }

        fun readLiteralCondition(): Boolean? {
            var parentheses = 0
            while (take(SlangLexer.LPAREN)) parentheses++
            val result = when (text) {
                "0" -> false
                "1" -> true
                else -> return null
            }
            advance()
            repeat(parentheses) {
                if (!take(SlangLexer.RPAREN)) return null
            }
            return result.takeIf { type == null }
        }
    }

    private companion object {
        fun stageName(literal: String): String? {
            if (literal.length < 2 || literal.first() != '"' || literal.last() != '"') {
                return null
            }

            return when (val name = literal.substring(1, literal.lastIndex)) {
                "pixel" -> "fragment"
                "task" -> "amplification"
                "tesscontrol" -> "hull"
                "tesseval" -> "domain"
                else -> name.takeIf { it in STAGES }
            }
        }

        val NAME_TOKENS = setOf(SlangLexer.TYPE, SlangLexer.VARIABLE, SlangLexer.FUNCTION)
        val DECLARATION_WORDS = NAME_TOKENS + setOf(SlangLexer.KEYWORD, SlangLexer.BUILTIN_TYPE)

        val NON_FUNCTION_KEYWORDS =
            setOf("struct", "class", "interface", "enum", "namespace", "extension", "typedef", "typealias", "cbuffer", "tbuffer", "return")

        val FILE_DIRECTIVES = setOf("import", "__include", "module", "implementing")
        val FILE_DIRECTIVE_OPERANDS = NAME_TOKENS + setOf(SlangLexer.MODULE_NAME, SlangLexer.STRING, SlangLexer.DOT)
        val DECLARATION_MODIFIERS =
            setOf("public", "private", "internal", "export", "open", "sealed", "noncopyable", "static")
        val TYPE_ALIASES = setOf("typedef", "typealias")
        val TYPE_HEADER_STARTS = setOf("<", ":", "where")

        val STAGES =
            setOf(
                "vertex",
                "fragment",
                "compute",
                "geometry",
                "hull",
                "domain",
                "raygeneration",
                "intersection",
                "anyhit",
                "closesthit",
                "miss",
                "callable",
                "mesh",
                "amplification",
                "dispatch",
                "node",
            )

        // Keep unknown conditions for ordinary declaration classification. Both of their
        // branches may contain source-level entry points; only known dead code is hidden.
        fun withoutInactiveBranches(text: CharSequence, directives: List<Directive>): CharSequence {
            if (directives.isEmpty()) return text

            val conditionals = ArrayDeque<Conditional>()
            var masked: StringBuilder? = null
            var possiblyActive = true
            var codeStart = 0

            fun mask(start: Int, end: Int) {
                if (start >= end) return
                val result = masked ?: StringBuilder(text).also { masked = it }
                for (offset in start until end) {
                    if (!text[offset].isWhitespace()) result.setCharAt(offset, ' ')
                }
            }

            for ((name, _, hash, _, operand, end) in directives) {
                if (!possiblyActive) mask(codeStart, hash)
                val condition = when (name) {
                    "if", "elif" -> {
                        val expression = text.subSequence(operand, end).toString()
                        Cursor(expression.replace("\\\n", "")).readLiteralCondition()
                    }
                    else -> null
                }
                val conditional = conditionals.lastOrNull()
                val hideDirective = when (name) {
                    "if", "ifdef", "ifndef" -> {
                        val branch = Conditional(possiblyActive)
                        conditionals.addLast(branch)
                        possiblyActive = branch.takeBranch(condition)
                        !branch.uncertain
                    }
                    "elif", "elifdef", "elifndef", "else" -> if (conditional != null) {
                        val alternative = if (name == "else") true else condition
                        possiblyActive = conditional.takeBranch(alternative)
                        !conditional.uncertain
                    } else {
                        !possiblyActive
                    }
                    "endif" -> if (conditional != null) {
                        conditionals.removeLast()
                        possiblyActive = conditional.parentActive
                        !conditional.uncertain
                    } else {
                        !possiblyActive
                    }
                    else -> !possiblyActive
                }
                if (hideDirective) mask(hash, end)
                codeStart = end
            }

            if (!possiblyActive) mask(codeStart, text.length)
            return masked ?: text
        }
    }

    private class Conditional(val parentActive: Boolean) {
        private var canReachNext = parentActive
        var uncertain = false
            private set

        fun takeBranch(condition: Boolean?): Boolean {
            val possible = canReachNext && condition != false
            if (canReachNext && condition == null) uncertain = true
            if (condition == true) canReachNext = false
            return possible
        }
    }
}

private const val SHADER_ATTRIBUTE = "shader"
private const val SHADER_ATTRIBUTE_ALIAS = "Shader"
