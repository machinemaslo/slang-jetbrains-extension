package slanglsp.editor.rendergraph

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

internal class GraphEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is GraphFile || file is TextureFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        if (file is TextureFile) TextureEditor(project, file) else GraphEditor(project, file as GraphFile)

    override fun getEditorTypeId() = "slang.renderGraph"
    override fun getPolicy() = FileEditorPolicy.HIDE_OTHER_EDITORS
}
