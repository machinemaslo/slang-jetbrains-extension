package slanglsp.editor.navigation.cpp

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import slanglsp.SlangBundle
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation

/** Keep the last disk/model recheck off the UI thread, then dispatch only against still-current documents. */
internal fun withCurrentReflection(
    project: Project,
    mapping: ReflectionNavigation.Lookup.Mapped<*>,
    declined: (Unavailable?) -> Unit,
    navigate: () -> Unit,
) {
    val navigation = project.service<ReflectionNavigation>()
    object : Task.Backgroundable(project, SlangBundle.message("cpp.usages.validate.progress"), true) {
        private var problem: Unavailable? = null
        private var indexing = false

        override fun run(indicator: ProgressIndicator) {
            try {
                problem = navigation.checkCurrent(mapping, indicator)
            } catch (_: IndexNotReadyException) {
                indexing = true
            }
        }

        override fun onSuccess() {
            if (project.isDisposed) {
                declined(null)
            } else if (indexing || DumbService.isDumb(project)) {
                notify(project, SlangBundle.message("cpp.usages.indexing"))
                declined(null)
            } else {
                val reason = problem ?: navigation.checkDocuments(mapping)
                if (reason == null) {
                    navigate()
                } else {
                    declined(reason)
                }
            }
        }

        override fun onCancel() {
            declined(null)
        }
    }.queue()
}

internal fun ReflectionLocation.navigateToRange(project: Project) {
    val descriptor = OpenFileDescriptor(project, file, offset)
    if (!file.isValid || !descriptor.navigateInEditor(project, true)) {
        return
    }

    val editors = FileEditorManager.getInstance(project)
    val editor = (editors.getSelectedEditor(file) as? TextEditor)?.editor ?: return
    editors.runWhenLoaded(editor) {
        if (!editor.isDisposed && editor.document.modificationStamp == stamp) {
            editor.selectionModel.setSelection(offset, endOffset)
        }
    }
}
