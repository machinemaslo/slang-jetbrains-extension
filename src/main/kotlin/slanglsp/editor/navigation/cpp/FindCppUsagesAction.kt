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
import javax.swing.SwingUtilities
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.reflection.CppDeclaration
import slanglsp.reflection.CppLocation
import slanglsp.reflection.ReflectionMetadataLookup
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.BuildChoice
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.isRiderForWindows
import slanglsp.reflection.supportsCppReflection

class FindCppUsagesAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        if (project == null || !supportsCppReflection() || structName(event) == null) {
            event.presentation.isEnabledAndVisible = false
        } else {
            event.presentation.isVisible = true
            event.presentation.isEnabled = !DumbService.isDumb(project)
        }
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val psi = event.getData(CommonDataKeys.PSI_FILE) ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        val offset = event.getData(CommonDataKeys.CARET)?.offset ?: editor.caretModel.offset
        val stamp = editor.document.modificationStamp
        ReflectionHeaderSetup.checkVersion(project) { replaced ->
            if (!replaced && !editor.isDisposed && editor.document.modificationStamp == stamp) {
                CppUsageSearch.start(psi, editor, offset, unavailable = { reason ->
                    if (reason == Unavailable.MISSING_PACK || reason == Unavailable.NO_ACTIVE_BUILD) {
                        ReflectionHeaderSetup.open(project, reason.message()) {}
                    } else {
                        notify(project, reason.message())
                    }
                })
            }
        }
    }

    private fun structName(event: AnActionEvent): String? {
        val file = event.getData(CommonDataKeys.PSI_FILE) ?: return null
        val caret = event.getData(CommonDataKeys.CARET) ?: event.getData(CommonDataKeys.EDITOR)?.caretModel?.primaryCaret
        return caret?.let { structNameAt(file, it.offset) }
    }
}

internal object CppUsageSearch {
    fun start(
        psi: PsiFile,
        editor: Editor,
        sourceOffset: Int,
        unavailable: (Unavailable) -> Unit = { notify(psi.project, it.message()) },
        showUsages: (CppLocation, Lookup.Mapped<CppDeclaration>, () -> Boolean) -> Unit = { location, mapping, current ->
            openCppUsages(editor, location, mapping, current, unavailable)
        },
        finished: () -> Unit = {},
    ): Boolean {
        val project = psi.project
        if (project.isDisposed || editor.isDisposed) {
            return false
        }

        val declaration = captureDeclaration(psi, editor, sourceOffset) ?: return false
        val editorStamp = editor.document.modificationStamp
        val navigation = project.service<ReflectionNavigation>()

        fun canUse(): Boolean {
            if (project.isDisposed || editor.isDisposed) {
                return false
            }
            if (DumbService.isDumb(project)) {
                notify(project, SlangBundle.message("cpp.usages.indexing"))
                return false
            }
            if (!declaration.isCurrent() || editor.document.modificationStamp != editorStamp) {
                unavailable(Unavailable.STALE)
                return false
            }
            return true
        }

        fun lookup(build: BuildChoice? = null, chosen: CppDeclaration? = null) {
            object : Task.Backgroundable(project, SlangBundle.message("cpp.usages.progress"), true) {
                private var result: Lookup<CppDeclaration>? = null

                override fun run(indicator: ProgressIndicator) {
                    try {
                        if (DumbService.isDumb(project)) {
                            return
                        }
                        result = navigation.findCpp(declaration, indicator, build)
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
                        is Lookup.ChooseBuild -> chooseBuild(project, resolved.choices) { lookup(build = it) }
                        is Lookup.Rejected -> unavailable(resolved.reason)
                        is Lookup.Mapped -> {
                            val problem = navigation.checkDocuments(resolved)
                            if (problem != null) {
                                unavailable(problem)
                                return
                            }
                            val matches = resolved.targets
                            val target = if (chosen == null) matches.singleOrNull() else matches.singleOrNull {
                                it.type == chosen.type && it.location.file == chosen.location.file &&
                                    it.location.offset == chosen.location.offset
                            }
                            when {
                                target != null -> showUsages(target.location, resolved, ::canUse)
                                chosen != null -> unavailable(Unavailable.STALE)
                                else -> choose(project, declaration.name, matches) { lookup(resolved.buildChoice, it) }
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

    fun captureDeclaration(
        psi: PsiFile,
        editor: Editor,
        sourceOffset: Int,
    ): ReflectionMetadataLookup.Declaration? = runReadActionBlocking {
        if (!psi.isValid) {
            return@runReadActionBlocking null
        }
        val declaration = structDeclarationAt(psi, sourceOffset) ?: return@runReadActionBlocking null
        val file = psi.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return@runReadActionBlocking null
        val documents = FileDocumentManager.getInstance()
        val document = if (documents.getFile(editor.document) == file) {
            editor.document
        } else {
            documents.getDocument(file) ?: return@runReadActionBlocking null
        }
        ReflectionMetadataLookup.Declaration(file.toNioPath(), declaration.textOffset, declaration.text, document)
    }

    private fun choose(
        project: Project,
        name: String,
        matches: List<CppDeclaration>,
        confirmed: (CppDeclaration) -> Unit,
    ) {
        val options = matches.map { Choice("${it.type} — ${label(project, it.location)}", it) }
        JBPopupFactory.getInstance().createPopupChooserBuilder(options)
            .setTitle(SlangBundle.message("cpp.usages.choose.type", name))
            .setItemChosenCallback { confirmed(it.match) }
            .createPopup().showCenteredInCurrentWindow(project)
    }

    private fun chooseBuild(
        project: Project,
        choices: List<BuildChoice>,
        confirmed: (BuildChoice) -> Unit,
    ) {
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

    private fun label(project: Project, location: CppLocation): String {
        val path = location.file.path
        val prefix = project.basePath?.trimEnd('/')?.plus('/')
        val relative = if (prefix != null) path.removePrefix(prefix) else path
        return "$relative:${location.line}"
    }

    private data class Choice(val label: String, val match: CppDeclaration) {
        override fun toString(): String = label
    }

    private data class BuildChoiceRow(val label: String, val build: BuildChoice) {
        override fun toString(): String = label
    }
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
    location: CppLocation,
    mapping: Lookup.Mapped<CppDeclaration>,
    current: () -> Boolean,
    unavailable: (Unavailable) -> Unit,
) {
    val project = source.project ?: return
    val (file, stamp, offset) = location
    if (project.isDisposed || source.isDisposed || !source.contentComponent.isShowing || !current()) {
        return
    }
    if (!file.isValid || FileDocumentManager.getInstance().getDocument(file)?.modificationStamp != stamp) {
        unavailable(Unavailable.STALE)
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
            withCurrentReflection(project, mapping, { reason -> reason?.let(unavailable) }) navigate@{
                if (source.isDisposed || target.isDisposed || !source.contentComponent.isShowing || !current()) {
                    return@navigate
                }
                if (!file.isValid || target.document.modificationStamp != stamp) {
                    unavailable(Unavailable.STALE)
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

internal fun structNameAt(file: PsiFile, offset: Int): String? = structDeclarationAt(file, offset)?.text

internal fun structDeclarationAt(file: PsiFile, offset: Int): PsiElement? {
    if (file.fileType !== SlangFileType) {
        return null
    }
    val current = file.findElementAt(offset)
    if (current.isStructKeyword()) {
        val next = current.adjacentCodeToken()
        return next?.takeIf(::isSlangIdentifier)
    }
    val previous = if (offset > 0) file.findElementAt(offset - 1) else null
    for (token in listOfNotNull(current, previous).distinct()) {
        if (isSlangIdentifier(token) && token.adjacentCodeToken(forward = false).isStructKeyword()) {
            return token
        }
    }
    return null
}

private fun PsiElement?.isStructKeyword(): Boolean = this?.node?.elementType === SlangLexer.KEYWORD && text == "struct"
