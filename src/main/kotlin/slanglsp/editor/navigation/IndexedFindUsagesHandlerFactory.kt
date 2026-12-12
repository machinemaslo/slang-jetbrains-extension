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
                return options.fastTrack != null || UsageSearch.process(target, options.searchScope, processor)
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
        val proceed = UsageSearch.process(element, options.searchScope) { usage ->
            usage == null || processor.process(runReadActionBlocking { UsagePositionPresentation(usage) })
        }
        if (!proceed) return
        val implicit = runReadActionBlocking {
            verifiedTargets(element, producer = false)
                .filter { options.searchScope.contains(it.containingFile.virtualFile) }
                .map { UsagePositionPresentation(UsageInfo(it)) }
        }
        for (usage in implicit) {
            if (!processor.process(usage)) return
        }
    }
}
