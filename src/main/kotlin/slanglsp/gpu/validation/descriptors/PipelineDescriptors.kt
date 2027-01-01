package slanglsp.gpu.validation.descriptors

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.address
import slanglsp.gpu.runtime.declaredAddress
import slanglsp.gpu.runtime.shaderStages
import slanglsp.gpu.runtime.supports
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal data class DescriptorConflict(
    val pipeline: String,
    val event: Long,
    val address: Address.Vulkan,
    val texture: Endpoint,
    val buffer: Endpoint,
)

internal fun Binding.descriptorType(): String? = when {
    kind == "constant" -> "VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER"
    kind == "sampler" -> "VK_DESCRIPTOR_TYPE_SAMPLER"
    resourceKind == "Buffer" -> "VK_DESCRIPTOR_TYPE_STORAGE_BUFFER"
    resourceKind == "Texture" && kind == "read" -> "VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE"
    resourceKind == "Texture" && kind == "storage" -> "VK_DESCRIPTOR_TYPE_STORAGE_IMAGE"
    else -> null
}

// Vulkan has a single binding namespace. reflectedBinding alone only rejects duplicates of the same kind.
internal fun ShaderModule.uniqueDescriptors(includeArrays: Boolean = false): Map<Address.Vulkan, Binding?> {
    val result = hashMapOf<Address.Vulkan, Binding?>()
    for (item in bindings) {
        ProgressManager.checkCanceled()
        val address = declaredAddress(item) as? Address.Vulkan ?: continue
        result[address] = item.takeIf { address !in result && (it.count == 1L || includeArrays && it.count > 1) }
    }
    return result
}

/** Capture-only witnesses survive source remapping. Never combine accesses from different draws. */
internal class PipelineDescriptors {
    private data class Key(val pipeline: String, val address: Address.Vulkan, val texture: String, val buffer: String)
    private class Witness(val event: Long, val texture: ResourceAccess, val buffer: ResourceAccess)
    private val witnesses = linkedMapOf<Key, Witness>()
    private val peers = mutableMapOf<String, MutableSet<String>>()
    fun peers(id: String): Set<String> = peers[id].orEmpty()

    inner class Builder(private val frame: FrameAnalysis) {
        private val descriptors = hashMapOf<String, Map<Address.Vulkan, Binding?>>()

        fun record(event: FrameEvent) {
            if (event.pipeline.isBlank() || event.pipeline == "0" || event.pipeline == "ResourceId::0" ||
                event.incomplete || event.shaders.size !in 2..7 || event.accesses.size < 2 ||
                "Drawcall" !in event.flags && "MeshDispatch" !in event.flags
            ) return
            val stages = event.shaders.map { frame.shaders[it]?.stage }
            if (stages.any { it !in shaderStages || it == "Compute" } || stages.toSet().size != stages.size) return
            // Per-draw maps keep a single unusually large draw from inflating every subsequent scan.
            val textures = hashMapOf<Address.Vulkan, ResourceAccess>()
            val buffers = hashMapOf<Address.Vulkan, ResourceAccess>()
            val uncertain = hashSetOf<Address.Vulkan>()
            for (access in event.accesses) {
                ProgressManager.checkCanceled()
                if (access.shader !in event.shaders || access.space < 0 || access.slot < 0) continue
                val shader = frame.shaders.getValue(access.shader)
                val address = shader.address(access) as? Address.Vulkan ?: continue
                if (shader.encoding != "SPIRV" || access.mode != AccessMode.READ || !shader.supports(access) ||
                    access.resource.isBlank() || access.resource == "unbound"
                ) {
                    uncertain.add(address)
                    continue
                }
                val binding = descriptors.getOrPut(access.shader) { shader.uniqueDescriptors() }[address]
                val targets = when (binding?.resourceKind) {
                    "Texture" -> textures.takeUnless { binding.resourceType == "Buffer" }
                    "Buffer" -> buffers
                    else -> null
                }
                if (targets == null || targets.put(address, access) != null) uncertain.add(address)
            }
            for ((address, texture) in textures) {
                val buffer = buffers[address] ?: continue
                if (address in uncertain || texture.resource != buffer.resource || texture.store != buffer.store ||
                    texture.view != buffer.view
                ) continue
                val key = Key(event.pipeline, address, texture.shader, buffer.shader)
                if (witnesses.putIfAbsent(key, Witness(event.id, texture, buffer)) != null) continue
                peers.getOrPut(texture.shader) { hashSetOf() }.add(buffer.shader)
                peers.getOrPut(buffer.shader) { hashSetOf() }.add(texture.shader)
            }
        }
    }

    fun project(fragment: RuntimeFragment): Map<String, Map<Int, DescriptorConflict>> {
        val result = hashMapOf<String, MutableMap<Int, DescriptorConflict>>()
        fun current(access: ResourceAccess): Endpoint? {
            val endpoint = fragment.declarations[access] ?: return null
            val match = fragment.versions.verifiedMatch(access.shader) ?: return null
            if (match.source != endpoint.path || match.revisions[endpoint.path] != endpoint.fact.digest) return null
            return endpoint
        }
        for ((key, witness) in witnesses) {
            ProgressManager.checkCanceled()
            val texture = current(witness.texture) ?: continue
            val buffer = current(witness.buffer) ?: continue
            if (texture.path == buffer.path && texture.fact.offset == buffer.fact.offset) continue
            val conflict = DescriptorConflict(key.pipeline, witness.event, key.address, texture, buffer)
            for ((path, fact) in listOf(texture, buffer)) {
                result.getOrPut(path) { linkedMapOf() }.putIfAbsent(fact.offset, conflict)
            }
        }
        return result
    }
}
