package slanglsp.renderdoc

internal enum class ReplaySupport { SUPPORTED, SUGGEST_REMOTE, UNSUPPORTED }

internal data class CaptureHeader(val api: String, val recordedMachine: String, val support: ReplaySupport)

internal data class CaptureMetadata(
    val header: CaptureHeader,
    val sha256: String,
    val application: String?,
    val recordedGpu: String?,
    val recordedDriver: String?,
    val replayDriver: String?,
    val degraded: Boolean,
    val frameNumber: Long?,
    val captureTime: Long?,
    val drawCount: Long,
    val dispatchCount: Long,
    val shaderStages: Set<String>,
    val hasDebugSources: Boolean,
    val analysis: FrameAnalysis = FrameAnalysis(),
)
