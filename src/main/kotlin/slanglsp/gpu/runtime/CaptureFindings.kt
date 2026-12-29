package slanglsp.gpu.runtime

import slanglsp.gpu.model.CaptureReference
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal enum class FindingKind { ATTACHMENT, DESCRIPTOR, UNBOUND, OVERWRITE, UNCONSUMED, LAYOUT }

internal data class Finding(val kind: FindingKind, val reference: CaptureReference, val nextWrite: CapturedSite? = null) {
    val capture get() = reference.capture
    val event get() = reference.access.event
    val resource get() = reference.access.resource
}

internal fun Binding.invalidOffset() = offsets.entries.firstOrNull { stride > 0 && it.value !in 0 until stride }

internal fun Binding.layoutConflict(access: ResourceAccess): Boolean {
    if (stride <= 0) return false
    if (invalidOffset() != null) return true
    // For constant descriptors the reflected stride is a single block's byte size, possibly padded in the view.
    if (kind == "constant") return access.region.size in 1 until stride
    return access.stride > 0 && access.stride != stride
}

/** Only compare known component classes. Normalized attachments accept floating-point output. */
private fun numeric(type: String) = when (type) {
    "SInt", "SShort", "SByte" -> "signed"
    "UInt", "UShort", "UByte" -> "unsigned"
    "Float", "Half", "UNorm", "SNorm", "UNormSRGB" -> "float"
    else -> null
}

internal fun mismatch(
    shader: ShaderModule,
    access: ResourceAccess,
    resource: GpuResource?,
    binding: Binding?,
): FindingKind? {
    if (access.evidence == "Unbound") return FindingKind.UNBOUND
    if (resource == null) return null
    if (access.mode == AccessMode.WRITE && access.evidence == "ColorTarget") {
        val output = shader.colorOutput(access)
        val actual = numeric(access.component) ?: return null
        val expected = numeric(output?.type.orEmpty()) ?: return null
        return if (actual != expected) FindingKind.ATTACHMENT else null
    }
    if (binding == null) return null
    if (binding.resourceKind.isNotBlank() && resource.kind in setOf("Texture", "Buffer") &&
        binding.resourceKind != resource.kind
    ) return FindingKind.DESCRIPTOR
    if (resource.kind == "Buffer" && binding.layoutConflict(access)) return FindingKind.LAYOUT
    return null
}

internal data class OutputObservation(
    val event: Long, val access: ResourceAccess, val nextWrite: Long? = null, val ordinal: Int = -1, val nextOrdinal: Int = -1,
) {
    val kind get() = if (nextWrite == null) FindingKind.UNCONSUMED else FindingKind.OVERWRITE
}

/** Track the recorded interval independently of whether a shader has a project source mapping. */
internal class PendingOutputs {
    private val pending = hashMapOf<String, OutputObservation>()
    private val overwritten = mutableListOf<OutputObservation>()

    fun visit(event: Long, access: ResourceAccess, eligible: Boolean, ordinal: Int = -1) {
        if (access.mode == AccessMode.BARRIER) return
        val previous = pending.remove(access.resource)
        if (!eligible || access.mode != AccessMode.WRITE || access.evidence != "ColorTarget") return
        if (access.partial && !access.directColor) return
        if (access.region.mips <= 0 || access.region.layers <= 0) return
        if (!access.partial && previous != null && previous.event != event && previous.access.region == access.region) {
            overwritten.add(previous.copy(nextWrite = event, nextOrdinal = ordinal))
        }
        pending[access.resource] = OutputObservation(event, access, ordinal = ordinal)
    }

    fun finish() = overwritten + pending.values
}
