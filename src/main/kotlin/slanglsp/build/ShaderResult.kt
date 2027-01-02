package slanglsp.build

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import slanglsp.gpu.validation.PipelineArtifact

/** One-based UTF-16 positions, with an exclusive end when supplied by the compiler. */
internal data class ShaderDiagnostic(
    val file: VirtualFile?,
    val line: Int,
    val column: Int,
    val message: String,
    val error: Boolean,
    val endLine: Int? = null,
    val endColumn: Int? = null,
    val severity: HighlightSeverity = if (error) HighlightSeverity.ERROR else HighlightSeverity.WARNING,
    val code: String? = null,
    val notes: List<ShaderDiagnostic> = emptyList(),
)

/** The strongest completed check, or the reason validation could not pass. */
internal enum class ValidationOutcome {
    FRONTEND, COMPILED, VERIFIED, SOURCE_ERROR, ARTIFACT_REJECTED, UNAVAILABLE,
}

internal data class ShaderResult(
    val outcome: ValidationOutcome,
    val diagnostics: List<ShaderDiagnostic>,
    val output: Path? = null,
    val log: String = "",
    val inputs: Set<VirtualFile> = emptySet(),
    val completeInputs: Boolean = false,
    val shaderInterface: PipelineArtifact? = null,
    val downstream: DownstreamCompiler? = null,
    val checkSummary: String = "",
    val retryCheck: Boolean = false,
    val evidenceId: Long = 0,
    val outputDigest: String? = null,
    val lookupMisses: Set<Path> = emptySet(),
) {
    val success: Boolean get() = when (outcome) {
        ValidationOutcome.FRONTEND, ValidationOutcome.COMPILED, ValidationOutcome.VERIFIED -> true
        else -> false
    }
    val unavailable: Boolean get() = outcome == ValidationOutcome.UNAVAILABLE
    val checkSkipped: Boolean get() = outcome == ValidationOutcome.COMPILED || frontendOnly
    val frontendOnly: Boolean get() = outcome == ValidationOutcome.FRONTEND
}

internal fun ShaderDiagnostic.estimatedBytes(): Long =
    256L + 2L * (message.length + code.orEmpty().length) + notes.sumOf { it.estimatedBytes() }
