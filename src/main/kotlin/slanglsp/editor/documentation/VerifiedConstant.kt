package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Values come from slangd's hover; sizes are shown only for target-independent scalars or folded sizeof. */
internal object VerifiedConstant {
    data class SizeExpression(val bindingOffset: Int, val text: String)

    fun isConst(name: PsiElement, declaration: TextRange): Boolean {
        var token = name.containingFile.findElementAt(declaration.startOffset)
        while (token != null && token.textOffset < name.textOffset) {
            if (token.textMatches("const") || token.textMatches("let")) {
                return true
            }
            token = when (token.text) {
                "[" -> token.matchingCodeDelimiter("[", "]", limit = 512)?.adjacentCodeToken()
                "<" -> token.matchingCodeDelimiter("<", ">", limit = 512)?.adjacentCodeToken()
                else -> token.adjacentCodeToken()
            }
        }
        return false
    }

    fun enrich(
        definition: HoverDefinition,
        name: PsiElement,
        declaration: TextRange,
        serverSignature: String,
    ): HoverDefinition {
        if (!isConst(name, declaration)) {
            return definition
        }
        val value = foldedValue.find(serverSignature)?.groupValues?.get(1) ?: return definition
        val type = name.adjacentCodeToken(forward = false)?.text
        val size = scalarSizes[type]?.takeIf {
            // Only report the fixed byte width of a plain scalar, not target-specific layouts.
            declaration.endOffset == name.textRange.endOffset
        }
        return definition.copy(constantValue = value, constantSize = size)
    }

    fun sizeExpressionAt(file: PsiFile, offset: Int): SizeExpression? {
        val operator = file.findElementAt(offset)?.takeIf { it.textMatches("sizeof") } ?: return null
        val equals = operator.adjacentCodeToken(forward = false)?.takeIf { it.textMatches("=") } ?: return null
        val name = equals.adjacentCodeToken(forward = false)?.takeIf(::isSlangIdentifier) ?: return null
        val declaration = variableDeclarationRange(name)?.takeIf { isConst(name, it) } ?: return null
        val expression = directSizeof(name, declaration) ?: return null
        val source = file.viewProvider.contents
        return SizeExpression(name.textOffset, source.subSequence(expression.startOffset, expression.endOffset).toString())
    }

    private fun directSizeof(name: PsiElement, declaration: TextRange): TextRange? {
        // A narrowed, converted, or otherwise modified result isn't necessarily the size in bytes.
        if (name.adjacentCodeToken(forward = false)?.text !in sizeTypes || declaration.endOffset != name.textRange.endOffset) {
            return null
        }
        val equals = name.adjacentCodeToken()?.takeIf { it.textMatches("=") } ?: return null
        val operator = equals.adjacentCodeToken()?.takeIf { it.textMatches("sizeof") } ?: return null
        val opening = operator.adjacentCodeToken()?.takeIf { it.textMatches("(") } ?: return null
        val close = opening.matchingCodeDelimiter("(", ")", limit = 512) ?: return null
        if (close.adjacentCodeToken()?.textMatches(";") != true) {
            return null
        }
        return TextRange(operator.textOffset, close.textRange.endOffset)
    }

    private val sizeTypes = setOf("int", "uint", "int32_t", "uint32_t", "int64_t", "uint64_t")
    // Slang's Fundamental Types reference specifies natural widths for these, unlike bool.
    private val scalarSizes = mapOf(
        "int8_t" to "1", "uint8_t" to "1",
        "int16_t" to "2", "uint16_t" to "2", "half" to "2", "float16_t" to "2",
        "int" to "4", "uint" to "4", "int32_t" to "4", "uint32_t" to "4", "float" to "4", "float32_t" to "4",
        "int64_t" to "8", "uint64_t" to "8", "double" to "8", "float64_t" to "8",
    )
    private val foldedValue = Regex(""" = (true|false|[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?(?:[fF]|[uU][lL]?|[lL][uU]?)?)$""")
}
