package slanglsp.gpu.runtime

import slanglsp.gpu.model.Address
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal val ShaderModule.entryName get() = sourceEntry.ifBlank { entry }

internal fun ShaderModule.address(access: ResourceAccess): Address? {
    if (access.slot !in 0..Int.MAX_VALUE.toLong()) return null
    val slot = access.slot.toInt()
    if (access.evidence == "ColorTarget") return Address.Color(slot, 0)
    if (access.space !in 0..Int.MAX_VALUE.toLong()) return null
    val space = access.space.toInt()
    val element = access.element.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    if (encoding != "DXIL" && encoding != "DXBC") return Address.Vulkan(space, slot, element)
    val kind = binding(access)?.registerClass() ?: return null
    return Address.Register(kind, space, slot, element)
}

private fun Binding.registerClass(): Char? =
    when (kind) {
        "read" -> 't'
        "storage" -> 'u'
        "constant" -> 'b'
        "sampler" -> 's'
        else -> null
    }

internal fun ShaderModule.declaredAddress(binding: Binding): Address? {
    if (binding.space !in 0..Int.MAX_VALUE.toLong() || binding.slot !in 0..Int.MAX_VALUE.toLong()) return null
    val space = binding.space.toInt()
    val slot = binding.slot.toInt()
    if (encoding != "DXIL" && encoding != "DXBC") return Address.Vulkan(space, slot, 0)
    return Address.Register(binding.registerClass() ?: return null, space, slot, 0)
}

internal fun ShaderModule.colorOutput(access: ResourceAccess) =
    outputs.singleOrNull { it.system == "ColorOutput" && it.slot == access.slot }

/** Register classes are independent. Graph group/port numbers describe presentation, not shader registers. */
internal fun ShaderModule.binding(access: ResourceAccess): Binding? {
    if (access.slot < 0 || access.space < 0 || access.element < 0) return null
    val kind = when {
        access.evidence.endsWith("_Constants") -> "constant"
        access.evidence.endsWith("_RWResource") -> "storage"
        access.evidence.endsWith("_Resource") -> "read"
        access.evidence == "Unbound" && access.store == "MODIFY" -> "storage"
        access.evidence == "Unbound" && access.store == "READ" -> "read"
        else -> return null
    }
    val binding = bindings.singleOrNull { it.kind == kind && it.slot == access.slot && it.space == access.space }
        ?: return null
    // Unknown array bounds may supply a label, but cannot prove a particular element was read.
    return binding.takeIf { it.count <= 0 || access.element < it.count }
}

/** Verified links require stage-specific usage, in addition to an unambiguous reflected binding. */
internal fun ShaderModule.supports(access: ResourceAccess): Boolean {
    if (access.mode == AccessMode.WRITE) {
        return stage == "Pixel" && access.evidence == "ColorTarget" && colorOutput(access) != null
    }
    val prefix = when (stage) {
        "Pixel" -> "PS"
        "Compute" -> "CS"
        "Vertex" -> "VS"
        "Hull" -> "HS"
        "Domain" -> "DS"
        "Geometry" -> "GS"
        "Mesh" -> "MS"
        "Task" -> "TS"
        else -> return false
    }
    return access.evidence == "${prefix}_Resource" && (binding(access)?.count ?: 0) > 0
}
