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
import slanglsp.editor.navigation.gpu.verifiedTargets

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
                // The native search pipeline also calls IndexedUsageSearcher, which supplies the usage rows.
                return options.fastTrack != null || processUsages(target, options, processor)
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
        processUsages(element, options) { usage ->
            usage == null || processor.process(runReadActionBlocking { UsagePositionPresentation(usage) })
        }
    }
}

private fun processUsages(
    element: PsiElement,
    options: FindUsagesOptions,
    processor: Processor<in UsageInfo?>,
): Boolean {
    if (!UsageSearch.process(element, options.searchScope, processor)) return false
    val implicit = runReadActionBlocking {
        verifiedTargets(element, producer = false)
            .filter { options.searchScope.contains(it.containingFile.virtualFile) }
            .map { UsageInfo(it) }
    }
    return implicit.all { processor.process(it) }
}
