package slanglsp.editor.navigation.cpp

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.ui.popup.JBPopupFactory
import slanglsp.SlangBundle
import slanglsp.language.SlangFileType
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionMetadataLookup.SlangTarget
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.BuildChoice
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.supportsCppReflection

class GotoSlangSourceAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        val visible = project != null && supportsCppReflection() && sourceLocation(event) != null
        event.presentation.isVisible = visible
        event.presentation.isEnabled = visible && !DumbService.isDumb(project)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        val source = sourceLocation(event) ?: return
        val navigation = project.service<ReflectionNavigation>()

        fun sourceIsCurrent(): Boolean =
            !editor.isDisposed && source.file.isValid && editor.document.modificationStamp == source.stamp

        fun lookup(build: BuildChoice? = null) {
            object : Task.Backgroundable(project, SlangBundle.message("cpp.usages.slang.source.progress"), true) {
                private var result: Lookup<SlangTarget>? = null

                override fun run(indicator: ProgressIndicator) {
                    try {
                        result = navigation.findSlang(source, indicator, build)
                    } catch (_: IndexNotReadyException) {
                        result = null
                    }
                }

                override fun onSuccess() {
                    if (project.isDisposed) {
                        return
                    }
                    if (!sourceIsCurrent()) {
                        notify(project, Unavailable.STALE.message())
                        return
                    }
                    when (val mapped = result) {
                        null -> notify(project, SlangBundle.message("cpp.usages.indexing"))
                        is Lookup.Rejected -> notify(project, mapped.reason.message())
                        is Lookup.ChooseBuild -> chooseReflectionBuild(project, mapped.choices) { lookup(it) }
                        is Lookup.Mapped -> {
                            val open: (SlangTarget) -> Unit = { target ->
                                withCurrentReflection(project, mapped, { it?.let { reason -> notify(project, reason.message()) } }) {
                                    if (sourceIsCurrent()) {
                                        target.location.navigateToRange(project)
                                    }
                                }
                            }
                            val targets = mapped.targets.distinctBy { it.location }
                            val single = targets.singleOrNull()
                            if (single != null) {
                                open(single)
                            } else {
                                JBPopupFactory.getInstance().createPopupChooserBuilder(targets.map(::SourceChoice))
                                    .setTitle(SlangBundle.message("cpp.usages.slang.choose"))
                                    .setItemChosenCallback { open(it.target) }
                                    .createPopup().showCenteredInCurrentWindow(project)
                            }
                        }
                    }
                }
            }.queue()
        }

        lookup()
    }

    private fun sourceLocation(event: AnActionEvent): ReflectionLocation? {
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return null
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return null
        if (!file.isInLocalFileSystem || file.fileType === SlangFileType) {
            return null
        }
        val offset = event.getData(CommonDataKeys.CARET)?.offset ?: editor.caretModel.offset
        return ReflectionLocation(file, document.modificationStamp, offset, document.getLineNumber(offset) + 1)
    }

    private data class SourceChoice(val target: SlangTarget) {
        override fun toString(): String = target.label()
    }
}
