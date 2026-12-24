package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import slanglsp.SlangBundle
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.Link
import slanglsp.gpu.runtime.BufferObservation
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
            val targets = NotNullLazyValue.lazy<Collection<PsiElement>> {
                runReadActionBlocking {
                    if (!element.isValid) return@runReadActionBlocking emptyList()
                    val current = service.targets(file)[element.textOffset].orEmpty()
                    matches.filter { it in current }.mapNotNull { resolve(element, it) }.distinct()
                }
            }
            val icon = if (matches.all { it.verified }) {
                AllIcons.Gutter.ImplementedMethod
            } else {
                AllIcons.Actions.Help
            }
            result.add(
                NavigationGutterIconBuilder.create(icon)
                    .setTargets(targets)
                    .setTooltipText(matches.byDestination().joinToString("\n") { it.label(service) })
                    .setPopupTitle(name)
                    .createLineMarkerInfo(element),
            )
        }
    }
}

private fun Set<Link>.byDestination() = groupBy { it.target.key }.values.flatten()

private fun Address.label(): String = when (this) {
    is Address.Color -> "SV_Target$location"
    is Address.Vulkan -> SlangBundle.message("gpu.binding", set, binding)
    is Address.Register -> "register($kind$index, space$space)"
    Address.PushConstants -> "[[vk::push_constant]]"
}

private fun Link.label(service: ResourceLinks): String {
    val output = producer.fact.address
    val input = consumer.fact.address
    val runtime = runtime
    val level = SlangBundle.message(when {
        !verified -> "gpu.probable"
        runtime != null -> "gpu.captured"
        else -> "gpu.verified"
    })
    if (runtime != null) {
        val resource = service.resource(runtime) ?: return ""
        val description = if (resource.kind == "Buffer") {
            SlangBundle.message("gpu.bytes", resource.size)
        } else {
            "${resource.format} ${resource.width} × ${resource.height} × ${resource.depth}"
        }
        val events = buildList {
            runtime.writer?.let { add(it.event) }
            addAll(runtime.copies)
            add(runtime.read)
        }.joinToString(" → ")
        val capture = runtime.capture.substringAfterLast('/').substringAfterLast('\\')
        return StringUtil.escapeXmlEntities(SlangBundle.message(
            "gpu.runtime", level, capture, runtime.digest.take(8), output.label(), resource.id, runtime.generation,
            input.label(),
            "${target.path.substringAfterLast('/')}:${target.fact.name}", description, events,
        ))
    }
    if (output !is Address.Color || input !is Address.Vulkan) return ""
    return SlangBundle.message(
        "gpu.mapping", level, output.location.toString(), StringUtil.escapeXmlEntities(view),
        input.set.toString(), input.binding.toString(),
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
    val links = source.project.service<ResourceLinks>().targets(source.containingFile)[source.textOffset]
    return links.orEmpty().asSequence().filter { it.verified && it.outgoing != producer }
        .distinctBy { it.target.key }.mapNotNull { resolve(source, it) }.toList()
}

internal fun possibleEndpoint(element: PsiElement): Boolean {
    if (!element.node.elementType.isSlangIdentifierToken()) return false
    return element.project.service<ResourceLinks>().declaration(element.containingFile, element.textOffset) != null
}

internal fun resourceDocumentation(file: PsiFile, offset: Int): String {
    if (!file.isValid) return ""
    val element = file.findElementAt(offset) ?: return ""
    val service = file.project.service<ResourceLinks>()
    val declaration = service.declaration(file, element.textOffset)?.fact?.offset ?: element.textOffset
    val links = service.targets(file)[declaration].orEmpty()
    return links.byDestination().joinToString("") { "<p>${it.label(service)}</p>" } +
        bufferDetails(file, declaration).joinToString("") { "<p>${StringUtil.escapeXmlEntities(it)}</p>" }
}

internal fun bufferDetails(
    file: PsiFile,
    offset: Int,
    savings: (BufferObservation) -> Long? = { null },
): List<String> {
    val path = file.virtualFile?.path ?: return emptyList()
    val rows = file.project.service<ResourceLinks>().observations(path)?.buffers?.get(offset) ?: return emptyList()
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
