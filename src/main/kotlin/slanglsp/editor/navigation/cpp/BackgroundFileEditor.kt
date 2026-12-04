package slanglsp.editor.navigation.cpp

import com.intellij.openapi.fileEditor.FileEditorComposite
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.CompletableFuture

/** The public background-open request moved between the 262 and 263 platform APIs. */
internal fun openBackgroundFileEditor(
    editors: FileEditorManagerEx,
    file: VirtualFile,
): CompletableFuture<FileEditorComposite?> {
    return try {
        val loader = FileEditorManagerEx::class.java.classLoader
        val requestType = try {
            loader.loadClass("com.intellij.openapi.fileEditor.FileEditorOpenRequest")
        } catch (_: ClassNotFoundException) {
            null
        }

        if (requestType != null) {
            val request = backgroundRequest(requestType, requestType.getMethod("defaults").invoke(null))
            val method = FileEditorManager::class.java.getMethod("requestOpenFile", VirtualFile::class.java, requestType)
            val opening = method.invoke(editors, file, request) as CompletableFuture<*>
            opening.thenApply { it as FileEditorComposite? }
        } else {
            val legacyType = loader.loadClass("com.intellij.openapi.fileEditor.ex.FileEditorOpenRequest")
            val request = backgroundRequest(legacyType, legacyType.getConstructor().newInstance())
            val method = FileEditorManagerEx::class.java.getMethod("openFile", VirtualFile::class.java, legacyType)
            CompletableFuture.completedFuture(method.invoke(editors, file, request) as FileEditorComposite?)
        }
    } catch (failure: ReflectiveOperationException) {
        CompletableFuture.failedFuture(failure.cause ?: failure)
    } catch (failure: LinkageError) {
        CompletableFuture.failedFuture(failure)
    }
}

private fun backgroundRequest(requestType: Class<*>, defaults: Any): Any {
    val flag = Boolean::class.javaPrimitiveType
    var request = defaults
    for ((method, enabled) in listOf(
        "withSelectAsCurrent" to false,
        "withRequestFocus" to false,
        "withReuseOpen" to true,
        "withUsePreviewTab" to false,
    )) {
        request = requestType.getMethod(method, flag).invoke(request, enabled)
    }
    return request
}
