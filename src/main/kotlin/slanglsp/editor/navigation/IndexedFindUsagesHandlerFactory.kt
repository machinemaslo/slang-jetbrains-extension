package slanglsp.editor.navigation

import com.intellij.find.findUsages.CustomUsageSearcher
import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.find.findUsages.FindUsagesOptions
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.psi.PsiElement
import com.intellij.usages.Usage
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor

class IndexedFindUsagesHandlerFactory : FindUsagesHandlerFactory() {
    override fun canFindUsages(element: PsiElement): Boolean {
        return isSlangIdentifier(element)
    }

    override fun createFindUsagesHandler(element: PsiElement, highlight: Boolean): FindUsagesHandler {
        return object : FindUsagesHandler(element) {
            override fun processElementUsages(
                target: PsiElement,
                processor: Processor<in UsageInfo?>,
                options: FindUsagesOptions
            ): Boolean {
                if (options.fastTrack != null) {
                    // The native search pipeline also calls IndexedUsageSearcher, which supplies the usage rows.
                    return true
                }
                return UsageSearch.process(target, options.searchScope, processor)
            }
        }
    }
}

internal class IndexedUsageSearcher : CustomUsageSearcher() {
    override fun processElementUsages(
        element: PsiElement,
        processor: Processor<in Usage>,
        options: FindUsagesOptions,
    ) {
        if (!runReadActionBlocking { isSlangIdentifier(element) }) {
            return
        }
        val icon by lazy(LazyThreadSafetyMode.NONE) {
            UsageSymbolIcon.start(element).use { it.resolve() }
        }
        UsageSearch.process(element, options.searchScope) { usage ->
            if (usage == null) return@process true
            // Only request an icon if the search produces a row; never make a request per hit.
            val resolved = icon
            processor.process(runReadActionBlocking { UsagePositionPresentation(usage, resolved) })
        }
    }
}
