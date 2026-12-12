package slanglsp.language

import com.intellij.lexer.LexerBase
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.Strings
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap

class SlangLexer(private val highlightDeclarations: Boolean) : LexerBase() {
    constructor() : this(highlightDeclarations = false)

    private var buffer: CharSequence? = null
    private var endOffset = 0
    private var position = 0
    private var tokenStart = 0
    private var tokenEnd = 0
    private var tokenType: IElementType? = null
    private var state = 0
    private var tokenState = 0
    private val operands = if (highlightDeclarations) CallableOperandScanner() else null
    private val attributes = operands?.let(::AttributeLookahead)
    private val fields = if (highlightDeclarations) FieldLookahead() else null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.endOffset = endOffset
        this.position = startOffset
        this.state = initialState
        operands?.reset(buffer, startOffset)
        attributes?.restart(buffer, startOffset, endOffset, attributeDistance(initialState))
        fields?.restart(buffer, startOffset, endOffset, initialState ushr FIELD_SHIFT)
        advance()
    }

    override fun getState(): Int {
        return tokenState
    }

    override fun getTokenType(): IElementType? {
        return tokenType
    }

    override fun getTokenStart(): Int {
        return tokenStart
    }

    override fun getTokenEnd(): Int {
        return tokenEnd
    }

    override fun advance() {
        if (position >= endOffset) {
            tokenType = null
            return
        }

        tokenState = state
        state = state and LEXICAL_STATE_MASK
        tokenStart = position
        val c = buffer!![position]
        var nextState = 0

        if (Character.isWhitespace(c)) {
            nextState = state
            while (position < endOffset && Character.isWhitespace(buffer!![position])) {
                position++
            }
            tokenType = TokenType.WHITE_SPACE
        } else if (c == '/' && position + 1 < endOffset && buffer!![position + 1] == '/') {
            nextState = state
            while (position < endOffset) {
                if (buffer!![position] == '\n') {
                    val lineEnd = if (buffer!![position - 1] == '\r') position - 1 else position
                    if (buffer!![lineEnd - 1] != '\\') break
                }
                position++
            }
            tokenType = COMMENT
        } else if (c == '/' && position + 1 < endOffset && buffer!![position + 1] == '*') {
            nextState = state
            position += 2

            while (position < endOffset) {
                if (buffer!![position] == '*' && position + 1 < endOffset && buffer!![position + 1] == '/') {
                    position += 2
                    break
                }

                position++
            }

            tokenType = BLOCK_COMMENT
        } else if (c == 'R' && peek(1) == '"') {
            position = (rawStringEnd(buffer!!, position + 1) ?: endOffset).coerceAtMost(endOffset)
            tokenType = STRING
        } else if (c == '"' || c == '\'') {
            position++

            while (position < endOffset && buffer!![position] != c) {
                if (buffer!![position] == '\\' && position + 1 < endOffset) {
                    position++
                }
                position++
            }

            if (position < endOffset) {
                position++
            }
            tokenType = STRING
        } else if (isDigit(c) || (c == '.' && isDigit(peek(1)))) {
            readNumber()
            tokenType = NUMBER
        } else if (c == '#') {
            do {
                position++
            } while (position < endOffset && (buffer!![position] == ' ' || buffer!![position] == '\t'))

            while (position < endOffset && Character.isLetter(buffer!![position])) {
                position++
            }
            tokenType = DIRECTIVE
        } else if (Character.isLetter(c) || c == '_') {
            while (position < endOffset &&
                (Character.isLetterOrDigit(buffer!![position]) || buffer!![position] == '_')) {
                position++
            }
            if (state == MODULE_PATH) {
                while (position + 1 < endOffset &&
                    buffer!![position] == '.' &&
                    (Character.isLetter(buffer!![position + 1]) || buffer!![position + 1] == '_')) {
                    do {
                        position++
                    } while (position < endOffset &&
                        (Character.isLetterOrDigit(buffer!![position]) || buffer!![position] == '_'))
                }

                tokenType = MODULE_NAME
            } else if (isBuiltinType(buffer!!, tokenStart, position)) {
                tokenType = BUILTIN_TYPE
            } else {
                val source = buffer!!
                val hash = Strings.stringHashCode(source, tokenStart, position)
                val keyword = KEYWORDS[hash]?.firstOrNull {
                    it.length == position - tokenStart && Strings.startsWith(source, tokenStart, it)
                }
                if (keyword != null) {
                    tokenType = if (highlightDeclarations && keyword == "__init") FUNCTION else KEYWORD
                    if (keyword == "import" || keyword == "module" || keyword == "implementing") {
                        nextState = MODULE_PATH
                    }
                } else {
                    var peek = position

                    while (peek < endOffset && Character.isWhitespace(buffer!![peek])) {
                        peek++
                    }

                    val suffix = if (peek < endOffset) source[peek] else null
                    tokenType = when {
                        suffix == '(' -> FUNCTION
                        state == MEMBER_ACCESS -> {
                            // Leave exact resolution (for example, enum members) to semantic highlighting.
                            if ((suffix == '<' || suffix == '/') && operands?.hasArgumentsAfter(source, peek, endOffset) == true) {
                                FUNCTION
                            } else {
                                FIELD
                            }
                        }
                        Character.isUpperCase(c) -> TYPE
                        else -> VARIABLE
                    }
                }
            }
        } else {
            position++
            if (c == '.' && peek(0) == '.') {
                position++
                if (peek(0) == '.') {
                    position++
                }
            } else if (c == '.' && highlightDeclarations) {
                nextState = MEMBER_ACCESS
            }

            tokenType =
                when (c) {
                    '{' -> LBRACE
                    '}' -> RBRACE
                    '[' -> LBRACKET
                    ']' -> RBRACKET
                    '(' -> LPAREN
                    ')' -> RPAREN
                    ',' -> COMMA
                    '.' -> DOT
                    ';' -> SEMICOLON
                    '+',
                    '-',
                    '*',
                    '/',
                    '%',
                    '=',
                    '!',
                    '<',
                    '>',
                    '&',
                    '|',
                    '^',
                    '~',
                    '?',
                    ':' -> OPERATOR
                    else -> TEXT
                }
        }

        state = if (highlightDeclarations) callableHighlighting(nextState) else nextState
        if (attributes != null && (attributeDistance(tokenState) != 0 || tokenType === LBRACKET)) {
            tokenType = attributes.color(buffer!!, tokenStart, endOffset, tokenType)
            state = state or (attributes.distance(position) shl ATTRIBUTE_SHIFT)
        }
        if (fields != null && (tokenState ushr FIELD_SHIFT != 0 || tokenType === KEYWORD)) {
            tokenType = fields.color(buffer!!, tokenStart, position, endOffset, tokenType)
            state = state or (fields.distance(position) shl FIELD_SHIFT)
        }
        tokenEnd = position
    }

    private fun callableHighlighting(nextState: Int): Int {
        val source = buffer!!
        when (tokenType) {
            KEYWORD -> if (isCallableKeyword(source, tokenStart, position)) {
                return CALLABLE_OPEN
            }
            LPAREN -> if (state == CALLABLE_OPEN) {
                val start = checkNotNull(operands).findStart(source, position, endOffset)
                return if (start >= 0) CALLABLE_OPERAND + start - position else 0
            }
        }
        if (state == CALLABLE_OPERAND && tokenType.isCallableName()) {
            tokenType = FUNCTION
        }
        // The nonzero state keeps incremental highlighting anchored before the lookahead.
        return when {
            state > CALLABLE_OPERAND -> (state - (position - tokenStart)).takeIf { it >= CALLABLE_OPERAND } ?: 0
            state == CALLABLE_OPEN && tokenType.isSlangTrivia() -> state
            else -> nextState
        }
    }

    private fun peek(distance: Int): Char {
        val index = position + distance
        return if (index < endOffset) buffer!![index] else '\u0000'
    }

    private fun readNumber() {
        var base = 10
        if (peek(0) == '0' && (peek(1) == 'x' || peek(1) == 'X')) {
            base = 16
            position += 2
        } else if (peek(0) == '0' && (peek(1) == 'b' || peek(1) == 'B')) {
            base = 2
            position += 2
        }

        readDigits(base)
        // Preserve scalar swizzles and range punctuation instead of swallowing their dots.
        if (peek(0) == '.' && peek(1) != '.' && peek(1) != 'x' && peek(1) != 'r') {
            position++
            readDigits(base)
        }

        val exponent = peek(0)
        if ((base == 10 && (exponent == 'e' || exponent == 'E')) ||
            (base == 16 && (exponent == 'p' || exponent == 'P'))) {
            position++
            if (peek(0) == '+' || peek(0) == '-') {
                position++
            }
            readDigits(10)
        }
        // Like slangd, keep suffixes in the literal and let the compiler validate them.
        while (isDigit(peek(0)) || (peek(0) in 'a'..'z') || (peek(0) in 'A'..'Z') || peek(0) == '_') {
            position++
        }
    }

    private fun readDigits(base: Int) {
        while (isDigit(peek(0)) || (base == 16 && ((peek(0) in 'a'..'f') || (peek(0) in 'A'..'F')))) {
            position++
        }
    }

    override fun getBufferSequence(): CharSequence {
        return buffer!!
    }

    override fun getBufferEnd(): Int {
        return endOffset
    }

    companion object {
        private const val MODULE_PATH = 1
        private const val CALLABLE_OPEN = 2
        private const val MEMBER_ACCESS = 3
        private const val CALLABLE_OPERAND = 4
        // The low bits store the lexical state; the higher bits store the two lookahead anchors.
        private const val ATTRIBUTE_SHIFT = 11
        private const val FIELD_SHIFT = 22
        private const val LEXICAL_STATE_MASK = (1 shl ATTRIBUTE_SHIFT) - 1

        private fun attributeDistance(state: Int): Int = (state ushr ATTRIBUTE_SHIFT) and LEXICAL_STATE_MASK

        private fun isBuiltinType(text: CharSequence, start: Int, end: Int): Boolean {
            if (end - start !in 3..9) return false
            val base = when (text[start]) {
                'i' -> "int"
                'f' -> "float"
                'u' -> "uint"
                'b' -> "bool"
                'h' -> "half"
                'd' -> "double"
                else -> return false
            }
            var suffix = start + base.length
            if (suffix > end || !text.startsWith(base, start)) return false
            if (suffix < end && text[suffix] in '1'..'4') suffix++
            return suffix == end || suffix + 2 == end && text[suffix] == 'x' && text[suffix + 1] in '1'..'4'
        }

        val MODULE_NAME: IElementType = IElementType("MODULE_NAME", SlangLanguage.INSTANCE)
        val KEYWORD: IElementType = IElementType("KEYWORD", SlangLanguage.INSTANCE)
        val BUILTIN_TYPE: IElementType = IElementType("BUILTIN_TYPE", SlangLanguage.INSTANCE)
        val DIRECTIVE: IElementType = IElementType("DIRECTIVE", SlangLanguage.INSTANCE)
        val OPERATOR: IElementType = IElementType("OPERATOR", SlangLanguage.INSTANCE)
        val LBRACE: IElementType = IElementType("LBRACE", SlangLanguage.INSTANCE)
        val RBRACE: IElementType = IElementType("RBRACE", SlangLanguage.INSTANCE)
        val LBRACKET: IElementType = IElementType("LBRACKET", SlangLanguage.INSTANCE)
        val RBRACKET: IElementType = IElementType("RBRACKET", SlangLanguage.INSTANCE)
        val LPAREN: IElementType = IElementType("LPAREN", SlangLanguage.INSTANCE)
        val RPAREN: IElementType = IElementType("RPAREN", SlangLanguage.INSTANCE)
        val COMMA: IElementType = IElementType("COMMA", SlangLanguage.INSTANCE)
        val DOT: IElementType = IElementType("DOT", SlangLanguage.INSTANCE)
        val SEMICOLON: IElementType = IElementType("SEMICOLON", SlangLanguage.INSTANCE)
        val TYPE: IElementType = IElementType("TYPE", SlangLanguage.INSTANCE)
        val FUNCTION: IElementType = IElementType("FUNCTION", SlangLanguage.INSTANCE)
        @JvmField val VARIABLE: IElementType = IElementType("VARIABLE", SlangLanguage.INSTANCE)
        val FIELD: IElementType = IElementType("FIELD", SlangLanguage.INSTANCE)
        val STRING: IElementType = IElementType("STRING", SlangLanguage.INSTANCE)
        @JvmField val NUMBER: IElementType = IElementType("NUMBER", SlangLanguage.INSTANCE)
        val COMMENT: IElementType = IElementType("COMMENT", SlangLanguage.INSTANCE)
        val BLOCK_COMMENT: IElementType = IElementType("BLOCK_COMMENT", SlangLanguage.INSTANCE)
        val TEXT: IElementType = IElementType("TEXT", SlangLanguage.INSTANCE)

        // Lexical keywords mirror the official VS Code grammar; slangd does not emit all of them.
        private val KEYWORDS = Int2ObjectOpenHashMap(
            listOf(
                "struct",
                "interface",
                "enum",
                "extension",
                "typealias",
                "associatedtype",
                "func",
                "functype",
                "let",
                "var",
                "void",
                "return",
                "if",
                "else",
                "for",
                "while",
                "do",
                "switch",
                "case",
                "default",
                "break",
                "continue",
                "static",
                "const",
                "true",
                "false",
                "in",
                "out",
                "inout",
                "__init",
                "operator",
                "public",
                "private",
                "protected",
                "internal",
                "import",
                "__include",
                "module",
                "implementing",
                "property",
                "get",
                "set",
                "yield",
                "defer",
                "as",
                "is",
                "reinterpret",
                "sizeof",
                "alignof",
                "typeof",
                "groupshared",
                "uniform",
                "inline",
                "extern",
                "export",
                "namespace",
                "using",
                "typedef",
                "this",
                "discard",
                "null",
                "nullptr",
                "mutating",
                "nonmutating",
                "try",
                "throw",
                "throws",
                "catch",
                "spirv_asm",
                "__target_switch",
                "__stage_switch",
                "__intrinsic_asm",
                "__GPU_FOREACH",
                "dynamic_uniform",
                "shared",
                "volatile",
                "coherent",
                "restrict",
                "readonly",
                "writeonly",
                "override",
                "__extern_cpp",
                "param",
                "require",
                "row_major",
                "column_major",
                "nointerpolation",
                "noperspective",
                "linear",
                "sample",
                "centroid",
                "precise",
                "ref",
                "__ref",
                "__constref",
                "dyn",
                "some",
                "implicit",
                "noncopyable",
                "constexpr",
                "highp",
                "lowp",
                "mediump",
                "__builtin",
                "__global",
                "point",
                "line",
                "triangle",
                "lineadj",
                "triangleadj",
                "vertices",
                "indices",
                "primitives",
                "payload",
                "__prefix",
                "__postfix",
                "__exported",
                "layout",
                "hitAttributeEXT",
                "__intrinsic_op",
                "__target_intrinsic",
                "__specialized_for_target",
                "__glsl_extension",
                "__glsl_version",
                "__spirv_version",
                "__wgsl_extension",
                "__cuda_sm_version",
                "__builtin_type",
                "__builtin_requirement",
                "__magic_type",
                "__magic_enum",
                "__intrinsic_type",
                "__implicit_conversion",
                "__attributeTarget",
                "This",
                "countof",
                "no_diff",
                "fwd_diff",
                "bwd_diff",
                "__fwd_diff",
                "__bwd_diff",
                "__dispatch_kernel",
                "__func_extension",
                "__func_as_type",
                "__apply",
                "each",
                "expand",
                "optional",
                "nonempty",
                "__return_val",
                "__first",
                "__last",
                "__trimFirst",
                "__trimLast",
                "__packBranch",
                "__getAddress",
                "__floatAsInt",
            ).groupBy(String::hashCode).mapValues { (_, names) -> names.toTypedArray() },
        )

        private fun isDigit(c: Char): Boolean {
            return c in '0'..'9'
        }
    }
}

private val callableKeywords = arrayOf(
    "fwd_diff", "bwd_diff", "__fwd_diff", "__bwd_diff", "__dispatch_kernel", "__func_as_type", "__apply",
)

private fun IElementType?.isCallableName(): Boolean =
    this === SlangLexer.VARIABLE || this === SlangLexer.TYPE || this === SlangLexer.FUNCTION

internal fun IElementType?.isSlangTrivia(): Boolean =
    this === TokenType.WHITE_SPACE || this === SlangLexer.COMMENT || this === SlangLexer.BLOCK_COMMENT

internal fun isCallableKeyword(source: CharSequence, start: Int, end: Int): Boolean =
    matchesName(source, start, end, callableKeywords)

/** Find the terminal name of a bare, qualified, or specialized callable operand. */
internal fun callableOperand(source: CharSequence, start: Int, end: Int = source.length): TextRange? {
    val scanner = CallableOperandScanner()
    val found = scanner.findStart(source, start, end)
    return if (found >= 0) TextRange(found, scanner.nameEnd) else null
}

/** The color pass only needs an offset; reuse the plain lexer for every speculative scan. */
internal class CallableOperandScanner {
    private val lexer = SlangLexer()
    var nameEnd = 0
        private set

    fun findStart(source: CharSequence, start: Int, end: Int): Int {
        startLookahead(source, start, end)
        while (lexer.tokenType.isCallableName() ||
            lexer.tokenType === SlangLexer.KEYWORD && isCallableKeyword(source, lexer.tokenStart, lexer.tokenEnd)
        ) {
            val nameStart = lexer.tokenStart
            val endOfName = lexer.tokenEnd
            lexer.advance()
            skipTrivia()
            if (!skipTypeArguments()) return -1

            if (at(')') || at(',') || at('(')) {
                nameEnd = endOfName
                return nameStart
            }
            if (at(':')) {
                lexer.advance()
                if (!at(':')) return -1
            } else if (!at('.')) {
                return -1
            }
            lexer.advance()
            skipTrivia()
        }
        return -1
    }

    fun hasArgumentsAfter(source: CharSequence, start: Int, end: Int): Boolean {
        startLookahead(source, start, end)
        return skipTypeArguments() && at('(')
    }

    fun reset(source: CharSequence, offset: Int) {
        // A reused highlighter must not retain its previous buffer through the speculative lexer.
        lexer.start(source, offset, offset, 0)
    }

    private fun startLookahead(source: CharSequence, start: Int, end: Int) {
        // Keep speculative highlighting bounded while a call is incomplete.
        lexer.start(source, start, start + minOf(end - start, MAX_LOOKAHEAD))
        skipTrivia()
    }

    private fun skipTypeArguments(): Boolean {
        if (!at('<')) return true

        var depth = 1
        lexer.advance()
        while (depth > 0) {
            if (lexer.tokenType == null || at(';') || at('{') || at('}')) return false
            if (at('<')) depth++
            if (at('>')) depth--
            lexer.advance()
        }
        skipTrivia()
        return true
    }

    private fun skipTrivia() {
        while (lexer.tokenType.isSlangTrivia()) {
            lexer.advance()
        }
    }

    private fun at(char: Char): Boolean =
        lexer.tokenType != null && lexer.tokenEnd - lexer.tokenStart == 1 && lexer.bufferSequence[lexer.tokenStart] == char

    private companion object {
        const val MAX_LOOKAHEAD = 1024
    }
}

internal fun matchesName(source: CharSequence, start: Int, end: Int, names: Array<String>): Boolean =
    names.any { it.length == end - start && Strings.startsWith(source, start, it) }
