package slanglsp.editor.initializers

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.CallSite
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Source model for positional struct initializers. Unknown field order means no hints. */
internal object BraceInitializers {
    data class Field(val type: String, val name: String)

    data class DeclaredType(val offset: Int, val name: String)

    /** An untyped slot is a candidate for contextual typing by an enclosing call. */
    data class Slot(val opening: Int, val declaredType: DeclaredType?, val index: Int) {
        fun withFields(fields: List<Field>?): Active? =
            fields?.takeIf { index in it.indices }?.let { Active(this, it) }

        fun enclosingCall(file: PsiFile): CallSite? {
            if (declaredType != null) {
                return null
            }
            val separator = file.findElementAt(opening)?.adjacentCodeToken(forward = false) ?: return null
            return CallSite.at(file, opening)?.takeIf { it.argumentStartOffset == separator.textRange.endOffset }
        }
    }

    data class Active(val slot: Slot, val fields: List<Field>) {
        val opening: Int get() = slot.opening
        val index: Int get() = slot.index
    }

    data class Hint(val offset: Int, val name: String)

    fun localFields(file: PsiFile, slot: Slot): List<Field>? = slot.declaredType?.let { structures(file)[it.name] }

    fun fieldsAtDeclaration(file: PsiFile, offset: Int, typeName: String): List<Field>? {
        val name = file.findElementAt(offset)?.takeIf { it.textMatches(typeName) && isSlangIdentifier(it) } ?: return null
        if (name.adjacentCodeToken(forward = false)?.textMatches("struct") != true) {
            return null
        }
        return structures(file)[typeName]
    }

    fun slotAt(file: PsiFile, offset: Int): Slot? {
        if (offset <= 0) {
            return null
        }
        var token = file.findElementAt(offset - 1) ?: return null
        if (token.textOffset < offset && token.textRange.endOffset > offset) {
            token = token.adjacentCodeToken(forward = false) ?: return null
        }
        val closers = ArrayDeque<String>()
        var index = 0
        var current: PsiElement? = token
        while (current != null) {
            when (val text = current.text) {
                "}", ")", "]" -> closers.addLast(openings.getValue(text))
                "{", "(", "[" -> {
                    if (closers.isNotEmpty()) {
                        if (closers.removeLast() != text) {
                            return null
                        }
                    } else if (text == "{") {
                        val type = typeAt(current)?.let { DeclaredType(it.textOffset, it.text) }
                        if (type == null && current.adjacentCodeToken(forward = false)?.text !in argumentDelimiters) {
                            return null
                        }
                        return Slot(current.textOffset, type, index)
                    } else {
                        // Inside an unfinished nested expression: leave its own Parameter Info alone.
                        return null
                    }
                }
                "," -> if (closers.isEmpty()) index++
                ";", "<", ">" -> if (closers.isEmpty()) return null
            }
            current = current.adjacentCodeToken(forward = false)
        }
        return null
    }

    fun hints(file: PsiFile): List<Hint> = buildList {
        var token = file.firstChild
        while (token != null) {
            if (token.node.elementType === SlangLexer.LBRACE) {
                val fields = typeAt(token)?.let { structures(file)[it.text] }
                if (fields != null) {
                    addAll(entries(token, fields.size).orEmpty().mapIndexed { index, offset ->
                        Hint(offset, fields[index].name)
                    })
                }
            }
            token = token.adjacentCodeToken()
        }
    }

    private fun typeAt(opening: PsiElement): PsiElement? {
        val equals = opening.adjacentCodeToken(forward = false)?.takeIf { it.textMatches("=") } ?: return null
        val last = equals.adjacentCodeToken(forward = false) ?: return null
        val previous = last.adjacentCodeToken(forward = false) ?: return null
        return if (previous.textMatches(":")) {
            val name = previous.adjacentCodeToken(forward = false)?.takeIf(::isBindingName) ?: return null
            if (!isSlangIdentifier(last) || name.adjacentCodeToken(forward = false)?.text !in bindings) {
                return null
            }
            last
        } else {
            previous.takeIf {
                isBindingName(last) && isSlangIdentifier(it) && it.adjacentCodeToken(forward = false)?.text !in qualifiedTypePrefix
            }
        }
    }

    // The lexer highlights contextual words such as `some` as keywords even in a binding name.
    private fun isBindingName(token: PsiElement): Boolean =
        isSlangIdentifier(token) || token.node.elementType === SlangLexer.KEYWORD

    /** Split only complete lists. Commas in calls, subscripts and nested lists aren't field separators. */
    private fun entries(opening: PsiElement, count: Int): List<Int>? {
        val offsets = mutableListOf<Int>()
        var token = opening.adjacentCodeToken()
        var start = true
        while (token != null) {
            when (val text = token.text) {
                "}" -> return offsets.takeIf { token.adjacentCodeToken()?.text in listTerminators }
                ";", "<", ">", ")", "]" -> return null
                "," -> {
                    if (start) {
                        return null
                    }
                    start = true
                }
                else -> {
                    if (start) {
                        if (offsets.size == count) {
                            return null
                        }
                        offsets.add(token.textOffset)
                        start = false
                    }
                    val end = closings[text]
                    if (end != null) {
                        token = token.matchingCodeDelimiter(text, end) ?: return null
                    }
                }
            }
            token = token.adjacentCodeToken()
        }
        return null
    }

    private fun structures(file: PsiFile): Map<String, List<Field>?> = CachedValuesManager.getCachedValue(file) {
        val result = hashMapOf<String, List<Field>?>()
        var token = file.firstChild
        var depth = 0
        var conditionalDepth = 0
        while (token != null) {
            ProgressManager.checkCanceled()
            when (token.node.elementType) {
                SlangLexer.LBRACE -> depth++
                SlangLexer.RBRACE -> depth--
                SlangLexer.DIRECTIVE -> when (token.text.removePrefix("#").trim()) {
                    "if", "ifdef", "ifndef" -> conditionalDepth++
                    "endif" -> conditionalDepth--
                }
                SlangLexer.KEYWORD -> {
                    val kind = token.text
                    if (kind in namedTypes) {
                        val name = token.adjacentCodeToken()?.takeIf(::isSlangIdentifier)
                        if (name != null) {
                            result[name.text] = if (kind != "struct" || depth != 0 || conditionalDepth != 0 ||
                                result.containsKey(name.text)
                            ) {
                                null
                            } else {
                                name.adjacentCodeToken()?.takeIf { it.textMatches("{") }?.let(::fields)
                            }
                        }
                    }
                }
            }
            token = token.adjacentCodeToken()
        }
        CachedValueProvider.Result.create(result, file)
    }

    private fun fields(opening: PsiElement): List<Field>? {
        val fields = mutableListOf<Field>()
        var token = opening.adjacentCodeToken() ?: return null
        while (!token.textMatches("}")) {
            var isStatic = false
            while (token.text in fieldModifiers) {
                isStatic = isStatic || token.textMatches("static")
                token = token.adjacentCodeToken() ?: return null
            }
            val first = token
            val second = first.adjacentCodeToken()?.takeIf(::isSlangIdentifier) ?: return null
            var next = second.adjacentCodeToken() ?: return null
            if (next.textMatches("(")) {
                // Ordinary methods are not constructor slots. Custom constructors aren't inferred.
                if (!isType(first) && !first.textMatches("void") && !first.textMatches("func")) {
                    return null
                }
                next = next.matchingCodeDelimiter("(", ")")?.adjacentCodeToken() ?: return null
                token = when (next.text) {
                    "{" -> next.matchingCodeDelimiter("{", "}")?.adjacentCodeToken() ?: return null
                    ";" -> next.adjacentCodeToken() ?: return null
                    else -> return null
                }
                continue
            }
            val field = if (first.text in bindings && next.textMatches(":")) {
                val type = next.adjacentCodeToken()?.takeIf(::isType) ?: return null
                next = type.adjacentCodeToken() ?: return null
                Field(type.text, second.text)
            } else {
                if (!isType(first)) {
                    return null
                }
                Field(first.text, second.text)
            }
            if (next.textMatches("=")) {
                next = fieldInitializerEnd(next) ?: return null
            }
            if (!next.textMatches(";")) {
                return null
            }
            if (!isStatic) {
                fields.add(field)
            }
            token = next.adjacentCodeToken() ?: return null
        }
        return fields.takeIf { it.isNotEmpty() && it.map(Field::name).toSet().size == it.size }
    }

    private fun fieldInitializerEnd(equals: PsiElement): PsiElement? {
        var token = equals.adjacentCodeToken()
        while (token != null) {
            val text = token.text
            if (text == ";") {
                return token
            }
            if (text in openings || text in setOf(",", "<", ">")) {
                return null
            }
            val close = closings[text]
            if (close != null) {
                token = token.matchingCodeDelimiter(text, close) ?: return null
            }
            token = token.adjacentCodeToken()
        }
        return null
    }

    private fun isType(token: PsiElement): Boolean =
        isSlangIdentifier(token) || token.node.elementType === SlangLexer.BUILTIN_TYPE

    private val openings = mapOf("}" to "{", ")" to "(", "]" to "[")
    private val closings = openings.entries.associate { (close, open) -> open to close }
    private val bindings = setOf("let", "var")
    private val argumentDelimiters = setOf("(", ",")
    private val namedTypes = setOf("struct", "class", "enum", "interface", "typealias", "associatedtype")
    private val listTerminators = setOf(null, ";", "}")
    private val qualifiedTypePrefix = setOf(".", ":", ">", "::")
    private val fieldModifiers = setOf("const", "static", "public", "private", "protected", "internal")
}
