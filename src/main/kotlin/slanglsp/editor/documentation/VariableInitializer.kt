package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import slanglsp.editor.typing.GenericResolver
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.forEachCodeToken

/** A complete source initializer suitable for a Quick Documentation snippet. */
internal class VariableInitializer private constructor(val range: TextRange) {
    fun appendTo(declaration: String, source: CharSequence): String {
        val expression = range.subSequence(source)
        val lastLineLength = declaration.length - declaration.lastIndexOf('\n') - 1
        if (lastLineLength + 3 + expression.length <= COLUMN_LIMIT || '\n' in expression) {
            return "$declaration = $expression"
        }

        return buildString {
            append(declaration).append(" =").append(INDENTED_BREAK)
            var lineStart = 0
            var splitAfter = 0
            var resumeAt = 0
            var previousEnd = 0
            var afterComma = false
            forEachCodeToken(expression, includeComments = true) { type, start, end ->
                // Only break at existing whitespace or after a comma, never inside a token.
                if ((start > previousEnd || afterComma) &&
                    (previousEnd - lineStart <= CONTINUATION_WIDTH || splitAfter <= lineStart)) {
                    splitAfter = previousEnd
                    resumeAt = start
                }
                if (end - lineStart > CONTINUATION_WIDTH && splitAfter > lineStart) {
                    append(expression, lineStart, splitAfter).append(INDENTED_BREAK)
                    lineStart = resumeAt
                }
                previousEnd = end
                afterComma = type === SlangLexer.COMMA
            }
            append(expression, lineStart, expression.length)
        }
    }

    companion object {
        fun after(declarator: PsiElement): VariableInitializer? {
            val equals = declarator.adjacentCodeToken()?.takeIf { it.textMatches("=") } ?: return null
            val first = equals.adjacentCodeToken() ?: return null

            val file = equals.containingFile
            val ceiling = equals.textOffset + MAX_SOURCE_LENGTH
            val generics by lazy(LazyThreadSafetyMode.NONE) { GenericResolver.committed(file) }
            val closers = ArrayDeque<String>()
            var count = 0
            var last: PsiElement? = null
            var token: PsiElement? = first
            while (token != null && token.textOffset <= ceiling && token.node.elementType !== SlangLexer.DIRECTIVE) {
                if (token.textRange.endOffset > ceiling) return null
                val word = token.text
                if (closers.isEmpty() && word in terminators) {
                    return last?.let { VariableInitializer(TextRange(first.textOffset, it.textRange.endOffset)) }
                }
                if (++count > MAX_TOKENS || word == ";") return null

                when (word) {
                    "(" -> closers.addLast(")")
                    "[" -> closers.addLast("]")
                    "{" -> closers.addLast("}")
                    ")", "]", "}" -> if (closers.removeLastOrNull() != word) return null
                    "<" -> if (closers.isEmpty()) {
                        val opening = generics.tokenAt(token.textOffset)
                        if (generics.isOpening(opening)) {
                            val closing = generics.closingIndex(opening)
                            if (closing < 0) return null
                            count += closing - opening
                            val offset = generics.tokenStart(closing)
                            if (count > MAX_TOKENS || offset >= ceiling) return null
                            token = file.findElementAt(offset) ?: return null
                        }
                    }
                }
                last = token
                token = token.adjacentCodeToken()
            }
            return null
        }

        private const val COLUMN_LIMIT = 80
        private const val CONTINUATION_WIDTH = COLUMN_LIMIT - 4
        private const val INDENTED_BREAK = "\n    "
        // clangd omits initializers above 200 tokens from C++ Quick Documentation.
        private const val MAX_TOKENS = 200
        private const val MAX_SOURCE_LENGTH = 16 * 1024
        private val terminators = setOf(",", ";", ")", "]", "}")
    }
}
