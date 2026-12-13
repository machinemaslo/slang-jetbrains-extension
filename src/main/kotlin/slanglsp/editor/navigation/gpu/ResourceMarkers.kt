package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import slanglsp.SlangBundle
import slanglsp.gpu.BufferObservation
import slanglsp.gpu.Kind
import slanglsp.gpu.Link
import slanglsp.gpu.ResourceLinks
import slanglsp.gpu.RuntimeIndex
import slanglsp.language.adjacentCodeToken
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
        for (element in elements) {
            val matches = links[element.textOffset] ?: continue
            if (element.firstChild != null) continue
            val resolved = matches.mapNotNull { link ->
                resolve(element, link)?.let { it to link }
            }
            if (resolved.isEmpty()) continue
            val icon = if (resolved.all { it.second.verified }) {
                AllIcons.Gutter.ImplementedMethod
            } else {
                AllIcons.Actions.Help
            }
            result.add(
                NavigationGutterIconBuilder.create(icon)
                    .setTargets(resolved.map { it.first }.distinct())
                    .setTooltipText(resolved.joinToString("\n") { it.second.label() })
                    .setPopupTitle(name)
                    .createLineMarkerInfo(element),
            )
        }
    }
}

private fun Link.label(): String {
    val output = if (source.kind == Kind.OUTPUT) source else target.fact
    val input = if (source.kind == Kind.INPUT) source else target.fact
    val level = SlangBundle.message(when {
        !verified -> "gpu.probable"
        runtime != null -> "gpu.captured"
        else -> "gpu.verified"
    })
    if (runtime != null) {
        val resource = runtime.resource
        val description = if (resource.kind == "Buffer") {
            SlangBundle.message("gpu.bytes", resource.size)
        } else {
            "${resource.format} ${resource.width} × ${resource.height} × ${resource.depth}"
        }
        val events = (listOf(runtime.write) + runtime.copies + runtime.read).joinToString(" → ")
        val capture = runtime.capture.substringAfterLast('/').substringAfterLast('\\')
        val producer = if (output.set < 0) "SV_Target${output.slot}" else {
            SlangBundle.message("gpu.binding", output.set, output.slot)
        }
        return StringUtil.escapeXmlEntities(SlangBundle.message(
            "gpu.runtime", level, capture, runtime.digest.take(8), producer, resource.id, runtime.generation,
            SlangBundle.message("gpu.binding", input.set, input.slot),
            "${target.path.substringAfterLast('/')}:${target.fact.name}", description, events,
        ))
    }
    return SlangBundle.message(
        "gpu.mapping", level, output.slot.toString(), StringUtil.escapeXmlEntities(view),
        input.set.toString(), input.slot.toString(),
        StringUtil.escapeXmlEntities("${target.path.substringAfterLast('/')}:${target.fact.name}"),
    )
}

private fun resolve(source: PsiElement, link: Link): PsiElement? {
    if (!source.textMatches(link.source.name)) return null
    val project = source.project
    val target = project.service<ResourceLinks>().file(link.target) ?: return null
    val psi = PsiManager.getInstance(project).findFile(target) ?: return null
    val documents = PsiDocumentManager.getInstance(project)
    if (!documents.isCommitted(documents.getDocument(psi) ?: return null)) return null
    val fact = link.target.fact
    return psi.findElementAt(fact.offset)?.takeIf { it.textOffset == fact.offset && it.textMatches(fact.name) }
}

internal fun verifiedTargets(source: PsiElement, producer: Boolean): List<PsiElement> {
    if (!source.isValid) return emptyList()
    val next = source.adjacentCodeToken() ?: return emptyList()
    if (!next.textMatches(if (producer) ";" else ":")) return emptyList()
    val links = source.project.service<ResourceLinks>().targets(source.containingFile)[source.textOffset]
    return links.orEmpty().mapNotNull { link ->
        if (link.verified && (link.target.fact.kind == Kind.OUTPUT) == producer) resolve(source, link) else null
    }.distinct()
}

internal fun possibleEndpoint(element: PsiElement): Boolean {
    if (!element.node.elementType.isSlangIdentifierToken()) return false
    val next = element.adjacentCodeToken() ?: return false
    return next.textMatches(":") || next.textMatches(";")
}

internal fun resourceDocumentation(file: PsiFile, offset: Int): String {
    if (!file.isValid) return ""
    val element = file.findElementAt(offset) ?: return ""
    val links = file.project.service<ResourceLinks>().targets(file)[element.textOffset].orEmpty()
    return links.joinToString("") { "<p>${it.label()}</p>" } +
        bufferDetails(file, element.textOffset).joinToString("") { "<p>${StringUtil.escapeXmlEntities(it)}</p>" }
}

internal fun bufferDetails(
    file: PsiFile,
    offset: Int,
    savings: (BufferObservation) -> Long? = { null },
): List<String> {
    val path = file.virtualFile?.path ?: return emptyList()
    val rows = file.project.service<RuntimeIndex>().file(path)?.buffers?.get(offset) ?: return emptyList()
    return rows.map { row -> bufferDetail(row, savings(row)) }.distinct()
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
