package slanglsp.build

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.annotations.Transient
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.build.targets.shaderOutput
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

private val macro = Regex("""[A-Za-z_][A-Za-z_0-9]*(=[A-Za-z_0-9.+-]+)?""")
internal val optimizationLevels = listOf("", "-O0", "-O1", "-O2", "-O3")
internal val debugLevels = listOf("", "-g0", "-g1", "-g2", "-g3")

enum class MatrixLayout(val flag: String) {
    DEFAULT(""),
    ROW_MAJOR("-matrix-layout-row-major"),
    COLUMN_MAJOR("-matrix-layout-column-major"),
}

/** XML state is mutable for the platform serializer. Callers receive detached snapshots. */
data class ShaderVariant(
    var name: String = "Default",
    var target: String = "spirv",
    var profile: String = "spirv_1_5",
    var optimization: String = "-O0",
    var defines: List<String> = emptyList(),
    var includePaths: List<String> = emptyList(),
    var debugInfo: String = "",
    var matrixLayout: MatrixLayout = MatrixLayout.DEFAULT,
    var emitSpirvDirectly: Boolean = false,
    /** Display-only record of the original input and entry, independent of the editable name. */
    var recordedFrom: String = "",
    var inheritProjectSettings: Boolean = true,
    var maxGroupX: Int = 0,
    var maxGroupY: Int = 0,
    var maxGroupZ: Int = 0,
    var maxInvocations: Int = 0,
    var maxSharedBytes: Int = 0,
) {
    internal fun limits() = listOf(maxGroupX, maxGroupY, maxGroupZ, maxInvocations, maxSharedBytes)

    fun isValid(): Boolean {
        if (limits().any { it < 0 }) return false
        if (name.isBlank() || name != name.trim() || name.any(Char::isISOControl)) return false
        if (optimization !in optimizationLevels || debugInfo !in debugLevels) return false
        val output = shaderOutput(target) ?: return false
        if (profile !in output.profiles || emitSpirvDirectly && !output.supportsDirectSpirv) return false
        if (recordedFrom.any(Char::isISOControl)) return false
        if (!defines.all(macro::matches) || defines.distinctBy { it.substringBefore('=') }.size != defines.size) return false
        return includePaths.all { path ->
            path.isNotBlank() && !path.startsWith('@') && !path.startsWith('-') && !path.any(Char::isISOControl) &&
                try {
                    Path.of(path)
                    true
                } catch (_: InvalidPathException) {
                    false
                }
        }
    }

    internal fun snapshot() = copy(defines = defines.toList(), includePaths = includePaths.toList())

    internal fun codeGenerationFlags(): List<String> {
        require(isValid())
        return buildList {
            if (optimization.isNotEmpty()) add(optimization)
            if (debugInfo.isNotEmpty()) add(debugInfo)
            if (emitSpirvDirectly) add("-emit-spirv-directly")
        }
    }
}

enum class ValidationMode { OFF, SAVE, SAVE_ALL, TYPING }

data class BuildOptions(
    var variants: List<ShaderVariant> = listOf(ShaderVariant()),
    var selected: String = "Default",
    var validation: ValidationMode = ValidationMode.SAVE,
    var delayMillis: Int = 750,
    var sourceDelayMillis: Int = 250,
) {
    @get:Transient
    val active: ShaderVariant get() = variants.first { it.name == selected }

    internal fun automaticVariants(): List<ShaderVariant> = when (validation) {
        ValidationMode.OFF -> emptyList()
        ValidationMode.SAVE_ALL -> listOf(active) + variants.filterNot { it.name == selected }
        ValidationMode.SAVE, ValidationMode.TYPING -> listOf(active)
    }

    internal fun valid() = delayMillis in 200..10000 && sourceDelayMillis in 200..10000 && variants.any { it.name == selected } &&
        variants.all(ShaderVariant::isValid) && variants.distinctBy { it.name.lowercase() }.size == variants.size

    internal fun snapshot() = copy(variants = variants.map(ShaderVariant::snapshot))
}

@Service(Service.Level.PROJECT)
internal class ShaderBuildSettings(private val project: Project) {
    private val settings = ProjectSettings.getInstance(project)

    var options: BuildOptions
        get() = settings.state.shaderBuilds
        set(value) {
            require(value.valid())
            val previous = settings.state
            if (previous.shaderBuilds == value) return
            val analysis = settings.sourceAnalysisSettings()
            settings.setState(previous.copy(shaderBuilds = value))
            if (analysis !== settings.sourceAnalysisSettings()) ServerSettings.notifySettingsChanged(project)
            DaemonCodeAnalyzer.getInstance(project).restart("Slang build configuration changed")
        }
}

/** Explicit builds use the chosen variant, never a merge of two different variants. */
internal fun analysisSettings(project: Project, variant: ShaderVariant): SourceAnalysisSettings =
    ProjectSettings.getInstance(project).sourceAnalysisSettings(variant)
