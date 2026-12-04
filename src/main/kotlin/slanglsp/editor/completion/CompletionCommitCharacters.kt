package slanglsp.editor.completion

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.lookup.CharFilter
import com.intellij.codeInsight.lookup.Lookup
import org.eclipse.lsp4j.CompletionItem
import slanglsp.language.SlangLanguage

/** Applies the IDE's completion preference to the commit characters advertised by slangd. */
internal class CompletionCommitCharacters : CharFilter() {
    override fun acceptChar(c: Char, prefixLength: Int, lookup: Lookup): Result? {
        if (!lookup.isCompletion || lookup.psiFile?.language !== SlangLanguage.INSTANCE || Character.isJavaIdentifierPart(c)) {
            return null
        }
        val item = lookup.currentItem?.`object` as? CompletionItem ?: return null
        if (item.commitCharacters?.contains(c.toString()) == true) {
            return if (CodeInsightSettings.getInstance().isSelectAutopopupSuggestionsByChars) {
                Result.SELECT_ITEM_AND_FINISH_LOOKUP
            } else {
                Result.HIDE_LOOKUP
            }
        }
        // Keep the default prefix matching, but don't let the IDE's fallback commit unadvertised punctuation.
        return if (c in ".,;= :(") Result.HIDE_LOOKUP else null
    }
}
