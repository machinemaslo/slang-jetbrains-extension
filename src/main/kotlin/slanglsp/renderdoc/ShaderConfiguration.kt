package slanglsp.renderdoc

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import slanglsp.analysis.sourceDigest
import slanglsp.settings.project.ProjectSettings

internal val shaderDatabases = setOf("compile_commands.json", "build.ninja")
internal val buildInputs = shaderDatabases + setOf("slangconfig.json", "CMakeLists.txt", "CMakePresets.json")
internal val shaderExtensions = setOf("spv", "dxil", "dxbc", "cso")

/** Project build settings are invalidation inputs only. Never invoke a compiler or build system. */
internal suspend fun Project.shaderConfiguration(): String {
    val inputs = smartReadAction(this) {
        val scope = GlobalSearchScope.projectScope(this)
        val documents = FileDocumentManager.getInstance()
        buildInputs.flatMap { FilenameIndex.getVirtualFilesByName(it, scope) }.map { file ->
            val document = documents.getCachedDocument(file)
            val unsaved = document?.takeIf { documents.isDocumentUnsaved(it) }?.modificationStamp
            "${file.path}:${file.timeStamp}:${file.length}:$unsaved"
        }.sorted()
    }
    return sourceDigest(service<ProjectSettings>().sourceAnalysisSettings().toString() + inputs)
}
