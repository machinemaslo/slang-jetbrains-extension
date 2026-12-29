package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.ide.DataManager
import com.intellij.navigation.GotoRelatedItem
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.awt.RelativePoint
import slanglsp.SlangBundle
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.connections.query.NavigationTarget
import slanglsp.gpu.runtime.BufferObservation
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.language.isSlangIdentifierToken

internal class ResourceMarkers : RelatedItemLineMarkerProvider() {
    override fun getName() = SlangBundle.message("gpu.links")

    override fun collectNavigationMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>,
        forNavigation: Boolean,
    ) {
        val file = elements.firstOrNull()?.containingFile ?: return
        val service = file.project.service<ResourceLinks>()
        val links = service.targets(file)
        if (links.isEmpty()) return
        val captured = if (forNavigation || !captureHintsEnabled()) null
            else file.project.service<RuntimeIndex>().file(file.virtualFile?.path)
        for (element in elements) {
            val matches = links[element.textOffset] ?: continue
            if ((captured?.destinationCounts?.get(element.textOffset) ?: 0) > 0) continue
            if (element.firstChild != null || matches.none { it.verifiedDestination && element.textMatches(it.source.name) }) continue
            val direction = directionOf(matches)
            val pointer = SmartPointerManager.createPointer(element)
            result.add(
                RelatedItemLineMarkerInfo(
                    element, element.textRange, direction.icon,
                    { direction.title }, { direction.title },
                    { event, source ->
                        val context = DataManager.getInstance().getDataContext(event.component)
                        val editor = CommonDataKeys.EDITOR.getData(context)
                            ?: FileEditorManager.getInstance(source.project).selectedTextEditor
                        if (editor != null) showConnections(editor, source, matches, RelativePoint(event))
                    },
                    GutterIconRenderer.Alignment.LEFT,
                    {
                        runReadActionBlocking {
                            val source = pointer.element ?: return@runReadActionBlocking emptyList()
                            GotoRelatedItem.createItems(verifiedTargets(source), direction.title)
                        }
                    },
                    { direction.title },
                ),
            )
        }
    }
}

internal fun resolve(source: PsiElement, destination: NavigationTarget): PsiElement? {
    val link = destination.anchor
    if (!source.textMatches(link.source.name)) return null
    val project = source.project
    val target = project.service<ResourceLinks>().file(link.target) ?: return null
    val psi = PsiManager.getInstance(project).findFile(target) ?: return null
    val documents = PsiDocumentManager.getInstance(project)
    if (!documents.isCommitted(documents.getDocument(psi) ?: return null)) return null
    val fact = link.target.fact
    return psi.findElementAt(fact.offset)?.takeIf { it.textOffset == fact.offset && it.textMatches(fact.name) }
}

internal fun verifiedTargets(source: PsiElement): List<PsiElement> {
    if (!source.isValid) return emptyList()
    val links = source.project.service<ResourceLinks>().targets(source.containingFile)[source.textOffset].orEmpty()
    return links.asSequence().filter { it.verifiedDestination }
        .distinctBy { it.target.key }.mapNotNull { resolve(source, NavigationTarget(it, listOf(it))) }.toList()
}

internal fun possibleEndpoint(element: PsiElement): Boolean {
    if (!element.node.elementType.isSlangIdentifierToken()) return false
    return element.project.service<ResourceLinks>().declarations(element.containingFile, element.textOffset).isNotEmpty()
}

internal fun resourceDocumentation(file: PsiFile, offset: Int): String {
    if (!file.isValid) return ""
    val element = file.findElementAt(offset) ?: return ""
    return resourceDocumentation(captureChoices(file, element.textOffset).inContext(file.project, summarize = true))
}

internal fun resourceDocumentation(choices: List<CaptureChoice>): String {
    val dispatch = choices.singleOrNull()
    val groups = dispatch?.event?.groups
    if (groups != null && dispatch.access == null) {
        val shader = dispatch.event.shaders.singleOrNull()
        val threads = dispatch.fragment.frame.shaders[shader]?.threads
        return "<p>${StringUtil.escapeXmlEntities(groups.summary(threads))}</p>"
    }
    val summary = choices.asSequence().mapNotNull { choice ->
        val resource = choice.resource ?: return@mapNotNull null
        when {
            resource.kind == "Buffer" && resource.size > 0 -> SlangBundle.message("gpu.bytes", resource.size)
            resource.kind != "Texture" || resource.width <= 0 || resource.height <= 0 -> null
            else -> {
                val format = resource.format.takeUnless { it.isBlank() || it.equals("Unknown", ignoreCase = true) }
                val extent = "${resource.width} × ${resource.height}" + if (resource.depth > 1) " × ${resource.depth}" else ""
                listOfNotNull(format, extent).joinToString(" · ")
            }
        }
    }.distinct().singleOrNull() ?: return ""
    return "<p>${StringUtil.escapeXmlEntities(summary)}</p>"
}

internal fun bufferDetails(
    file: PsiFile,
    offset: Int,
    savings: (BufferObservation) -> Long? = { null },
): List<String> {
    val path = file.virtualFile?.path ?: return emptyList()
    val rows = file.project.service<ResourceLinks>().observations(path)?.buffers?.get(offset) ?: return emptyList()
    return rows.examples().map { row -> bufferDetail(row, savings(row)) }.distinct().toList()
}

internal fun bufferDetail(row: BufferObservation, savings: Long?): String {
    val capture = row.capture.substringAfterLast('/').substringAfterLast('\\')
    val fields = row.offsets.entries.joinToString { "${it.key}: ${it.value}" }
    val detail = SlangBundle.message("gpu.buffer", capture, row.consumer, row.stride, row.offset, row.bytes, fields)
    val count = row.count ?: return detail
    val saved = savings?.takeIf { it in 1..row.stride }
    return detail + SlangBundle.message("gpu.elements", count) +
        if (saved == null) "" else SlangBundle.message("gpu.saving", row.stride - saved, saved * count)
}
