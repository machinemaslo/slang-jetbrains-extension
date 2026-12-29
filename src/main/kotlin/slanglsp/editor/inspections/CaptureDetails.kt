package slanglsp.editor.inspections

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.editor.documentation.ShaderProperty
import slanglsp.editor.documentation.propertyLines
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.navigate
import slanglsp.editor.navigation.gpu.watch
import slanglsp.gpu.model.Address
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.Finding
import slanglsp.gpu.runtime.FindingKind
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.colorOutput
import slanglsp.gpu.runtime.invalidOffset

internal fun FindingKind.explanation() = message(when (this) {
    FindingKind.ATTACHMENT -> "gpu.detail.attachment"
    FindingKind.DESCRIPTOR -> "gpu.detail.descriptor"
    FindingKind.UNBOUND -> "gpu.detail.unbound"
    FindingKind.OVERWRITE -> "gpu.detail.overwrite"
    FindingKind.UNCONSUMED -> "gpu.detail.unconsumed"
    FindingKind.LAYOUT -> "gpu.detail.layout"
})

/** Retain only the recorded site in the inspection, never a replay session or a PSI element. */
internal class CaptureDetails(finding: Finding, private val title: String) : LocalQuickFix {
    private val finding = finding.copy(reference = finding.reference.copy(transferPath = null))

    override fun getFamilyName() = message("gpu.detail.show")
    override fun getName() = message("gpu.detail.action", title)
    override fun startInWriteAction() = false
    override fun availableInBatchMode() = false

    private fun resolve(project: Project): CaptureChoice? {
        if (project.isDisposed || !ProjectTrust.isTrusted(project)) return null
        val fragment = project.service<RuntimeIndex>().snapshot.fragments[finding.capture] ?: return null
        val reference = finding.reference
        if (fragment.digest != reference.digest || fragment.refresh != reference.refresh) return null
        val site = CapturedSite(finding.capture, finding.event, reference.access.ordinal)
        return CaptureChoice(fragment, site).takeIf { it.access?.resource == finding.resource }
    }

    override fun generatePreview(project: Project, previewDescriptor: ProblemDescriptor): IntentionPreviewInfo {
        val choice = resolve(project) ?: return IntentionPreviewInfo.EMPTY
        val scheme = EditorColorsManager.getInstance().globalScheme
        val explanation = HtmlChunk.p().addText(finding.kind.explanation())
        return IntentionPreviewInfo.Html(HtmlChunk.div().child(explanation).child(finding.properties(choice).propertyLines(scheme)))
    }

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
        val choice = resolve(project)
        if (choice == null) {
            HintManager.getInstance().showInformationHint(editor, message("gpu.nav.stale"))
            return
        }
        popup(editor, choice).showInBestPositionFor(editor)
    }

    internal fun popup(editor: Editor, choice: CaptureChoice): JBPopup {
        val project = checkNotNull(editor.project)
        val next = finding.nextWrite?.let { CaptureChoice(choice.fragment, it) }
        val target = next?.access?.shader?.let { choice.fragment.entries[it] }
        lateinit var popup: JBPopup
        fun open(action: () -> Unit) {
            popup.cancel()
            if (!editor.isDisposed && !project.isDisposed && ProjectTrust.isTrusted(project) && choice.current(project)) action()
        }
        val content = panel {
            row { text(finding.kind.explanation(), maxLineLength = 65) }
            row {
                label(HtmlChunk.html().child(finding.properties(choice).propertyLines(editor.colorsScheme)).toString())
            }
            if (next != null && target != null) {
                row {
                    link(message("gpu.detail.goToWrite")) { open { next.navigate(project, target) } }
                }
            }
        }.apply { border = JBUI.Borders.empty(8, 12) }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, null)
            .setTitle(title).setMovable(true).setResizable(true).setRequestFocus(true).createPopup()
        choice.watch(project, popup, popup::cancel)
        return popup
    }
}

internal fun Finding.properties(choice: CaptureChoice): List<ShaderProperty> = buildList {
    val site = reference.access
    val access = choice.access ?: return@buildList
    val shader = choice.fragment.frame.shaders[access.shader]
    val binding = shader?.binding(access)
    add(ShaderProperty(message("vision.capture"), capture.substringAfterLast('/').substringAfterLast('\\')))
    add(ShaderProperty(message("vision.eventId"), event.toString()))
    choice.passLabel().takeIf(String::isNotBlank)?.let {
        add(ShaderProperty(message("vision.pass"), it, sameLine = true))
    }
    nextWrite?.let {
        val next = CaptureChoice(choice.fragment, it)
        add(ShaderProperty(message("gpu.detail.nextEvent"), it.event.toString()))
        next.passLabel().takeIf(String::isNotBlank)?.let { pass ->
            add(ShaderProperty(message("gpu.detail.nextPass"), pass, sameLine = true))
        }
    }
    if (resource.isNotBlank()) add(ShaderProperty(message("vision.resource"), resource))
    when (val address = site.address) {
        is Address.Color -> add(ShaderProperty(message("documentation.shader.semantic.target"), address.location.toString()))
        is Address.Vulkan -> {
            add(ShaderProperty(message("documentation.shader.descriptor.set"), address.set.toString()))
            add(ShaderProperty(message("documentation.shader.binding.descriptor"), address.binding.toString()))
        }
        is Address.Register -> {
            add(ShaderProperty(message("vision.register"), "${address.kind}${address.index}"))
            add(ShaderProperty(message("documentation.shader.binding.directx.space"), address.space.toString()))
        }
        else -> Unit
    }
    when (kind) {
        FindingKind.ATTACHMENT -> {
            shader?.colorOutput(access)?.let { add(ShaderProperty(message("gpu.detail.expected"), it.type)) }
            add(ShaderProperty(message("gpu.detail.actual"), access.component))
        }
        FindingKind.DESCRIPTOR -> {
            binding?.let { add(ShaderProperty(message("gpu.detail.expected"), it.resourceKind)) }
            choice.resource?.let { add(ShaderProperty(message("gpu.detail.actual"), it.kind)) }
        }
        FindingKind.LAYOUT -> if (binding != null) {
            add(ShaderProperty(message("gpu.detail.shaderStride"), binding.stride.toString(), bytes = true))
            binding.invalidOffset()?.let {
                add(ShaderProperty(message("vision.field"), it.key))
                add(ShaderProperty(message("documentation.shader.member.offset"), it.value.toString(), bytes = true))
            }
            if (binding.kind == "constant") {
                add(ShaderProperty(message("vision.range"), site.size.toString(), bytes = true))
            } else if (access.stride > 0) {
                add(ShaderProperty(message("gpu.detail.boundStride"), access.stride.toString(), bytes = true))
            }
        }
        FindingKind.OVERWRITE, FindingKind.UNCONSUMED -> {
            if (site.mips == 1L) add(ShaderProperty(message("vision.mip"), site.mip.toString()))
            if (site.layers == 1L) add(ShaderProperty(message("vision.layer"), site.layer.toString(), sameLine = site.mips == 1L))
        }
        FindingKind.UNBOUND -> binding?.let { add(ShaderProperty(message("vision.field"), it.name)) }
    }
}
