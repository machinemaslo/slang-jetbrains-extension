package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import it.unimi.dsi.fastutil.ints.IntArrayList

/** A syntactic call candidate in token-level PSI, including an unfinished argument list. */
internal data class CallSite(
    val openingOffset: Int,
    val calleeOffset: Int,
    val argumentStartOffset: Int,
) : ArgumentSite {
    companion object {
        fun at(file: PsiFile, offset: Int): CallSite? = argumentSiteAt(file, offset, includeInitializer = false) as? CallSite
    }
}

internal sealed interface ArgumentSite
internal data class InitializerSite(val opening: PsiElement, val index: Int) : ArgumentSite

internal fun argumentSiteAt(
    file: PsiFile,
    offset: Int,
    includeCall: Boolean = true,
    includeInitializer: Boolean = true,
): ArgumentSite? {
    val findCall = includeCall && file.language === SlangLanguage.INSTANCE
    if (offset <= 0 || !findCall && !includeInitializer) {
        return null
    }

    val lists = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(ArgumentLists(file), file)
    }
    lists.at(offset, findCall, includeInitializer)?.let { return it }
    return scanArgumentSite(file, offset, findCall, includeInitializer)?.also(lists::remember)
}

private fun scanArgumentSite(file: PsiFile, offset: Int, findCall: Boolean, includeInitializer: Boolean): ArgumentSite? {
    val closers = ArrayDeque<IElementType>()
    var separator: Int? = null
    var index = 0
    var findInitializer = includeInitializer
    var token = file.findElementAt(offset - 1)
    while (token != null) {
        val type = token.node.elementType
        val opener = type.matchingOpener()
        when {
            opener != null -> closers.addLast(opener)
            type.isOpeningDelimiter() -> {
                if (closers.isNotEmpty()) {
                    if (closers.removeLast() !== type) {
                        return null
                    }
                } else {
                    if (type === SlangLexer.LBRACE) {
                        return if (findInitializer) InitializerSite(token, index) else null
                    }
                    // An unfinished inner expression owns its own Parameter Info.
                    findInitializer = false
                    if (findCall && type === SlangLexer.LPAREN) {
                        val callee = calleeBefore(token)
                        if (callee != null) {
                            val opening = token.textOffset
                            return CallSite(opening, callee.textOffset, (separator ?: opening) + 1)
                        }
                    }
                }
            }
            type === SlangLexer.COMMA && closers.isEmpty() -> {
                if (separator == null) separator = token.textOffset
                if (findInitializer) index++
            }
            type === SlangLexer.SEMICOLON && closers.isEmpty() -> return null
            type === SlangLexer.OPERATOR && findInitializer && closers.isEmpty() &&
                (token.textMatches("<") || token.textMatches(">")) -> {
                findInitializer = false
            }
        }
        if (!findCall && !findInitializer) {
            return null
        }
        token = token.adjacentCodeToken(forward = false)
    }
    return null
}

private fun calleeBefore(opening: PsiElement): PsiElement? {
    var token = opening.adjacentCodeToken(forward = false) ?: return null
    if (token.textMatches(">")) {
        val genericOpening = token.matchingCodeDelimiter(">", "<", forward = false) {
            it.textMatches(";") || it.textMatches("{") || it.textMatches("}")
        }
        token = genericOpening.adjacentCodeToken(forward = false) ?: return null
    }
    val type = token.node.elementType
    return token.takeIf { type.isSlangIdentifierToken() || type === SlangLexer.BUILTIN_TYPE }
}

/** First value after a call or brace initializer opener, ignoring trivia. */
internal fun firstArgumentOffset(file: PsiFile, opening: Int): Int? =
    file.findElementAt(opening)?.adjacentCodeToken()
        ?.takeUnless { it.node.elementType in argumentTerminators }?.textOffset

private val argumentTerminators = setOf(SlangLexer.RPAREN, SlangLexer.RBRACE, SlangLexer.COMMA)

/** Repeated caret updates usually stay in one list, or revisit its enclosing call. */
private class ArgumentLists(private val file: PsiFile) {
    @Volatile private var recent = emptyList<ArgumentList>()

    fun at(offset: Int, findCall: Boolean, findInitializer: Boolean): ArgumentSite? =
        recent.firstNotNullOfOrNull { it.at(offset, findCall, findInitializer) }

    @Synchronized
    fun remember(site: ArgumentSite) {
        val opening = when (site) {
            is CallSite -> site.openingOffset
            is InitializerSite -> site.opening.textOffset
        }
        val previous = recent.firstOrNull { it.opening == opening }
        if (previous != null) {
            // A second backward scan proved that we are still querying this list.
            previous.index(file)
        } else {
            recent = listOf(ArgumentList(opening, site)) + recent.take(3)
        }
    }
}

private class ArgumentList(val opening: Int, private val site: ArgumentSite) {
    @Volatile
    private var delimiters: Delimiters? = null

    // Called under ArgumentLists' lock. Readers see the index only after it is complete.
    fun index(file: PsiFile) {
        if (delimiters == null) {
            val opener = file.findElementAt(opening) ?: return
            delimiters = indexDelimiters(opener)
        }
    }

    fun at(offset: Int, findCall: Boolean, findInitializer: Boolean): ArgumentSite? {
        val enabled = if (site is CallSite) findCall else findInitializer
        if (!enabled || offset <= opening) {
            return null
        }
        val index = delimiters ?: return null
        if (offset > index.end) {
            return null
        }
        val group = index.nestedOpenings.before(offset) - 1
        if (group >= 0 && offset <= index.nestedClosings[group]) {
            return null
        }
        val argument = index.separators.before(offset)
        return when (site) {
            is CallSite -> site.copy(argumentStartOffset = (index.separators.getOrNull(argument - 1) ?: opening) + 1)
            is InitializerSite -> if (offset > index.firstAngle) null else site.copy(index = argument)
        }
    }

    private fun IntArray.before(offset: Int): Int {
        val found = binarySearch(offset)
        return if (found >= 0) found else -found - 1
    }

    private class Delimiters(
        val end: Int,
        val separators: IntArray,
        val nestedOpenings: IntArray,
        val nestedClosings: IntArray,
        val firstAngle: Int,
    )

    private fun indexDelimiters(opener: PsiElement): Delimiters {
        val separators = IntArrayList()
        val nestedOpenings = IntArrayList()
        val nestedClosings = IntArrayList()
        val openings = ArrayDeque<IElementType>()
        var firstAngle = Int.MAX_VALUE
        var offset = opening + opener.textLength
        var token = PsiTreeUtil.nextLeaf(opener)
        while (token != null) {
            ProgressManager.checkCanceled()
            val type = token.node.elementType
            val openingType = type.matchingOpener()
            if (openingType != null) {
                // The prefix before this closer is usable even if the closer is missing or mismatched.
                if (openings.removeLastOrNull() !== openingType) break
                if (openings.isEmpty()) {
                    nestedClosings.add(offset)
                }
            } else if (type.isOpeningDelimiter()) {
                if (openings.isEmpty()) {
                    nestedOpenings.add(offset)
                }
                openings.addLast(type)
            } else if (openings.isEmpty()) {
                when (type) {
                    SlangLexer.SEMICOLON -> break
                    SlangLexer.COMMA -> separators.add(offset)
                    SlangLexer.OPERATOR -> if (firstAngle == Int.MAX_VALUE && (token.textMatches("<") || token.textMatches(">"))) {
                        firstAngle = offset
                    }
                }
            }
            offset += token.textLength
            token = PsiTreeUtil.nextLeaf(token)
        }
        // Lookups inside an unfinished nested group still need the backwards scan.
        if (nestedClosings.size < nestedOpenings.size) nestedClosings.add(offset)
        return Delimiters(offset, separators.toIntArray(), nestedOpenings.toIntArray(), nestedClosings.toIntArray(), firstAngle)
    }
}
