package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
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
        // Only record offsets with a match, keeping the last supplied leaf at each offset.
        val anchors = Int2ObjectOpenHashMap<PsiElement?>(matches.size)
        for (offset in matches.keys) {
            anchors.put(offset, null)
        }
        for (element in elements) {
            if (element.firstChild == null) {
                anchors.replace(element.textOffset, element)
            }
        }

        val documents = PsiDocumentManager.getInstance(file.project)
        val manager = PsiManager.getInstance(file.project)
        val sources = mutableMapOf<ForwardDeclarationAnalysis.SourceVersion, PsiFile?>()
        val resolved = mutableMapOf<ForwardDeclarationAnalysis.Location, PsiElement?>()

        fun checkedFile(source: ForwardDeclarationAnalysis.SourceVersion): PsiFile? {
            val target = manager.findFile(source.file) ?: return null
            val document = documents.getDocument(target) ?: return null
            return target.takeIf { source.matches(document) && documents.isCommitted(document) }
        }

        for ((offset, match) in matches) {
            val anchor = anchors.get(offset) ?: continue
            val targets = match.locations.mapNotNull { location ->
                if (location !in resolved) {
                    val source = location.source
                    if (source !in sources) {
                        sources[source] = checkedFile(source)
                    }
                    resolved[location] = sources[source]?.findElementAt(location.offset)
                }
                resolved[location]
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
