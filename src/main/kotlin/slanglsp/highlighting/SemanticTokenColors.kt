package slanglsp.highlighting

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.Strings
import com.intellij.psi.tree.IElementType
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SymbolKind
import slanglsp.analysis.sourceNameEnd
import slanglsp.language.SlangLexer
import slanglsp.language.isCallableKeyword
import slanglsp.language.isSlangIdentifierToken
import slanglsp.language.isSlangTrivia
import slanglsp.server.protocol.ProtocolTextLines

private val namedSemanticTypes = setOf(
    "type", "class", "struct", "interface", "enum", "typeParameter", "namespace", "parameter",
    "variable", "property", "enumMember", "function", "method", "macro", "keyword", "modifier",
)

internal fun semanticHighlights(
    text: CharSequence,
    legend: SemanticTokensLegend,
    data: List<Int>,
    symbols: List<DocumentSymbol>,
): Map<TextRange, TextAttributesKey> =
    checkNotNull(colorTokens(text, legend, data, symbols, localFields = null))

/** Skip document symbols only when the source and semantic tokens explain all declaration colors. */
internal fun localSemanticHighlights(
    text: CharSequence,
    legend: SemanticTokensLegend,
    data: List<Int>,
): Map<TextRange, TextAttributesKey>? {
    val fields = localFieldRanges(text) ?: return null
    return colorTokens(text, legend, data, emptyList(), fields)
}

private fun colorTokens(
    text: CharSequence,
    legend: SemanticTokensLegend,
    data: List<Int>,
    symbols: List<DocumentSymbol>,
    localFields: List<TextRange>?,
): Map<TextRange, TextAttributesKey>? {
    val lines = ProtocolTextLines(text)
    val colors = mutableMapOf<TextRange, TextAttributesKey>()
    val lexical = SemanticSourceTokens(text)
    val shadowingFunctions = symbols.mapNotNullTo(hashSetOf()) {
        it.name.takeIf { name -> it.kind == SymbolKind.Function && isCallableKeyword(name, 0, name.length) }
    }
    var readonlyBits = 0
    for ((bit, modifier) in legend.tokenModifiers.withIndex()) {
        if (bit >= Int.SIZE_BITS) break
        if (modifier == "readonly") readonlyBits = readonlyBits or (1 shl bit)
    }

    var line = 0
    var column = 0
    for (index in 0 until data.size - 4 step 5) {
        ProgressManager.checkCanceled()
        val lineDelta = data[index]
        val columnDelta = data[index + 1]
        if (lineDelta < 0 || columnDelta < 0) break

        line += lineDelta
        column = if (lineDelta == 0) column + columnDelta else columnDelta
        val start = lines.offsetOrInvalid(line, column)
        if (start < 0) continue
        val length = data[index + 2]
        if (length !in 1..text.length - start) continue

        val type = legend.tokenTypes.getOrNull(data[index + 3]) ?: continue
        var color = semanticColor(type, readonly = data[index + 4] and readonlyBits != 0) ?: continue
        if (localFields != null && type == "macro") return null
        if (type in namedSemanticTypes) {
            lexical.advanceTo(start)
            // Some slangd tokens include an entire declarator. Keep its lexical name and let
            // syntax highlighting supply the punctuation and independent tokens in the suffix.
            val nameEnd = lexical.nameEnd(start)
            if (nameEnd < 0) continue
            // These operators are syntax keywords even when slangd reports them as functions.
            if (isCallableKeyword(text, start, nameEnd) && !lexical.followsQualifier()) {
                if (localFields != null && lexical.canHaveReturnType() && lexical.followsNameWithArguments()) {
                    // This spelling may be a user declaration rather than a built-in operator.
                    return null
                }
                if (shadowingFunctions.isEmpty() || text.subSequence(start, nameEnd).toString() !in shadowingFunctions) {
                    continue
                }
            }
            if (localFields != null && color == SyntaxColors.TYPE_NAME &&
                (lexical.canHaveReturnType() || start + length > nameEnd) && lexical.followsNameWithArguments()
            ) {
                if (!lexical.hasExplicitReturnType() || lexical.declaratorSuffix() != '(') return null
                color = SyntaxColors.FUNCTION
            }
            val field = type == "variable" && lexical.followsValueDot()
            if (type == "variable" || type == "parameter" || type == "property") {
                lexical.markValue()
            }
            colors[TextRange(start, minOf(start + length, nameEnd))] = if (field) SyntaxColors.FIELD else color
        } else {
            val end = lines.offsetOrInvalid(line, column + length)
            if (end < 0) continue
            colors[TextRange(start, end)] = color
        }
    }

    fun applyDeclarationColors(symbol: DocumentSymbol) {
        ProgressManager.checkCanceled()
        if (symbol.kind == SymbolKind.Field || symbol.kind == SymbolKind.Function) {
            val selection = symbol.selectionRange?.start
            val start = selection?.let { lines.offsetOrInvalid(it.line, it.character) } ?: -1
            val end = symbol.sourceNameEnd(text, start)
            if (end >= 0) {
                val range = TextRange(start, end)
                if (symbol.kind == SymbolKind.Field) {
                    colors[range] = SyntaxColors.FIELD
                } else if (symbol.kind == SymbolKind.Function && colors[range] == SyntaxColors.TYPE_NAME) {
                    // The same leaked type token can misclassify the function name itself.
                    colors[range] = SyntaxColors.FUNCTION
                }
            }
        }
        symbol.children.orEmpty().forEach(::applyDeclarationColors)
    }
    if (localFields != null) {
        for (range in localFields) colors[range] = SyntaxColors.FIELD
    } else {
        symbols.forEach(::applyDeclarationColors)
    }
    return colors
}

/** Walk the same lexer as the editor in order, using the immutable text sent to slangd. */
private class SemanticSourceTokens(private val text: CharSequence) {
    private val lexer = SlangLexer().apply { start(text) }
    private var previous = Token()
    private var beforePrevious = Token()
    private var currentIsValue = false

    private class Token {
        var start = -1
        var end = -1
        var type: IElementType? = null
        var isValue = false
    }

    fun advanceTo(offset: Int) {
        while (lexer.tokenStart < offset) {
            val type = lexer.tokenType ?: break
            if (!type.isSlangTrivia()) {
                val reused = beforePrevious
                beforePrevious = previous
                previous = reused
                previous.start = lexer.tokenStart
                previous.end = lexer.tokenEnd
                previous.type = type
                previous.isValue = currentIsValue
            }
            currentIsValue = false
            lexer.advance()
        }
    }

    fun nameEnd(start: Int): Int {
        if (lexer.tokenStart != start || lexer.tokenType == null) return -1

        val first = text[start]
        return if (first.isLetter() || first == '_') lexer.tokenEnd else -1
    }

    fun markValue() {
        currentIsValue = true
    }

    fun hasExplicitReturnType(): Boolean =
        previous.type === SlangLexer.BUILTIN_TYPE ||
            previous.type === SlangLexer.KEYWORD && previous.end - previous.start == 4 &&
            (Strings.startsWith(text, previous.start, "void") || Strings.startsWith(text, previous.start, "func"))

    fun canHaveReturnType(): Boolean = hasExplicitReturnType() ||
        previous.type?.isSlangIdentifierToken() == true && !previous.isValue ||
        previous.type === SlangLexer.OPERATOR && text[previous.start] in returnTypeSuffixes

    fun followsNameWithArguments(): Boolean {
        val suffix = declaratorSuffix()
        return suffix == '(' || suffix == '<' || suffix == '/' && hasCommentBeforeArguments()
    }

    fun declaratorSuffix(): Char? {
        var offset = lexer.tokenEnd
        while (offset < text.length && text[offset].isWhitespace()) offset++
        return text.getOrNull(offset)
    }

    private fun hasCommentBeforeArguments(): Boolean {
        val lookahead = SlangLexer()
        lookahead.start(text, lexer.tokenEnd, text.length, 0)
        while (lookahead.tokenType.isSlangTrivia()) {
            ProgressManager.checkCanceled()
            lookahead.advance()
        }
        if (lookahead.tokenType == null) return false
        return lookahead.tokenType === SlangLexer.LPAREN || text[lookahead.tokenStart] == '<'
    }

    fun followsQualifier(): Boolean {
        val token = previous
        if (token.type == null) return false
        if (token.type === SlangLexer.DOT && token.end - token.start == 1) return true

        val left = beforePrevious
        return left.type != null && left.end == token.start && token.end - left.start == 2 && text.startsWith("::", left.start)
    }

    fun followsValueDot(): Boolean {
        val dot = previous
        val receiver = beforePrevious
        if (receiver.type == null || dot.type !== SlangLexer.DOT || dot.end - dot.start != 1) return false

        return receiver.isValue || receiver.type === SlangLexer.RPAREN || receiver.type === SlangLexer.RBRACKET ||
            receiver.end - receiver.start == 4 && text.startsWith("this", receiver.start)
    }
}

private val returnTypeSuffixes = setOf('>', '*', '&')
