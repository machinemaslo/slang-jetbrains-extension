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
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.awt.RelativePoint
import slanglsp.SlangBundle.message
import slanglsp.editor.documentation.ShaderProperty
import slanglsp.editor.documentation.propertyLines
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.connections.query.NavigationTarget
import slanglsp.gpu.runtime.BufferObservation
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.layoutConflict
import slanglsp.highlighting.sourceScheme
import slanglsp.language.isSlangIdentifierToken

internal class ResourceMarkers : RelatedItemLineMarkerProvider() {
    override fun getName() = message("gpu.links")

    override fun collectNavigationMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>,
        forNavigation: Boolean,
    ) {
        val file = elements.firstOrNull()?.containingFile ?: return
        val service = file.project.service<ResourceLinks>()
        val links = service.targets(file)
        if (links.isEmpty()) return
        for (element in elements) {
            val matches = links[element.textOffset] ?: continue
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

internal fun resourceDocumentation(file: PsiFile, offset: Int, choices: List<CaptureChoice>? = null): String {
    if (!file.isValid) return ""
    val element = file.findElementAt(offset) ?: return ""
    val available = choices ?: captureChoices(file, element.textOffset)
    val summary = available.examples().asSequence().mapNotNull { choice ->
        val resource = choice.resource ?: return@mapNotNull null
        when {
            resource.kind == "Buffer" && resource.size > 0 -> {
                // A struct and its fields share the binding's capture sites, but have their own sizes.
                val binding = choice.fragment.declarations[choice.access] ?: return@mapNotNull null
                if (binding.path != file.virtualFile?.path || binding.fact.offset != element.textOffset) return@mapNotNull null
                choice.resourceProperties()
            }
            resource.kind == "Texture" && resource.width > 0 && resource.height > 0 -> choice.resourceProperties()
            else -> null
        }
    }.distinct().singleOrNull() ?: return ""
    return summary.propertyLines(sourceScheme(file.project, file.viewProvider.document)).toString()
}

internal fun CaptureChoice.resourceProperties(): List<ShaderProperty> = buildList {
    val item = resource ?: return@buildList
    val site = access
    val region = site?.region
    if (item.kind == "Texture") {
        val mip = region?.mip?.coerceIn(0, 62)?.toInt() ?: 0
        fun size(base: Long) = (base shr mip).coerceAtLeast(1)
        val extent = listOfNotNull(size(item.width), size(item.height), item.depth.takeIf { it > 1 }?.let(::size))
            .joinToString(" × ")
        add(ShaderProperty(message("vision.dimensions"), extent))
        if (item.format.isNotBlank() && !item.format.equals("Unknown", true)) {
            add(ShaderProperty(message("documentation.shader.image.format"), item.format))
        }
        if (region != null && item.mips > 1) add(ShaderProperty(message("vision.mip"), region.mip.toString()))
        if (region != null && item.layers > 1) add(ShaderProperty(message("vision.layer"), region.layer.toString()))
    } else if (item.kind == "Buffer" && item.size > 0) {
        add(ShaderProperty(message("vision.size"), item.size.toString(), bytes = true))
        if (site == null || region == null) return@buildList
        val length = region.size.takeIf { it > 0 } ?: (item.size - region.offset)
        if (length <= 0 || region.offset !in 0..item.size || length > item.size - region.offset) return@buildList
        if (length != item.size) {
            add(ShaderProperty(message("documentation.shader.member.offset"), region.offset.toString(), bytes = true))
            add(ShaderProperty(message("vision.range"), length.toString(), bytes = true))
        }
        val binding = fragment.frame.shaders[site.shader]?.binding(site) ?: return@buildList
        if (binding.kind == "constant" || binding.layoutConflict(site)) return@buildList
        val stride = binding.stride.takeIf { it > 0 } ?: site.stride
        if (stride > 0 && length % stride == 0L) {
            add(ShaderProperty(message("vision.elements"), (length / stride).toString()))
            add(ShaderProperty(message("vision.elementStride"), stride.toString(), bytes = true, sameLine = true))
        }
    }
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
    val detail = message("gpu.buffer", capture, row.consumer, row.stride, row.offset, row.bytes, fields)
    val count = row.count ?: return detail
    val saved = savings?.takeIf { it in 1..row.stride }
    return detail + message("gpu.elements", count) +
        if (saved == null) "" else message("gpu.saving", row.stride - saved, saved * count)
}
