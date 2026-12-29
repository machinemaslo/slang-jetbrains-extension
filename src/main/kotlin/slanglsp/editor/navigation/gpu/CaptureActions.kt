package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.IndexedSites
import slanglsp.gpu.runtime.Inspection
import slanglsp.gpu.runtime.inspection
import slanglsp.gpu.runtime.entryName
import slanglsp.gpu.runtime.sampleBefore
import slanglsp.language.SlangLanguage
import slanglsp.language.isSlangIdentifierToken
import slanglsp.renderdoc.FrameEvent

internal fun eventLabel(id: Long) = message("vision.event", id.toString())

private fun FrameEvent.actionLabel() = when {
    "Dispatch" in flags || "DispatchRay" in flags -> message("vision.dispatch")
    "Drawcall" in flags || "MeshDispatch" in flags -> message("vision.draw")
    else -> command
}

internal class CaptureChoice(
    val fragment: RuntimeFragment,
    val site: CapturedSite,
    beforeModification: Boolean = false,
) {
    val event = fragment.byEvent.getValue(site.event)
    val access = event.accesses.getOrNull(site.ordinal)
    val before = access?.sampleBefore(beforeModification) == true
    val resource = fragment.byResource[access?.resource]

    fun current(project: Project) = project.service<RuntimeIndex>().snapshot.fragments[site.path] === fragment

    fun at(ordinal: Int) = CaptureChoice(fragment, site.copy(ordinal = ordinal))

    fun supports(inspection: Inspection, replay: Boolean) =
        replay && access != null && resource?.inspection(access) == inspection

    val shader = event.shaders.firstOrNull { fragment.frame.shaders[it]?.stage == "Pixel" }
        ?: event.shaders.singleOrNull() ?: access?.shader

    fun passLabel(): String = event.marker.takeIf(String::isNotBlank)
        ?: shaderPassName(fragment.entries[shader]?.path, fragment.frame.shaders[shader]?.entryName)
        ?: when {
            "Drawcall" in event.flags -> message("vision.unmapped")
            "Copy" in event.flags -> message("vision.copy")
            "Clear" in event.flags -> message("vision.clearTarget")
            else -> event.actionLabel().ifBlank { access?.evidence.orEmpty() }.ifBlank { eventLabel(event.id) }
        }

    fun stageLabel(): String = when (val stage = fragment.frame.shaders[shader]?.stage) {
        "Pixel" -> message("vision.fragment")
        "Compute" -> message("vision.compute")
        else -> stage.orEmpty()
    }

    fun title(): String = fragment.repetitions[event.id]?.let { "${passLabel()} · $it" } ?: passLabel()

    fun context(): String {
        event.groups?.let { return message("vision.groups", it) }
        if (event.id !in fragment.repetitions) return stageLabel()
        val input = event.accesses.asSequence().take(64).firstOrNull {
            it.mode == slanglsp.renderdoc.AccessMode.READ && fragment.byResource[it.resource]?.kind == "Texture"
        } ?: return stageLabel()
        val name = fragment.declarations[input]?.fact?.name.orEmpty()
        val region = input.region
        return message("vision.view", name, region.mip, region.layer).trimStart(' ', '·')
    }

    fun label(showAccess: Boolean): String = buildList {
        add(title())
        add(context())
        if (showAccess && access != null) {
            add(access.bindingLabel() + if (access.element > 0) "[${access.element}]" else "")
            val region = access.region
            if (resource?.kind == "Texture") {
                add("${message("vision.mip")} ${region.mip} · ${message("vision.layer")} ${region.layer}")
            } else {
                add(message("vision.boundRange", region.offset, region.size))
            }
        }
    }.filter(String::isNotBlank).joinToString(" · ")
}

/** Inspect the access at the caret. Downstream reads belong to source navigation and resource history. */
internal fun captureChoices(file: PsiFile, offset: Int): List<CaptureChoice> {
    if (file.language !== SlangLanguage.INSTANCE) return emptyList()
    val path = file.virtualFile?.path ?: return emptyList()
    val snapshot = file.project.service<RuntimeIndex>().snapshot
    val rows = snapshot.files[path] ?: return emptyList()
    val sites = rows.choices[offset] ?: return emptyList()
    return IndexedChoices(snapshot, sites)
}

private class IndexedChoices(
    private val snapshot: RuntimeSnapshot,
    private val index: IndexedSites,
    private val sites: List<CapturedSite> = index,
) : AbstractList<CaptureChoice>() {
    override val size get() = sites.size
    override fun get(index: Int): CaptureChoice {
        val site = sites[index]
        return CaptureChoice(snapshot.fragments.getValue(site.path), site)
    }

    fun examples() = IndexedChoices(snapshot, index, index.examples)
}

internal fun List<CaptureChoice>.examples() = if (this is IndexedChoices) examples() else this

internal fun PsiFile.atCaret(editor: Editor) = sequenceOf(editor.caretModel.offset, editor.caretModel.offset - 1)
    .filter { it >= 0 }.mapNotNull(::findElementAt).firstOrNull { it.node.elementType.isSlangIdentifierToken() }

internal abstract class NavigateResource(private val direction: Direction) : IntentionAction {
    override fun getText() = direction.title
    override fun getFamilyName() = text
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor, file: PsiFile) =
        file.language === SlangLanguage.INSTANCE && file.atCaret(editor)?.connections()?.any {
            it.verifiedDestination && it.outgoing == (direction == Direction.READERS)
        } == true

    override fun invoke(project: Project, editor: Editor, file: PsiFile) {
        val leaf = file.atCaret(editor) ?: return
        showConnections(editor, leaf, leaf.connections(), direction = direction)
    }
}

internal class GoToConsumers : NavigateResource(Direction.READERS)
internal class GoToProducer : NavigateResource(Direction.WRITERS)
