package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import slanglsp.SlangBundle

class ForwardDeclarationMarkers : RelatedItemLineMarkerProvider() {
    override fun getName(): String = SlangBundle.message("gutter.forward.declarations")

    override fun collectNavigationMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>,
        forNavigation: Boolean,
    ) {
        val file = elements.firstOrNull()?.containingFile ?: return
        val matches = file.project.service<ForwardDeclarationAnalysis>().targets(file)
        if (matches.isEmpty()) {
            return
        }
        val anchors = elements.asSequence().filter { it.firstChild == null }.associateBy { it.textOffset }
        val documents = PsiDocumentManager.getInstance(file.project)
        val manager = PsiManager.getInstance(file.project)
        for ((offset, match) in matches) {
            val anchor = anchors[offset] ?: continue
            val targets = match.locations.mapNotNull { location ->
                val target = manager.findFile(location.file) ?: return@mapNotNull null
                val document = documents.getDocument(target) ?: return@mapNotNull null
                if (document.modificationStamp != location.stamp || !documents.isCommitted(document)) {
                    return@mapNotNull null
                }
                target.findElementAt(location.offset)
            }
            if (targets.size == match.locations.size) {
                result.add(marker(anchor, match.toBody, targets))
            }
        }
    }

    private fun marker(anchor: PsiElement, toBody: Boolean, targets: List<PsiElement>): RelatedItemLineMarkerInfo<PsiElement> {
        val tooltip = if (toBody) "gutter.forward.declarations.to.body" else "gutter.forward.declarations.to.declaration"
        val icon = if (toBody) AllIcons.Gutter.ImplementedMethod else AllIcons.Gutter.ImplementingMethod
        return NavigationGutterIconBuilder.create(icon)
            .setTargets(targets)
            .setTooltipText(SlangBundle.message(tooltip))
            .setPopupTitle(SlangBundle.message(tooltip))
            .createLineMarkerInfo(anchor)
    }
}
