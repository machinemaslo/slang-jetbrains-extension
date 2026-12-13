package slanglsp.gpu

import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal enum class FindingKind { ATTACHMENT, DESCRIPTOR, UNBOUND, OVERWRITE, UNCONSUMED, LAYOUT }

internal data class Finding(val kind: FindingKind, val capture: String, val event: Long, val resource: String)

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
    if (access.mode == AccessMode.WRITE) {
        val output = shader.outputs.singleOrNull { it.system == "ColorOutput" && it.slot == access.slot }
        val actual = numeric(access.component) ?: return null
        val expected = numeric(output?.type.orEmpty()) ?: return null
        return if (actual != expected) FindingKind.ATTACHMENT else null
    }
    if (binding == null) return null
    if (binding.resourceKind.isNotBlank() && resource.kind in setOf("Texture", "Buffer") &&
        binding.resourceKind != resource.kind
    ) return FindingKind.DESCRIPTOR
    if (resource.kind == "Buffer" && binding.stride > 0 &&
        (access.stride > 0 && binding.stride != access.stride ||
            binding.offsets.values.any { it !in 0 until binding.stride })
    ) return FindingKind.LAYOUT
    return null
}

/** These observations describe the recorded interval only. Unknown uses terminate the candidate. */
internal class PendingOutputs {
    private data class Write(val event: Long, val access: ResourceAccess, val source: Endpoint)
    private val pending = hashMapOf<String, Write>()

    fun visit(event: Long, access: ResourceAccess, source: Endpoint?, report: (Endpoint, Long, FindingKind) -> Unit) {
        if (access.mode == AccessMode.BARRIER) return
        val previous = pending.remove(access.resource)
        if (access.mode != AccessMode.WRITE || access.partial || access.evidence != "ColorTarget") return
        if (previous != null && previous.event != event && previous.access.region == access.region) {
            report(previous.source, previous.event, FindingKind.OVERWRITE)
        }
        if (source != null && access.region.mips > 0 && access.region.layers > 0) {
            pending[access.resource] = Write(event, access, source)
        }
    }

    fun finish(report: (Endpoint, Long, String) -> Unit) {
        for ((resource, write) in pending) report(write.source, write.event, resource)
    }
}
