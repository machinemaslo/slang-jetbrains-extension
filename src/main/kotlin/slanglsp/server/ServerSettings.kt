package slanglsp.server

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.codeStyle.CodeStyleSettings
import slanglsp.formatting.clang.ClangFormatStyle
import slanglsp.server.nativeclient.notifyNativeSettingsChanged
import slanglsp.settings.codestyle.SlangCodeStyleSettings
import slanglsp.settings.codestyle.SlangCodeStyleSettings.SelectionLineBreaks
import slanglsp.settings.project.ProjectSettings

internal object ServerSettings {
    private data class Generations(val live: Long = 0, val semantic: Long = 0)
    private val generations = Key.create<Generations>("slang.server.analysisGenerations")

    fun notifySettingsChanged(project: Project) {
        advance(project, semantic = false)
        notifyNativeSettingsChanged(project)
    }

    fun analysisGeneration(project: Project): Long = project.getUserData(generations)?.live ?: 0

    fun semanticGeneration(project: Project): Long = project.getUserData(generations)?.semantic ?: 0

    fun invalidateAnalysis(project: Project) = advance(project, semantic = true)

    private fun advance(project: Project, semantic: Boolean) {
        synchronized(generations) {
            val current = project.getUserData(generations) ?: Generations()
            project.putUserData(generations, Generations(current.live + 1, current.semantic + if (semantic) 1 else 0))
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
