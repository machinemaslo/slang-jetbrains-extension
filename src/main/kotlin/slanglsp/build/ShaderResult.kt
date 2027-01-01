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

internal data class ShaderResult(
    val success: Boolean,
    val diagnostics: List<ShaderDiagnostic>,
    val output: Path? = null,
    val log: String = "",
    val inputs: Set<VirtualFile> = emptySet(),
    val completeInputs: Boolean = false,
    val unavailable: Boolean = false,
    val shaderInterface: PipelineArtifact? = null,
    val downstream: DownstreamCompiler? = null,
    val checkSummary: String = "",
    val checkSkipped: Boolean = false,
    val retryCheck: Boolean = false,
)
