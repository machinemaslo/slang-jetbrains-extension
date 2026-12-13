package slanglsp.renderdoc

internal const val ANALYSIS_VERSION = 2

internal data class FrameAnalysis(
    val version: Int = ANALYSIS_VERSION,
    val renderDoc: String = "",
    val shaders: Map<String, ShaderModule> = emptyMap(),
    val resources: List<GpuResource> = emptyList(),
    val events: List<FrameEvent> = emptyList(),
    val timings: Map<String, Long> = emptyMap(),
)

internal data class ShaderModule(
    val binary: String = "",
    val encoding: String = "",
    val stage: String = "",
    val entry: String = "",
    val sourceEntry: String = "",
    val sourceIndex: Int = -1,
    val line: Int = -1,
    val sources: List<DebugSource> = emptyList(),
    val compiler: String = "",
    val options: List<String> = emptyList(),
    val inputs: List<Signature> = emptyList(),
    val outputs: List<Signature> = emptyList(),
    val bindings: List<Binding> = emptyList(),
)

internal data class DebugSource(val path: String, val digest: String, val text: String = "")

internal data class Signature(
    val name: String = "",
    val semantic: String = "",
    val index: Long = 0,
    val slot: Long = -1,
    val system: String = "",
    val components: Int = 0,
    val type: String = "",
)

internal data class Binding(
    val kind: String = "",
    val name: String = "",
    val space: Long = -1,
    val slot: Long = -1,
    val count: Long = 1,
    val record: String = "",
    val stride: Long = 0,
    val offsets: Map<String, Long> = emptyMap(),
    val resourceKind: String = "",
)

internal data class GpuResource(
    val id: String = "",
    val kind: String = "",
    val name: String = "",
    val parents: List<String> = emptyList(),
    val allocations: List<String> = emptyList(),
    val width: Long = 0,
    val height: Long = 0,
    val depth: Long = 0,
    val layers: Long = 0,
    val mips: Long = 0,
    val format: String = "",
    val size: Long = 0,
)

internal data class FrameEvent(
    val id: Long = 0,
    val flags: List<String> = emptyList(),
    val accesses: List<ResourceAccess> = emptyList(),
    val shaders: List<String> = emptyList(),
    val pipeline: String = "",
    val renderPass: String = "",
    val dynamic: Boolean = false,
    val subpass: Int = 0,
)

internal enum class AccessMode { READ, WRITE, MODIFY, BARRIER, INVALIDATE, SOURCE, DESTINATION, OTHER }

internal data class ResourceAccess(
    val resource: String = "",
    val mode: AccessMode = AccessMode.OTHER,
    val evidence: String = "",
    val view: String = "",
    val region: Region = Region(),
    val shader: String = "",
    val slot: Long = -1,
    val space: Long = -1,
    val store: String = "",
    val element: Long = 0,
    val partial: Boolean = false,
    val stride: Long = 0,
    val component: String = "",
)

/** Zero counts stand for an unknown extent, never evidence of a disjoint range. */
internal data class Region(
    val mip: Long = 0,
    val mips: Long = 0,
    val layer: Long = 0,
    val layers: Long = 0,
    val offset: Long = 0,
    val size: Long = 0,
)
