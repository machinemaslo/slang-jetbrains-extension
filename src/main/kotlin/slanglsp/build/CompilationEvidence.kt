package slanglsp.build

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.build.engine.CheckTool
import slanglsp.build.engine.CompilerSdk
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.settings.project.SourceAnalysisSettings

/**
 * A view of one committed compiler result. The interface is decoded from the emitted
 * artifact; it establishes neither independent validation nor runtime use. Keep the
 * compiler's input map by reference and never assemble a layout from different builds.
 */
internal class CompilationEvidence(
    private val entry: CompilerEntry,
    private val settings: SourceAnalysisSettings,
    private val compiler: CompilerSdk,
    private val inputs: Map<VirtualFile, String>,
    val artifact: PipelineArtifact,
    private val downstream: DownstreamCompiler? = null,
    private val checkTools: Map<String, CheckTool> = emptyMap(),
    private val conditionalInputs: Boolean = false,
) {
    /** Target macros can change a declaration without changing its resource or member names. */
    fun sameDeclarationContext(other: CompilationEvidence): Boolean =
        !conditionalInputs && !other.conditionalInputs && entry.source == other.entry.source &&
            entry.name == other.entry.name && entry.stage == other.entry.stage && compiler == other.compiler &&
            settings == other.settings && entry.variant.optimization == other.entry.variant.optimization &&
            entry.variant.debugInfo == other.entry.variant.debugInfo &&
            entry.variant.emitSpirvDirectly == other.entry.variant.emitSpirvDirectly && inputs == other.inputs

    fun compatibleWith(other: CompilationEvidence): Boolean =
        entry.variant == other.entry.variant && settings == other.settings &&
            compiler == other.compiler && downstream == other.downstream && checkTools == other.checkTools &&
            consistentInputs(other.inputs)

    // Translation units need not include the same headers, but shared inputs must agree.
    private fun consistentInputs(other: Map<VirtualFile, String>): Boolean {
        val smaller = if (inputs.size <= other.size) inputs else other
        val larger = if (smaller === inputs) other else inputs
        for ((file, digest) in smaller) {
            ProgressManager.checkCanceled()
            val peer = larger[file] ?: continue
            if (peer != digest) return false
        }
        return true
    }
}
