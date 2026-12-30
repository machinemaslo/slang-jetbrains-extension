package slanglsp.build

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.ProjectTrust
import slanglsp.build.targets.shaderOutput
import slanglsp.gpu.runtime.CompilationDatabase
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.previewable
import slanglsp.language.isAsciiIdentifier

/** Import only fields modeled by the settings editor. Never reuse a recorded executable or output. */
internal fun recordedVariant(name: String, options: List<String>, roots: List<String>): ShaderVariant? {
    if (options.size !in 4..128 || options[0] != "-entry" || !options[1].isAsciiIdentifier() ||
        options[2] != "-target"
    ) return null
    val output = shaderOutput(options[3]) ?: return null
    val hasProfile = options.getOrNull(4) == "-profile"
    val profile = if (hasProfile) options.getOrNull(5)?.takeIf(String::isNotEmpty) ?: return null else ""
    val defines = mutableListOf<String>()
    val variant = ShaderVariant(
        name, output.id, profile, optimization = "", includePaths = roots.toList(),
        recordedFrom = name, inheritProjectSettings = false,
    )
    for (flag in options.drop(if (hasProfile) 6 else 4)) {
        when {
            flag.isEmpty() -> return null
            flag.startsWith("-D") -> defines.add(flag.drop(2))
            flag in optimizationLevels && variant.optimization.isEmpty() -> variant.optimization = flag
            flag in debugLevels && variant.debugInfo.isEmpty() -> variant.debugInfo = flag
            flag == "-emit-spirv-directly" -> variant.emitSpirvDirectly = true
            variant.matrixLayout == MatrixLayout.DEFAULT ->
                variant.matrixLayout = MatrixLayout.entries.find { it.flag == flag } ?: return null
            else -> return null
        }
    }
    variant.defines = defines
    return variant.takeIf(ShaderVariant::isValid)
}

internal class ImportShaderVariant : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.let(ProjectTrust::isTrusted) == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.service<RecordedVariants>()?.choose()
    }
}

@Service(Service.Level.PROJECT)
internal class RecordedVariants(private val project: Project, private val scope: CoroutineScope) {
    private class Choice(val variant: ShaderVariant) {
        override fun toString(): String = listOf(
            variant.recordedFrom, variant.target, variant.profile, variant.matrixLayout.flag,
            variant.codeGenerationFlags().joinToString(" "), variant.defines.joinToString(), variant.includePaths.joinToString(),
        ).filter(String::isNotEmpty).joinToString(" · ")
    }

    fun choose() {
        scope.launch {
            if (!ProjectTrust.isTrusted(project)) return@launch
            val commands = project.service<CompilationDatabase>().importCandidates()
            val captures = project.getServiceIfCreated(RuntimeIndex::class.java)?.snapshot?.fragments.orEmpty()
            val variants = buildSet {
                for ((source, _, entry, stage, options, includes) in commands) {
                    val name = "${source.substringAfterLast('/')} · $entry"
                    val origin = listOfNotNull(source, entry, stage).joinToString(" · ")
                    recordedVariant(origin, options, includes)?.copy(name = name)?.takeIf(ShaderVariant::isValid)?.let(::add)
                }
                for (fragment in captures.values) {
                    for (match in fragment.versions.matches.values) {
                        val build = match.build?.takeIf { it.previewable } ?: continue
                        val name = "RenderDoc · ${build.source.substringAfterLast('/')} · ${build.entry}"
                        val origin = "RenderDoc · ${build.source} · ${build.entry} · ${build.stage}"
                        recordedVariant(origin, build.options, build.includeRoots)?.copy(name = name)
                            ?.takeIf(ShaderVariant::isValid)?.let(::add)
                    }
                }
            }
            withContext(Dispatchers.EDT) {
                ensureActive()
                if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@withContext
                val title = message("action.Slang.ImportShaderVariant.text")
                if (variants.isEmpty()) {
                    Messages.showInfoMessage(project, message("build.import.empty"), title)
                    return@withContext
                }
                JBPopupFactory.getInstance().createPopupChooserBuilder(variants.map(::Choice))
                    .setTitle(title)
                    .setItemChosenCallback { save(it.variant) }
                    .createPopup().showCenteredInCurrentWindow(project)
            }
        }
    }

    private fun save(variant: ShaderVariant) {
        if (project.isDisposed || !ProjectTrust.isTrusted(project)) return
        val settings = project.service<ShaderBuildSettings>()
        val options = settings.options
        val existing = options.variants.mapTo(hashSetOf()) { it.name.lowercase() }
        var name = variant.name
        var index = 2
        while (name.lowercase() in existing) name = "${variant.name} (${index++})"
        settings.options = options.copy(variants = options.variants + variant.copy(name = name))
        Messages.showInfoMessage(project, message("build.import.added", name), message("action.Slang.ImportShaderVariant.text"))
    }
}
