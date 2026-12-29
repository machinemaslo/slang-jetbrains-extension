package slanglsp.editor.inlay

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayActionData
import com.intellij.codeInsight.hints.declarative.InlayActionHandler
import com.intellij.codeInsight.hints.declarative.InlayActionPayload
import com.intellij.codeInsight.hints.declarative.StringInlayActionPayload
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.OwnBypassCollector
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import javax.swing.Icon
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.inspectBindings
import slanglsp.gpu.runtime.CaptureSelection
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.selection

private fun CaptureSelection.token() = "$instance:${site.event}:${site.ordinal}:$record:$beforeModification"

internal class InspectCapturedValue : InlayActionHandler {
    override fun handleClick(e: EditorMouseEvent, payload: InlayActionPayload) {
        val project = e.editor.project ?: return
        val token = (payload as? StringInlayActionPayload)?.text ?: return
        val selected = project.service<SelectedEvent>().sample ?: return
        val fragment = project.service<RuntimeIndex>().snapshot.fragments[selected.site.path] ?: return
        if (selected.instance != fragment.instance || selected.token() != token.substringAfter(':')) return
        val site = if (token.startsWith("record:")) selected.site else selected.site.copy(ordinal = -1)
        inspectBindings(e.editor, listOf(CaptureChoice(fragment, site, selected.beforeModification)))
    }
}

/** A selected event never carries over to another revision of the same capture. */
@Service(Service.Level.PROJECT)
internal class SelectedEvent(private val project: Project) {
    private data class Selection(
        val sample: CaptureSelection,
        val fields: Map<String, String> = emptyMap(),
        val thumbnail: Icon? = null,
        val timing: String? = null,
    ) {
        val site get() = sample.site
        val mapping get() = sample.instance
    }

    @Volatile
    private var selected: Selection? = null
    val sample get() = selected?.sample

    fun eventFor(fragment: RuntimeFragment): Long? =
        selected?.takeIf { it.mapping == fragment.instance }?.site?.event

    fun timing(fragment: RuntimeFragment, event: Long): String? =
        selected?.takeIf { it.mapping == fragment.instance && it.site.event == event }?.timing

    fun measured(fragment: RuntimeFragment, site: CapturedSite, text: String) {
        val selection = selected ?: return
        if (selection.mapping == fragment.instance && selection.site.event == site.event && selection.site.path == site.path) {
            replace(selection.copy(timing = text))
        }
    }

    fun siteFor(snapshot: RuntimeSnapshot): CapturedSite? {
        val choice = selected ?: return null
        return choice.site.takeIf { snapshot.fragments[it.path]?.instance == choice.mapping }
    }

    fun thumbnail(fragment: RuntimeFragment, site: CapturedSite): Icon? =
        selected?.takeIf { it.mapping == fragment.instance && it.site == site }?.thumbnail

    fun beforeModification(fragment: RuntimeFragment, site: CapturedSite) =
        selected?.let { it.mapping == fragment.instance && it.site == site && it.sample.beforeModification } == true

    /** The token prevents late replay results from replacing a newer record or event. */
    fun inspect(
        fragment: RuntimeFragment, site: CapturedSite, record: Long = 0, beforeModification: Boolean = false,
    ): (Map<String, String>, Icon?) -> Unit {
        val choice = Selection(fragment.selection(site, beforeModification, record))
        replace(choice)
        return { fields, icon ->
            val active = selected
            if (active?.sample === choice.sample && project.service<RuntimeIndex>().snapshot.fragments[site.path] === fragment) {
                replace(active.copy(fields = fields, thumbnail = icon))
            }
        }
    }

    fun clearSelection() = replace(null)

    private fun Selection.affected(paths: MutableSet<String>) {
        val fragment = project.service<RuntimeIndex>().snapshot.fragments[site.path] ?: return
        if (mapping != fragment.instance) return
        val item = fragment.byEvent[site.event] ?: return
        for (shader in item.shaders) fragment.entries[shader]?.let { paths.add(it.path) }
        for ((shader, name) in item.push) {
            val key = shader to name
            fragment.pushSources[key]?.let { paths.add(it.path) }
            fragment.pushDeclarations[key]?.let { paths.add(it.path) }
        }
        item.accesses.getOrNull(site.ordinal)?.let { access ->
            fragment.declarations[access]?.let { paths.add(it.path) }
            fragment.bufferSources[access]?.let { paths.add(it.path) }
        }
    }

    private fun replace(next: Selection?) {
        val old = selected
        selected = next
        if (project.isDisposed || old == next) return
        val paths = hashSetOf<String>()
        next?.affected(paths)
        project.service<RuntimeIndex>().selectionChanged(next?.site?.path, paths.toSet())
        if (old?.sample?.instance != next?.sample?.instance || old?.site != next?.site) old?.affected(paths)
        if (paths.isEmpty()) return
        for (file in FileEditorManager.getInstance(project).openFiles) {
            if (file.path !in paths) continue
            val psi = PsiManager.getInstance(project).findFile(file) ?: continue
            DaemonCodeAnalyzer.getInstance(project).restart(psi, this)
        }
    }

    fun values(file: PsiFile, records: MutableSet<Int>? = null): Map<Int, String> {
        val choice = selected ?: return emptyMap()
        val fragment = project.service<RuntimeIndex>().snapshot.fragments[choice.site.path] ?: return emptyMap()
        if (fragment.instance != choice.mapping) return emptyMap()
        val event = fragment.byEvent[choice.site.event] ?: return emptyMap()
        val path = file.virtualFile?.path ?: return emptyMap()
        val hints = mutableMapOf<Int, String>()
        val ambiguous = hashSetOf<Int>()
        fun hint(offset: Int, name: String, text: String, prefix: String, buffer: Boolean = false) {
            if (text.isBlank() || text.length > 64 || text.any(Char::isISOControl)) return
            val leaf = file.findElementAt(offset) ?: return
            if (!leaf.textMatches(name)) return
            val end = leaf.textRange.endOffset
            if (buffer) records?.add(end)
            val value = prefix + text
            val previous = hints.put(end, value)
            if (previous != null && previous != value) ambiguous.add(end)
        }
        for ((shader, block, size, fields) in event.push) {
            val record = fragment.pushSources[shader to block] ?: continue
            if (record.path != path || fragment.versions.verifiedMatch(shader) == null) continue
            for ((name, _, value, byteOffset) in fields) {
                if (byteOffset !in 0 until size || value.length > 32) continue
                val offset = record.fields[name] ?: continue
                hint(offset, name, value, "= ")
            }
        }
        val access = event.accesses.getOrNull(choice.site.ordinal)
        val record = fragment.bufferSources[access]
        if (access != null && record?.path == path && choice.fields.isNotEmpty() &&
            fragment.versions.verifiedMatch(access.shader) != null
        ) {
            val phase = if (choice.sample.beforeModification) slanglsp.SlangBundle.message("vision.before", event.id.toString()) + " " else ""
            val binding = fragment.declarations[access]?.fact?.name ?: access.resource
            val type = record.type.substringAfter('<').substringBefore('>').substringAfterLast("::")
            hint(record.offset, type, "$binding[${choice.sample.record}]", phase, true)
            for ((name, value) in choice.fields) {
                val formatted = if (", " in value && "→" !in value) "($value)" else value
                hint(record.fields[name] ?: continue, name, formatted, "= ", true)
            }
        }
        return hints - ambiguous
    }
}

internal class CapturedValues : InlayHintsProvider {
    override fun createCollector(file: PsiFile, editor: Editor) = object : OwnBypassCollector {
        override fun collectHintsForFile(file: PsiFile, sink: InlayTreeSink) {
            val selection = file.project.service<SelectedEvent>()
            val sample = selection.sample ?: return
            val records = hashSetOf<Int>()
            val values = selection.values(file, records)
            if (selection.sample !== sample) return
            fun action(kind: String) = InlayActionData(StringInlayActionPayload("$kind:${sample.token()}"), "slang.capture.inspect")
            val buffer = action("record")
            val constants = action("constants")
            for ((offset, value) in values) {
                sink.addPresentation(InlineInlayPosition(offset, relatedToPrevious = true), hintFormat = HintFormat.default) {
                    text(value, if (offset in records) buffer else constants)
                }
            }
        }
    }
}
