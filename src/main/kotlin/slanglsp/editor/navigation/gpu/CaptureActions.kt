package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.inlay.SelectedEvent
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
import slanglsp.renderdoc.CaptureRegistry

internal enum class CaptureCommand(val key: String, val inspection: Inspection) {
    TEXTURE("gpu.action.texture", Inspection.TEXTURE),
    BUFFER("gpu.action.buffer", Inspection.BUFFER);

    val title get() = message(key)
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

    fun selectedPhase(project: Project): CaptureChoice =
        if (project.serviceIfCreated<SelectedEvent>()?.beforeModification(fragment, site) == true) {
            CaptureChoice(fragment, site, true)
        } else this

    fun supports(command: CaptureCommand, replay: Boolean) =
        replay && access != null && resource?.inspection(access) == command.inspection

    fun label(showAccess: Boolean): String = buildList {
        val shader = access?.shader ?: event.shaders.singleOrNull()
        val pass = event.marker.takeIf(String::isNotBlank)
            ?: shaderPassName(fragment.entries[shader]?.path, fragment.frame.shaders[shader]?.entryName)
        if (pass != null) add(pass)
        add("#${event.id}")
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
    // Sites are created from the same immutable fragments as this snapshot. An intention
    // availability check can stop at the first match without expanding all invocations.
    return IndexedChoices(snapshot, sites)
}

internal class IndexedChoices(
    val snapshot: RuntimeSnapshot,
    private val index: IndexedSites,
    private val sites: List<CapturedSite> = index,
) : AbstractList<CaptureChoice>() {
    override val size get() = sites.size
    override fun get(index: Int): CaptureChoice {
        val site = sites[index]
        return CaptureChoice(snapshot.fragments.getValue(site.path), site)
    }

    fun events() = IndexedChoices(snapshot, index, index.events)

    val hasResources get() = index.available.isNotEmpty()

    private fun ready(project: Project): (String) -> Boolean {
        val state = project.service<CaptureRegistry>().state
        return { path -> state.ready(path, snapshot.fragments.getValue(path).digest) }
    }

    fun eligible(project: Project, command: CaptureCommand) =
        IndexedChoices(snapshot, index, index.eligible(command.inspection, ready(project)))

    fun available(project: Project, command: CaptureCommand) =
        snapshot === project.service<RuntimeIndex>().snapshot && index.available[command.inspection]?.any(ready(project)) == true

    fun context(site: CapturedSite?, summarize: Boolean): IndexedChoices {
        val contextual = site?.let { index.context(it, sites) }
        if (summarize && sites === index && (contextual == null || contextual.first().event != site.event)) {
            val examples = if (contextual == null) index.examples else index.examples.filter { it.path == site.path }
            return IndexedChoices(snapshot, index, examples)
        }
        return if (contextual == null) this else IndexedChoices(snapshot, index, contextual)
    }

    fun numbered(number: Long) = snapshot.fragments.keys.sorted().mapNotNull { path ->
        val position = sites.binarySearch {
            if (it.path == path) it.event.compareTo(number) else it.path.compareTo(path)
        }
        if (position >= 0) get(position) else null
    }

    fun selected(project: Project): Int {
        val site = project.serviceIfCreated<SelectedEvent>()?.siteFor(snapshot) ?: return -1
        return index.position(site, sites)
    }
}

private fun CaptureChoice.available(project: Project, command: CaptureCommand): Boolean {
    val state = project.service<CaptureRegistry>().state
    if (!current(project)) return false
    return supports(command, state.ready(site.path, fragment.digest))
}

internal fun List<CaptureChoice>.preferCapture(path: String?): List<CaptureChoice> =
    if (path == null) this else filter { it.site.path == path }.ifEmpty { this }

internal fun List<CaptureChoice>.inContext(project: Project, summarize: Boolean = false): List<CaptureChoice> {
    if (size < 2) return this
    val selected = project.serviceIfCreated<SelectedEvent>()
    val site = selected?.siteFor(project.service<RuntimeIndex>().snapshot)
    if (this is IndexedChoices) return context(site, summarize)
    if (site == null) return this
    if (site.ordinal >= 0) firstOrNull { it.site == site }?.let { return listOf(it) }
    return filter { it.site.event == selected.eventFor(it.fragment) }.ifEmpty { preferCapture(site.path) }
}

internal fun chooseCapture(editor: Editor, command: CaptureCommand, choices: List<CaptureChoice>) {
    val project = editor.project ?: return
    project.service<InspectionTasks>().observe {
        val available = if (choices is IndexedChoices) choices.eligible(project, command) else withContext(Dispatchers.Default) {
            choices.filter {
                ensureActive()
                it.available(project, command)
            }
        }
        if (editor.isDisposed || project.isDisposed) return@observe
        if (available.isEmpty()) {
            HintManager.getInstance().showInformationHint(editor, message("gpu.nav.stale"))
        } else if (command == CaptureCommand.TEXTURE) {
            val candidates = available.inContext(project)
            if (candidates.size == 1) openTexture(project, candidates.single().selectedPhase(project))
            else showPage(editor, command.title, candidates, label = { "${it.label(true)} · ${it.site.path}" }) {
                openTexture(project, it.selectedPhase(project))
            }
        } else {
            inspectBindings(editor, available)
        }
    }
}

private fun PsiFile.atCaret(editor: Editor) = sequenceOf(editor.caretModel.offset, editor.caretModel.offset - 1)
    .filter { it >= 0 }.mapNotNull(::findElementAt).firstOrNull { it.node.elementType.isSlangIdentifierToken() }

private fun PsiFile.choices(editor: Editor) =
    captureChoices(this, atCaret(editor)?.textOffset ?: editor.caretModel.offset) as? IndexedChoices

internal class CaptureActions : DefaultActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isHideGroupIfEmpty = true
        e.presentation.isEnabledAndVisible = e.getData(CommonDataKeys.PSI_FILE)?.language === SlangLanguage.INSTANCE
    }
}

internal abstract class CaptureAction(key: String) : DumbAwareAction(message(key)) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    protected open fun available(project: Project, choices: IndexedChoices) = true
    protected abstract fun perform(project: Project, editor: Editor, choices: IndexedChoices)

    private fun context(e: AnActionEvent, execute: Boolean): Boolean {
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return false
        if (file.language !== SlangLanguage.INSTANCE) return false
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return false
        if (editor.isDisposed) return false
        val choices = file.choices(editor) ?: return false
        if (choices.isEmpty() || !available(file.project, choices)) return false
        if (execute) perform(file.project, editor, choices)
        return true
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = context(e, false)
    }

    override fun actionPerformed(e: AnActionEvent) {
        context(e, true)
    }
}

internal abstract class ResourceAction(private val command: CaptureCommand) : CaptureAction(command.key) {
    override fun available(project: Project, choices: IndexedChoices) = choices.available(project, command)
    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) = chooseCapture(editor, command, choices)
}

internal class TextureAction : ResourceAction(CaptureCommand.TEXTURE)
internal class BufferAction : ResourceAction(CaptureCommand.BUFFER)

internal class HistoryAction : CaptureAction("vision.history") {
    override fun available(project: Project, choices: IndexedChoices) = choices.hasResources
    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) = showHistory(editor, choices)
}

internal class EventAction : CaptureAction("vision.select") {
    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) = chooseEvent(editor, choices)
}

internal class ClearEventAction : CaptureAction("vision.clear") {
    override fun available(project: Project, choices: IndexedChoices) =
        project.serviceIfCreated<SelectedEvent>()?.siteFor(choices.snapshot) != null

    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) = project.service<SelectedEvent>().clearSelection()
}

internal class BindingsAction : CaptureAction("vision.inspect") {
    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) =
        inspectBindings(editor, choices.events(), overview = true)
}

internal class PipelineAction : CaptureAction("vision.pipeline") {
    override fun perform(project: Project, editor: Editor, choices: IndexedChoices) {
        val events = choices.events().inContext(project)
        if (events.size == 1) showPipeline(editor, events.single())
        else showPage(editor, message("vision.pipeline"), events, label = { "${it.label(false)} · ${it.site.path}" }) {
            showPipeline(editor, it)
        }
    }
}

internal abstract class CaptureIntention(private val command: CaptureCommand) : IntentionAction {
    override fun getText() = command.title
    override fun getFamilyName() = text
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor, file: PsiFile) =
        file.choices(editor)?.available(project, command) == true

    override fun invoke(project: Project, editor: Editor, file: PsiFile) =
        chooseCapture(editor, command, file.choices(editor).orEmpty())
}

internal class InspectTexture : CaptureIntention(CaptureCommand.TEXTURE)
internal class InspectBuffer : CaptureIntention(CaptureCommand.BUFFER)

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
