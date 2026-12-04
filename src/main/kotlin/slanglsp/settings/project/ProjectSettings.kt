package slanglsp.settings.project

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.EventDispatcher
import java.util.EventListener
import kotlin.concurrent.Volatile
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.formatting.clang.ClangFormatStyle

@Service(Service.Level.PROJECT)
@State(name = "SlangPersistentStateComponentConfig", storages = [Storage("SlangPluginSettings.xml")])
class ProjectSettings : PersistentStateComponent<ProjectSettings.State> {
    enum class InlayVisibility { ALWAYS, PUSH_TO_HINT, NEVER }

    data class State(
        var additionalIncludePaths: MutableList<String?> = mutableListOf(),
        var predefinedMacros: MutableList<String?> = mutableListOf(),
        // Preserve the old per-project external directory as an override of the IDE default.
        var explicitSlangdLocation: String = "",
        var serverSourceOrder: List<Source> = Source.entries.toList(),
        // Keep the old vcpkg opt-out until the project chooses a new priority order.
        var useLocalVcpkgSlangd: Boolean = true,
        var enableInlayHintsForDeducedTypes: Boolean = true,
        var enableInlayHintsForParameterNames: Boolean = false,
        var inlayHintsOnControl: Boolean = false,
        var enableInlayHints: Boolean = true,
        var reservePushToHint: Boolean = true,
        var inlayVisibility: InlayVisibility? = null,
        var enableSearchingSubDirectoriesOfWorkspace: Boolean = true,
        var useSlangdUnusedDiagnosticsOnly: Boolean = false,
        var clangFormatLocation: String = "",
        var clangFormatStyle: String = "file",

        // Empty means the Slang code-style scheme; non-empty values remain explicit overrides.
        var clangFormatFallbackStyle: String = "",
        var allowLineBreakChangesInRangeFormatting: Boolean = false
    ) {
        internal fun snapshot(): State =
            copy(
                additionalIncludePaths = additionalIncludePaths.toMutableList(),
                predefinedMacros = predefinedMacros.toMutableList(),
                serverSourceOrder = (serverSourceOrder + Source.entries).distinct(),
            )

        internal fun defaultInlayVisibility(): InlayVisibility =
            inlayVisibility ?: if (inlayHintsOnControl) InlayVisibility.PUSH_TO_HINT else InlayVisibility.ALWAYS

        fun createServerSettings(): MutableMap<String?, Any?> {
            val settings: MutableMap<String?, Any?> = HashMap()
            settings["slang.additionalSearchPaths"] = additionalIncludePaths
            settings["slang.predefinedMacros"] = predefinedMacros
            settings["slang.enableCommitCharactersInAutoCompletion"] = "membersOnly"
            settings["slang.inlayHints.deducedTypes"] = enableInlayHintsForDeducedTypes
            settings["slang.inlayHints.parameterNames"] = enableInlayHintsForParameterNames
            settings["slang.searchInAllWorkspaceDirectories"] = enableSearchingSubDirectoriesOfWorkspace
            settings["slang.format.clangFormatLocation"] = clangFormatLocation
            settings["slang.format.clangFormatStyle"] = clangFormatStyle
            settings["slang.format.clangFormatFallbackStyle"] = clangFormatFallbackStyle.ifBlank {
                ClangFormatStyle.DEFAULT_STYLE
            }
            settings["slang.format.allowLineBreakChangesInRangeFormatting"] = allowLineBreakChangesInRangeFormatting

            return settings
        }
    }

    @Volatile private var state = State()
    internal fun interface Listener : EventListener {
        fun settingsChanged()
    }

    private val changes = EventDispatcher.create(Listener::class.java)

    internal fun onChange(lifetime: Disposable, listener: Listener) {
        changes.addListener(listener, lifetime)
    }

    fun setState(otherState: State) {
        val next = otherState.snapshot()
        if (state != next) {
            state = next
            changes.multicaster.settingsChanged()
        }
    }

    // Published states are never mutated or exposed to callers.
    override fun getState(): State = state.snapshot()

    internal fun showInlaysAlways(): Boolean {
        val current = state
        return current.enableInlayHints && current.defaultInlayVisibility() == InlayVisibility.ALWAYS
    }

    internal fun pushToHintEnabled(): Boolean {
        val current = state
        return current.enableInlayHints && current.reservePushToHint &&
            current.defaultInlayVisibility() == InlayVisibility.PUSH_TO_HINT
    }

    override fun loadState(config: State) {
        setState(config)
    }

    companion object {
        fun getInstance(project: Project): ProjectSettings {
            return project.service<ProjectSettings>()
        }
    }
}
