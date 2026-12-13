package slanglsp.editor.rendergraph

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import slanglsp.SlangBundle.message
import slanglsp.gpu.RuntimeIndex

internal class GraphFile(val capture: String?) : LightVirtualFile(
    capture?.let { Path.of(it).fileName.toString() } ?: message("graph.title"), PlainTextFileType.INSTANCE, "",
) {
    init {
        isWritable = false
    }
}

@Service(Service.Level.PROJECT)
internal class GraphEditors(private val project: Project, private val scope: CoroutineScope) {
    fun observe(block: suspend CoroutineScope.() -> Unit) = scope.launch(Dispatchers.EDT, block = block)

    fun show() = open(null)

    fun open(path: String?) {
        if (path != null && path !in project.service<RuntimeIndex>().snapshot.fragments) return
        val manager = FileEditorManager.getInstance(project)
        val existing = manager.openFiles.firstOrNull { it is GraphFile && it.capture == path }
        manager.openFile(existing ?: GraphFile(path), true, true)
    }
}
