package slanglsp.editor.navigation.cpp

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.SwingUtilities
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangFileType
import slanglsp.reflection.CppTarget
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionMetadataLookup
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.BuildChoice
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.ReflectionRelationship
import slanglsp.reflection.isRiderForWindows
import slanglsp.reflection.supportsCppReflection

class FindCppUsagesAction : CppReflectionAction(CppUsageSearch.Mode.FIND_USAGES)

abstract class CppReflectionAction internal constructor(private val mode: CppUsageSearch.Mode) : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        val file = event.getData(CommonDataKeys.PSI_FILE)
        val editor = event.getData(CommonDataKeys.EDITOR)
        val visible = project != null && supportsCppReflection() && file?.fileType === SlangFileType && editor != null &&
            offset(event, editor, updating = true)?.let { slangIdentifierAt(file, it) } != null
        event.presentation.isVisible = visible
        event.presentation.isEnabled = visible && !DumbService.isDumb(project)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val psi = event.getData(CommonDataKeys.PSI_FILE) ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        val offset = offset(event, editor, updating = false) ?: return
        val mouse = mouseShortcut(event)
        if (mode == CppUsageSearch.Mode.FIND_USAGES && mouse != null) {
            val position = mouse.locationOnScreen
            CppUsageSearch.start(psi, editor, offset, showUsages = { location, mapping, current ->
                CppQuickUsages.show(editor, null, position, location, mapping, current)
            })
        } else {
            CppUsageSearch.start(psi, editor, offset, mode = mode)
        }
    }

    private fun offset(event: AnActionEvent, editor: Editor, updating: Boolean): Int? {
        val mouse = mouseShortcut(event)
            ?: return event.getData(CommonDataKeys.CARET)?.offset ?: editor.caretModel.offset

        return if (updating) {
            event.updateSession.compute(this, "cppReflectionMouseOffset", ActionUpdateThread.EDT) {
                cppReflectionMouseOffset(editor, mouse)
            }
        } else {
            cppReflectionMouseOffset(editor, mouse)
        }
    }

    private fun mouseShortcut(event: AnActionEvent): MouseEvent? =
        if (event.place == ActionPlaces.MOUSE_SHORTCUT) event.inputEvent as? MouseEvent else null
}

internal fun cppReflectionMouseOffset(editor: Editor, mouse: MouseEvent): Int? {
    val component = editor.contentComponent
    val source = mouse.component
    // The shortcut dispatcher hit-tests the original event before AWT retargets it to the editor.
    if (!SwingUtilities.isDescendingFrom(source, component) && !SwingUtilities.isDescendingFrom(component, source)) {
        return null
    }
    val point = SwingUtilities.convertPoint(source, mouse.point, component)
    if (!component.contains(point) || !EditorUtil.isPointOverText(editor, point)) {
        return null
    }
    return editor.logicalPositionToOffset(editor.xyToLogicalPosition(point))
}

internal object CppUsageSearch {
    enum class Mode(
        @PropertyKey(resourceBundle = "messages.SlangBundle") val progressKey: String,
        @PropertyKey(resourceBundle = "messages.SlangBundle") val chooserKey: String,
    ) {
        FIND_USAGES("cpp.usages.progress", "cpp.usages.choose.declaration"),
        GO_TO_GENERATED("cpp.navigation.progress", "cpp.navigation.choose");

        fun targets(matches: List<CppTarget>): List<CppTarget> = when (this) {
            FIND_USAGES -> matches.filter { it.relationship == ReflectionRelationship.DECLARATION }
            GO_TO_GENERATED -> matches.sortedBy { it.relationship != ReflectionRelationship.DECLARATION }
        }
    }

    fun start(
        psi: PsiFile,
        editor: Editor,
        sourceOffset: Int,
        mode: Mode = Mode.FIND_USAGES,
        showUsages: (ReflectionLocation, Lookup.Mapped<CppTarget>, () -> Boolean) -> Unit = { location, mapping, current ->
            openCppUsages(editor, location, mapping, current)
        },
        finished: () -> Unit = {},
    ): Boolean {
        val project = psi.project
        if (project.isDisposed || editor.isDisposed) {
            return false
        }

        val source = captureSource(psi, editor, sourceOffset) ?: return false
        val name = runReadActionBlocking { slangIdentifierAt(psi, sourceOffset)?.text } ?: return false
        val editorStamp = editor.document.modificationStamp
        val navigation = project.service<ReflectionNavigation>()

        fun unavailable(reason: Unavailable) {
            notify(project, reason.message())
        }

        fun canUse(): Boolean {
            if (project.isDisposed || editor.isDisposed) {
                return false
            }
            if (DumbService.isDumb(project)) {
                notify(project, SlangBundle.message("cpp.usages.indexing"))
                return false
            }
            if (!source.isCurrent() || editor.document.modificationStamp != editorStamp) {
                unavailable(Unavailable.STALE)
                return false
            }
            return true
        }

        fun lookup(build: BuildChoice? = null, chosen: CppTarget? = null) {
            object : Task.Backgroundable(project, SlangBundle.message(mode.progressKey), true) {
                private var result: Lookup<CppTarget>? = null

                override fun run(indicator: ProgressIndicator) {
                    try {
                        if (DumbService.isDumb(project)) {
                            return
                        }
                        result = navigation.findCpp(source, indicator, build)
                    } catch (_: IndexNotReadyException) {
                        // A project model change can restart indexing.
                        result = null
                    }
                }

                override fun onSuccess() {
                    if (!canUse()) {
                        return
                    }
                    when (val resolved = result) {
                        null -> notify(project, SlangBundle.message("cpp.usages.indexing"))
                        is Lookup.ChooseBuild -> chooseReflectionBuild(project, resolved.choices) { lookup(build = it) }
                        is Lookup.Rejected -> unavailable(resolved.reason)
                        is Lookup.Mapped -> {
                            val problem = navigation.checkDocuments(resolved)
                            if (problem != null) {
                                unavailable(problem)
                                return
                            }
                            val matches = mode.targets(resolved.targets)
                            val target = if (chosen == null) matches.singleOrNull() else matches.singleOrNull { it == chosen }
                            when {
                                target != null && mode == Mode.FIND_USAGES ->
                                    showUsages(target.location, resolved, ::canUse)
                                target != null -> withCurrentReflection(project, resolved, { it?.let(::unavailable) }) {
                                    if (canUse()) {
                                        target.location.navigateToRange(project)
                                    }
                                }
                                chosen != null -> unavailable(Unavailable.STALE)
                                matches.isEmpty() -> notify(project, SlangBundle.message("cpp.usages.no.declaration"))
                                else -> choose(editor, mode, name, matches) { lookup(resolved.buildChoice, it) }
                            }
                        }
                    }
                }

                override fun onFinished() {
                    finished()
                }
            }.queue()
        }

        lookup()
        return true
    }

    fun captureSource(
        psi: PsiFile,
        editor: Editor,
        sourceOffset: Int,
    ): ReflectionMetadataLookup.SourcePosition? = runReadActionBlocking {
        if (!psi.isValid || psi.fileType !== SlangFileType) {
            return@runReadActionBlocking null
        }
        val file = psi.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return@runReadActionBlocking null
        val documents = FileDocumentManager.getInstance()
        val document = if (documents.getFile(editor.document) == file) {
            editor.document
        } else {
            documents.getDocument(file) ?: return@runReadActionBlocking null
        }
        ReflectionMetadataLookup.SourcePosition(file.toNioPath(), sourceOffset, document)
    }

    private fun choose(
        editor: Editor,
        mode: Mode,
        name: String,
        matches: List<CppTarget>,
        confirmed: (CppTarget) -> Unit,
    ) {
        val project = editor.project ?: return
        val sameFile = matches.all { it.location.file == matches.first().location.file }
        val options = matches.map {
            val label = when (it.relationship) {
                ReflectionRelationship.DECLARATION -> SlangBundle.message("cpp.navigation.declaration", it.text)
                ReflectionRelationship.DERIVED_VALUE -> if (it.text.isEmpty()) {
                    SlangBundle.message("cpp.navigation.generated.code")
                } else {
                    SlangBundle.message("cpp.navigation.generated.value", it.text)
                }
            }
            val path = label(project, it.location)
            val location = if (sameFile) "${it.location.file.name}:${it.location.line}" else path
            Choice(label, location, path, it)
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(options)
            .setTitle(SlangBundle.message(mode.chooserKey, name))
            .setRenderer(object : ColoredListCellRenderer<Choice>() {
                override fun customizeCellRenderer(
                    list: JList<out Choice>,
                    value: Choice?,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean,
                ) {
                    toolTipText = value?.path
                    if (value != null) {
                        append(value.label)
                        append("  ${value.location}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            })
            .setItemChosenCallback { confirmed(it.match) }
            .createPopup().showInBestPositionFor(editor)
    }

    private fun label(project: Project, location: ReflectionLocation): String {
        val path = location.file.path
        val prefix = project.basePath?.trimEnd('/')?.plus('/')
        val relative = if (prefix != null) path.removePrefix(prefix) else path
        return "$relative:${location.line}"
    }

    private data class Choice(val label: String, val location: String, val path: String, val match: CppTarget) {
        override fun toString(): String = "$label $location"
    }
}

internal fun chooseReflectionBuild(project: Project, choices: List<BuildChoice>, confirmed: (BuildChoice) -> Unit) {
    val options = choices.map { choice ->
        val identity = choice.identity
        val solution = choice.labels.joinToString()
        BuildChoiceRow("${choice.solution}: $solution → ${identity.target} [${identity.configuration}|${identity.platform}]", choice)
    }
    JBPopupFactory.getInstance().createPopupChooserBuilder(options)
        .setTitle(SlangBundle.message("cpp.usages.metadata.choose.build"))
        .setItemChosenCallback { confirmed(it.build) }
        .createPopup().showCenteredInCurrentWindow(project)
}

private data class BuildChoiceRow(val label: String, val build: BuildChoice) {
    override fun toString(): String = label
}

internal fun Unavailable.message(): @Nls String = when (this) {
    Unavailable.NO_ACTIVE_BUILD -> SlangBundle.message(
        if (isRiderForWindows()) "cpp.usages.metadata.no.msbuild" else "cpp.usages.metadata.no.build",
    )
    Unavailable.MISSING_PACK -> SlangBundle.message("cpp.usages.metadata.missing.pack")
    Unavailable.MISSING_SHADER -> SlangBundle.message("cpp.usages.metadata.missing.shader")
    Unavailable.NOT_MAPPED -> SlangBundle.message("cpp.usages.metadata.not.mapped")
    Unavailable.STALE -> SlangBundle.message("cpp.usages.metadata.stale")
    Unavailable.CONFLICTING -> SlangBundle.message("cpp.usages.metadata.conflicting")
    Unavailable.BUILD_CHANGED -> SlangBundle.message("cpp.usages.configuration.changed")
}

private val handoffLog = Logger.getInstance(FindCppUsagesAction::class.java)

private fun openCppUsages(
    source: Editor,
    location: ReflectionLocation,
    mapping: Lookup.Mapped<CppTarget>,
    current: () -> Boolean,
) {
    val project = source.project ?: return
    val (file, stamp, offset) = location
    if (project.isDisposed || source.isDisposed || !source.contentComponent.isShowing || !current()) {
        return
    }
    if (!file.isValid || FileDocumentManager.getInstance().getDocument(file)?.modificationStamp != stamp) {
        notify(project, Unavailable.STALE.message())
        return
    }

    val actions = ActionManager.getInstance()
    val find = actions.getAction(IdeActions.ACTION_FIND_USAGES)
    if (find == null) {
        notify(project, SlangBundle.message("cpp.usages.handoff.failed"))
        return
    }

    fun failed(reason: String) {
        handoffLog.info("Native C++ Find Usages: $reason for ${file.path}:$offset")
        notify(project, SlangBundle.message("cpp.usages.handoff.failed"))
    }

    val editors = FileEditorManagerEx.getInstanceEx(project)
    fun runInBackgroundEditor(target: Editor) {
        if (project.isDisposed || target.isDisposed) {
            return
        }
        editors.runWhenLoaded(target) {
            withCurrentReflection(project, mapping, { reason -> reason?.let { notify(project, it.message()) } }) navigate@{
                if (source.isDisposed || target.isDisposed || !source.contentComponent.isShowing || !current()) {
                    return@navigate
                }
                if (!file.isValid || target.document.modificationStamp != stamp) {
                    notify(project, Unavailable.STALE.message())
                    return@navigate
                }

                // Give the native action a showing C++ editor without selecting its tab.
                val root = SwingUtilities.getRootPane(source.contentComponent)
                val position = JBPopupFactory.getInstance().guessBestPopupLocation(source).screenPoint
                val restore = root?.let { hostPopupEditor(target, it.layeredPane, position) }
                if (restore == null) {
                    failed("could not host the background editor")
                    return@navigate
                }
                target.caretModel.moveToOffset(offset)
                actions.tryToExecute(find, null, target.contentComponent, ActionPlaces.EDITOR_POPUP, true)
                    .doWhenProcessed { restore() }
                    .doWhenRejected { reason -> failed("IDE rejected the action: ${reason ?: "no reason provided"}") }
            }
        }
    }

    val existing = openedTextEditor(editors, file)
    if (existing != null) {
        runInBackgroundEditor(existing)
        return
    }
    openBackgroundFileEditor(editors, file).whenCompleteAsync({ opened, failure ->
        val target = opened?.allEditors?.filterIsInstance<TextEditor>()?.firstOrNull()?.editor
        if (target == null) {
            failed(failure?.message ?: "no text editor")
        } else {
            runInBackgroundEditor(target)
        }
    }, { task -> ApplicationManager.getApplication().invokeLater(task, ModalityState.nonModal()) })
}

internal fun notify(project: Project, @Nls message: String) {
    if (!project.isDisposed) {
        NotificationGroupManager.getInstance().getNotificationGroup("Slang LSP")
            .createNotification(message, NotificationType.INFORMATION)
            .notify(project)
    }
}

internal fun slangIdentifierAt(file: PsiFile, offset: Int): PsiElement? =
    file.findElementAt(offset)?.takeIf(::isSlangIdentifier)
