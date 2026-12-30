package slanglsp.settings.project

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.EventDispatcher
import java.util.Collections
import java.util.EventListener
import kotlin.concurrent.Volatile
import slanglsp.build.BuildOptions
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.formatting.clang.ClangFormatStyle

/** Project inputs shared by the compiler and headless semantic requests. */
internal data class SourceAnalysisSettings(
    val additionalIncludePaths: List<String?>,
    val predefinedMacros: List<String?>,
    val enableSearchingSubDirectoriesOfWorkspace: Boolean,
    val explicitSlangdLocation: String,
    val serverSourceOrder: List<Source>,
    val useLocalVcpkgSlangd: Boolean,
    val inheritProjectSettings: Boolean = true,
    val matrixLayout: MatrixLayout = MatrixLayout.DEFAULT,
) {
    fun serverConfiguration(): Map<String?, Any?> =
        sourceServerConfiguration(additionalIncludePaths, predefinedMacros, enableSearchingSubDirectoriesOfWorkspace)
}

private fun sourceServerConfiguration(paths: List<String?>, macros: List<String?>, searchWorkspace: Boolean) =
    mutableMapOf<String?, Any?>(
        "slang.additionalSearchPaths" to paths,
        "slang.predefinedMacros" to macros,
        "slang.searchInAllWorkspaceDirectories" to searchWorkspace,
    )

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
        var allowLineBreakChangesInRangeFormatting: Boolean = false,
        var shaderBuilds: BuildOptions = BuildOptions(),
    ) {
        internal fun snapshot(): State =
            copy(
                additionalIncludePaths = additionalIncludePaths.toMutableList(),
                predefinedMacros = predefinedMacros.toMutableList(),
                serverSourceOrder = (serverSourceOrder + Source.entries).distinct(),
                shaderBuilds = shaderBuilds.snapshot(),
            )

        internal fun defaultInlayVisibility(): InlayVisibility =
            inlayVisibility ?: if (inlayHintsOnControl) InlayVisibility.PUSH_TO_HINT else InlayVisibility.ALWAYS

        internal fun sourceAnalysisSettings(variant: ShaderVariant = shaderBuilds.active): SourceAnalysisSettings {
            val overridden = variant.defines.mapTo(hashSetOf()) { it.substringBefore('=') }
            val inherit = variant.inheritProjectSettings
            val macros = if (inherit) {
                predefinedMacros.filterNot { it?.substringBefore('=')?.trim() in overridden } + variant.defines
            } else {
                variant.defines.toList()
            }
            return SourceAnalysisSettings(
                Collections.unmodifiableList(variant.includePaths + if (inherit) additionalIncludePaths else emptyList()),
                Collections.unmodifiableList(macros),
                inherit && enableSearchingSubDirectoriesOfWorkspace,
                explicitSlangdLocation,
                Collections.unmodifiableList(serverSourceOrder.toList()),
                useLocalVcpkgSlangd,
                inherit,
                variant.matrixLayout,
            )
        }

        fun createServerSettings(): MutableMap<String?, Any?> {
            val analysis = sourceAnalysisSettings()
            val settings = sourceServerConfiguration(
                analysis.additionalIncludePaths, analysis.predefinedMacros, analysis.enableSearchingSubDirectoriesOfWorkspace,
            )
            settings["slang.enableCommitCharactersInAutoCompletion"] = "membersOnly"
            settings["slang.inlayHints.deducedTypes"] = enableInlayHintsForDeducedTypes
            settings["slang.inlayHints.parameterNames"] = enableInlayHintsForParameterNames
            settings["slang.format.clangFormatLocation"] = clangFormatLocation
            settings["slang.format.clangFormatStyle"] = clangFormatStyle
            settings["slang.format.clangFormatFallbackStyle"] = clangFormatFallbackStyle.ifBlank {
                ClangFormatStyle.DEFAULT_STYLE
            }
            settings["slang.format.allowLineBreakChangesInRangeFormatting"] = allowLineBreakChangesInRangeFormatting

            return settings
        }
    }

    private class Configuration(val state: State, previousAnalysis: SourceAnalysisSettings? = null) {
        val projectOverrides = state.additionalIncludePaths.any { !it.isNullOrBlank() } ||
            state.predefinedMacros.any { !it.isNullOrBlank() }

        val analysis = state.sourceAnalysisSettings().let { next ->
            // Retain the identity across display-only changes, but not a semantic change and revert.
            previousAnalysis?.takeIf { it == next } ?: next
        }
    }

    private val configurationLock = Any()
    @Volatile private var configuration = Configuration(State())
    internal fun interface Listener : EventListener {
        fun settingsChanged()
    }

    private val changes = EventDispatcher.create(Listener::class.java)

    internal fun onChange(lifetime: Disposable, listener: Listener) {
        changes.addListener(listener, lifetime)
    }

    fun setState(otherState: State) {
        val next = otherState.snapshot()
        if (!next.shaderBuilds.valid()) next.shaderBuilds = BuildOptions(validation = ValidationMode.OFF)
        synchronized(configurationLock) {
            val current = configuration
            if (current.state == next) {
                return
            }
            configuration = Configuration(next, current.analysis)
        }
        changes.multicaster.settingsChanged()
    }

    // Published states are never mutated or exposed to callers.
    override fun getState(): State = configuration.state.snapshot()

    internal fun sourceAnalysisSettings(): SourceAnalysisSettings = configuration.analysis

    internal fun sourceAnalysisSettings(variant: ShaderVariant): SourceAnalysisSettings {
        val current = configuration
        val builds = current.state.shaderBuilds
        if (variant.name == builds.selected && variant == builds.active) return current.analysis
        return current.state.sourceAnalysisSettings(variant)
    }

    internal fun hasProjectOverrides(): Boolean = configuration.projectOverrides

    internal fun isActive(variant: ShaderVariant): Boolean = configuration.state.shaderBuilds.active == variant

    internal fun activeShaderVariant(): ShaderVariant = configuration.state.shaderBuilds.active.snapshot()

    internal fun showInlaysAlways(): Boolean {
        val current = configuration.state
        return current.enableInlayHints && current.defaultInlayVisibility() == InlayVisibility.ALWAYS
    }

    internal fun pushToHintEnabled(): Boolean {
        val current = configuration.state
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
