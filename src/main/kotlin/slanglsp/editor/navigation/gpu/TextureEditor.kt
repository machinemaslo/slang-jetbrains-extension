package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBLabel
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import javax.swing.JComponent
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.gpu.runtime.CaptureSelection
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.selection

/** Editor history may retain a virtual file after closing its tab. Keep only a mapping token here. */
internal class TextureFile(name: String, val selection: CaptureSelection) : LightVirtualFile(name) {
    init {
        isWritable = false
    }
}

internal fun openTexture(project: Project, choice: CaptureChoice) {
    if (project.isDisposed || !ProjectTrust.isTrusted(project) || !choice.current(project) ||
        !choice.supports(CaptureCommand.TEXTURE, true)
    ) return
    val selection = choice.fragment.selection(choice.site, choice.before)
    val manager = FileEditorManager.getInstance(project)
    val resource = checkNotNull(choice.resource)
    val name = resource.name.ifBlank { resource.id }.substringAfterLast('/').substringAfterLast('\\').take(80)
    val file = manager.openFiles.filterIsInstance<TextureFile>().firstOrNull { it.selection == selection }
        ?: TextureFile("$name · #${choice.event.id}", selection)
    manager.openFile(file, true)
}

internal class TextureEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is TextureFile
    override fun getEditorTypeId() = "slang.capture.texture"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = TextureEditor(project, file as TextureFile)
}

private class TextureEditor(project: Project, private val texture: TextureFile) : UserDataHolderBase(), FileEditor {
    private val listeners = PropertyChangeSupport(this)
    private var valid = true
    private val panel: JComponent

    init {
        val selection = texture.selection
        val fragment = project.service<RuntimeIndex>().snapshot.fragments[selection.site.path]
        panel = if (fragment?.instance == selection.instance && ProjectTrust.isTrusted(project)) {
            val choice = CaptureChoice(fragment, selection.site, selection.beforeModification)
            choice.watch(project, this) {
                valid = false
                listeners.firePropertyChange(FileEditor.getPropValid(), true, false)
                FileEditorManager.getInstance(project).closeFile(texture)
            }
            TexturePanel(project, choice, this)
        } else JBLabel(message("gpu.nav.stale"))
    }

    override fun getComponent() = panel
    override fun getPreferredFocusedComponent() = panel
    override fun getName() = message("gpu.action.texture")
    override fun getFile() = texture
    override fun isValid() = valid
    override fun isModified() = false
    override fun setState(state: FileEditorState) = Unit
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = listeners.addPropertyChangeListener(listener)
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = listeners.removePropertyChangeListener(listener)
    override fun dispose() {
        valid = false
    }
}
