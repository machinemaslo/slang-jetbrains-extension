package slanglsp.editor.navigation.gpu

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.awt.RelativePoint
import slanglsp.SlangBundle.message
import slanglsp.analysis.EditorAnalysisTasks
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.connections.query.navigationTarget
import slanglsp.gpu.model.Link
import slanglsp.language.SlangLanguage

internal enum class Direction(iconName: String) {
    READERS("shaderReaders"),
    WRITERS("shaderWriters"),
    BOTH("shaderBoth");

    val icon = IconLoader.getIcon("/icons/$iconName.svg", Direction::class.java)

    val title get() = when (this) {
        READERS -> message("gpu.nav.readers")
        WRITERS -> message("gpu.nav.writers")
        BOTH -> message("gpu.nav.both")
    }
}

private val routeOrder = compareBy<Link>(
    { !it.outgoing }, { it.target.path }, { it.target.fact.entry }, { it.target.fact.offset },
    { it.runtime?.capture }, { it.runtime?.read }, { it.runtime?.access?.ordinal }, { it.view },
)

internal fun directionOf(links: Set<Link>) = when {
    links.all { it.outgoing } -> Direction.READERS
    links.none { it.outgoing } -> Direction.WRITERS
    else -> Direction.BOTH
}

internal class ShaderConnections(links: Set<Link>) {
    val routes = links.sortedWith(routeOrder)
    val destinations = routes.groupBy { it.target.key to it.target.fact.offset }.values.mapNotNull(::navigationTarget)
    val direct = destinations.singleOrNull()?.anchor
    val title = directionOf(links).title
}

internal fun routeText(link: Link): String {
    val target = link.target
    val destination = "${target.key.file} · ${target.fact.entry} · ${target.fact.name}"
    val capture = link.runtime
    val evidence = if (capture == null) {
        val level = if (link.verified) message("gpu.verified") else message("gpu.nav.inferred")
        "$level · ${link.evidence.path.substringAfterLast('/')} · ${link.view}"
    } else {
        val level = if (link.verified) message("gpu.captured") else message("gpu.probable")
        val events = buildList {
            capture.writer?.let { add(it.event) }
            addAll(capture.copies)
            add(capture.read)
        }.joinToString(" → ")
        val name = capture.capture.substringAfterLast('/').substringAfterLast('\\')
        "$level · $name · $events"
    }
    return if (link.outgoing) {
        message("gpu.nav.readBy", destination, evidence)
    } else {
        message("gpu.nav.writtenBy", destination, evidence)
    }
}

internal class ShaderConnectionsAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val links = source(e)?.connections().orEmpty()
        e.presentation.isEnabledAndVisible = links.any { it.verifiedDestination }
        if (links.isNotEmpty() && e.isFromContextMenu) {
            val direction = directionOf(links)
            e.presentation.text = direction.title
            e.presentation.icon = direction.icon
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val element = source(e) ?: return
        showConnections(editor, element, element.connections())
    }

    private fun source(e: AnActionEvent): PsiElement? {
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        if (file.language !== SlangLanguage.INSTANCE) return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val offset = editor.caretModel.offset
        val leaf = file.findElementAt(offset)
        if (leaf != null && possibleEndpoint(leaf)) return leaf
        return if (offset > 0) file.findElementAt(offset - 1)?.takeIf(::possibleEndpoint) else null
    }
}

internal fun PsiElement.connections(): Set<Link> =
    project.service<ResourceLinks>().relationships(containingFile, textOffset)

internal fun showConnections(
    editor: Editor, source: PsiElement, links: Set<Link>, point: RelativePoint? = null, direction: Direction? = null,
) {
    if (editor.isDisposed || !source.isValid) return
    val project = source.project
    fun stale() = HintManager.getInstance().showInformationHint(editor, message("gpu.nav.stale"))
    if (links.isEmpty() || source.connections() != links) {
        stale()
        return
    }
    val pointer = SmartPointerManager.createPointer(source)
    val selected = if (direction == null) links else links.filterTo(linkedSetOf()) {
        it.outgoing == (direction == Direction.READERS)
    }
    if (selected.none { it.verifiedDestination }) return stale()
    project.service<EditorAnalysisTasks>().launch<Pair<ShaderConnections, SmartPsiElementPointer<PsiElement>?>?>(
        directionOf(selected).title,
        compute = {
            val choices = ShaderConnections(selected)
            val destination = choices.destinations.singleOrNull()
            runReadActionBlocking {
                val current = pointer.element ?: return@runReadActionBlocking null
                if (current.connections() != links) return@runReadActionBlocking null
                choices to destination?.let { resolve(current, it) }?.let { SmartPointerManager.createPointer(it) }
            }
        },
        onSuccess = { result ->
            if (editor.isDisposed) return@launch
            if (result == null || pointer.element?.connections() != links) return@launch stale()
            val (choices, resolved) = result
            val target = resolved?.element
            if (choices.destinations.size > 1) {
                val anchor = point ?: JBPopupFactory.getInstance().guessBestPopupLocation(editor)
                ConnectionUsages(pointer, choices).show(editor, anchor)
            } else if (target == null) {
                stale()
            } else {
                OpenFileDescriptor(project, target.containingFile.virtualFile, target.textOffset).navigate(true)
            }
        },
    )
}
