package slanglsp.server

import com.intellij.openapi.project.Project
import com.intellij.psi.codeStyle.CodeStyleSettings
import com.intellij.util.containers.CollectionFactory
import slanglsp.formatting.clang.ClangFormatStyle
import slanglsp.server.nativeclient.notifyNativeSettingsChanged
import slanglsp.settings.codestyle.SlangCodeStyleSettings
import slanglsp.settings.codestyle.SlangCodeStyleSettings.SelectionLineBreaks
import slanglsp.settings.project.ProjectSettings

internal object ServerSettings {
    private data class Generations(val live: Long = 0, val semantic: Long = 0)
    // Project user data survives a dynamic unload and would retain the Slang classloader.
    private val generations = CollectionFactory.createConcurrentWeakMap<Project, Generations>()

    fun notifySettingsChanged(project: Project) {
        advance(project, semantic = false)
        notifyNativeSettingsChanged(project)
    }

    fun analysisGeneration(project: Project): Long = generations[project]?.live ?: 0

    fun semanticGeneration(project: Project): Long = generations[project]?.semantic ?: 0

    fun invalidateAnalysis(project: Project) = advance(project, semantic = true)

    private fun advance(project: Project, semantic: Boolean) {
        generations.compute(project) { _, previous ->
            val current = previous ?: Generations()
            Generations(current.live + 1, current.semantic + if (semantic) 1 else 0)
        }
    }

    fun settings(project: Project, codeStyle: CodeStyleSettings): MutableMap<String?, Any?> {
        val state = ProjectSettings.getInstance(project).getState()
        val settings = state.createServerSettings()
        val formatting = codeStyle.getCustomSettings(SlangCodeStyleSettings::class.java)
        if (formatting.USE_CLANG_FORMAT) {
            settings["slang.format.clangFormatLocation"] = formatting.clangFormatExecutable() ?: ""
            settings["slang.format.allowLineBreakChangesInRangeFormatting"] = when (formatting.SELECTION_LINE_BREAKS) {
                SelectionLineBreaks.PROJECT_DEFAULT -> state.allowLineBreakChangesInRangeFormatting
                SelectionLineBreaks.PRESERVE -> false
                SelectionLineBreaks.ALLOW -> true
            }
        }
        if (state.clangFormatFallbackStyle.isBlank()) {
            settings["slang.format.clangFormatFallbackStyle"] = ClangFormatStyle.clangFormatStyle(codeStyle)
        }
        return settings
    }
}
