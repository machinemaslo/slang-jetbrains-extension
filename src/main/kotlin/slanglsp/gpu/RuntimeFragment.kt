package slanglsp.gpu

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal data class RuntimeDetail(
    val capture: String,
    val digest: String,
    val resource: GpuResource,
    val write: Long,
    val read: Long,
    val copies: List<Long>,
    val generation: Int,
)

internal data class BufferObservation(
    val capture: String,
    val consumer: String,
    val offsets: Map<String, Long>,
    val stride: Long,
    val offset: Long,
    val bytes: Long,
) {
    val count: Long? get() = if (stride > 0 && bytes > 0 && bytes % stride == 0L) bytes / stride else null
}

internal data class RuntimeFile(
    val file: VirtualFile,
    val links: Map<Int, Set<Link>>,
    val used: Set<Int>,
    val buffers: Map<Int, Set<BufferObservation>>,
    val findings: Map<Int, Set<Finding>>,
)

internal data class RuntimeFragment(
    val digest: String,
    val refresh: Long,
    val versions: ResourceVersions,
    val dependencies: Set<String>,
    val events: Map<String, List<FrameEvent>>,
    val files: Map<String, RuntimeFile>,
    val entryOffsets: Map<String, Int>,
    val declarations: Map<ResourceAccess, Endpoint>,
) {
    val byEvent = versions.capture.analysis.events.associateBy { it.id }
    val byResource = versions.capture.analysis.resources.associateBy { it.id }
    val producers = versions.connections.groupBy { it.consumer.event }
    val consumers = versions.connections.groupBy { it.version.writer?.event }
    val matchedCount = versions.matches.values.count { it.current && it.source != null }
    val verifiedCount = versions.connections.count { it.current && it.confidence == Confidence.VERIFIED }
}

/** Source offsets are resolved once per workspace snapshot, never by a highlighting pass. */
internal class RuntimeSource(val file: VirtualFile, val source: ShaderSource) {
    private val tokens get() = source.code
    private val facts get() = source.interfaceFacts
    private fun word(i: Int) = tokens.getOrNull(i)?.text

    fun entry(shader: ShaderModule): Int? {
        val name = shader.sourceEntry.ifBlank { shader.entry }
        val i = tokens.indices.singleOrNull { word(it) == name && word(it + 1) == "(" } ?: return null
        return tokens[i].start
    }

    fun endpoint(shader: ShaderModule, access: ResourceAccess, output: Boolean): Endpoint? {
        val entry = shader.sourceEntry.ifBlank { shader.entry }
        val kind = if (output) Kind.OUTPUT else Kind.INPUT
        val fact = facts.singleOrNull {
            it.kind == kind && it.owner == entry && it.slot.toLong() == access.slot && it.set.toLong() == access.space
        }
        if (fact != null) return Endpoint(file.path, fact)
        val binding = shader.binding(access) ?: return null
        val id = tokens.indices.singleOrNull { i ->
            word(i) == binding.name && word(i + 1) == ";" && (word(i - 1) == ">" ||
                word(i - 1)?.let { it.contains("Buffer") || it.contains("Texture") } == true)
        } ?: return null
        return Endpoint(file.path, Fact(
            kind, binding.name, binding.slot.toInt(), binding.space.toInt(), entry, tokens[id].start, source.digest,
        ))
    }

    fun elementType(binding: Binding): String? {
        val declaration = tokens.indices.singleOrNull { i ->
            word(i) == binding.name && word(i - 1) == ">" && word(i - 3) == "<" &&
                word(i - 4) in setOf("StructuredBuffer", "RWStructuredBuffer")
        } ?: return null
        return word(declaration - 2)
    }

    fun record(binding: Binding, name: String): Pair<Int, Set<Int>>? {
        if (name.isBlank() || binding.offsets.isEmpty()) return null
        val i = tokens.indices.singleOrNull { word(it - 1) == "struct" && word(it) == name && word(it + 1) == "{" }
            ?: return null
        val members = mutableMapOf<String, Int>()
        for (index in i + 2 until tokens.size) {
            when (word(index)) {
                "}" -> break
                "{" -> return null
            }
            val member = tokens[index]
            if (member.text in binding.offsets && word(index + 1) in setOf(";", "[", ":")) {
                if (members.put(member.text, member.start) != null) return null
            }
        }
        if (members.keys != binding.offsets.keys) return null
        return tokens[i].start to members.values.toSet()
    }
}

private fun ShaderModule.binding(access: ResourceAccess): Binding? {
    val kind = if (access.mode == AccessMode.MODIFY || access.store == "MODIFY") "storage" else "read"
    return bindings.singleOrNull { it.kind == kind && it.slot == access.slot && it.space == access.space }
}

private class Rows(val source: RuntimeSource) {
    val links = hashMapOf<Int, MutableSet<Link>>()
    val used = hashSetOf<Int>()
    val buffers = hashMapOf<Int, MutableSet<BufferObservation>>()
    val findings = hashMapOf<Int, MutableSet<Finding>>()

    fun add(from: Endpoint, to: Endpoint, detail: RuntimeDetail, verified: Boolean) {
        val link = Link(from.fact, to, detail.resource.id, verified, detail)
        links.getOrPut(from.fact.offset) { linkedSetOf() }.add(link)
        if (verified) used.add(from.fact.offset)
    }
}

internal fun runtimeFragment(
    path: String,
    refresh: Long,
    metadata: CaptureMetadata,
    graph: ResourceVersions,
    sources: Map<String, RuntimeSource>,
): RuntimeFragment {
    val frame = metadata.analysis
    val inventory = frame.resources.associateBy { it.id }
    val shared = frame.resources.flatMap { it.allocations }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val rows = hashMapOf<String, Rows>()
    val dependencies = graph.matches.values.flatMapTo(hashSetOf()) { it.revisions.keys + listOfNotNull(it.binary) }
    val events = hashMapOf<String, MutableList<FrameEvent>>()
    val entries = hashSetOf<String>()
    val entryOffsets = hashMapOf<String, Int>()
    val declarations = hashMapOf<ResourceAccess, Endpoint>()
    val layouts = hashMapOf<Pair<String, Binding>, Pair<String, Pair<Int, Set<Int>>>?>()
    fun row(file: String): Rows = rows.getOrPut(file) { Rows(sources.getValue(file)) }
    val pending = PendingOutputs()
    fun report(endpoint: Endpoint, event: Long, kind: FindingKind, resource: String) {
        row(endpoint.path).findings.getOrPut(endpoint.fact.offset) { linkedSetOf() }
            .add(Finding(kind, path, event, resource))
    }
    val endpoints = hashMapOf<Pair<ResourceAccess, Boolean>, Endpoint?>()
    fun endpoint(access: ResourceAccess, output: Boolean): Endpoint? {
        val match = graph.matches[access.shader]?.takeIf { it.current } ?: return null
        val file = match.source ?: return null
        val shader = frame.shaders[access.shader] ?: return null
        return endpoints.getOrPut(access to output) { sources[file]?.endpoint(shader, access, output) }
    }
    for (edge in graph.connections) {
        ProgressManager.checkCanceled()
        if (!edge.current || edge.confidence == Confidence.UNKNOWN) continue
        val writer = edge.version.writer ?: continue
        val output = endpoint(writer.access, true) ?: continue
        val input = endpoint(edge.consumer.access, false) ?: continue
        val resource = inventory[edge.version.resource] ?: continue
        val detail = RuntimeDetail(
            path, metadata.sha256, resource, writer.event, edge.consumer.event,
            edge.version.copies, edge.version.generation,
        )
        val verified = edge.confidence == Confidence.VERIFIED
        row(output.path).add(output, input, detail, verified)
        row(input.path).add(input, output, detail, verified)
    }
    for (event in frame.events) {
        ProgressManager.checkCanceled()
        for (id in event.accesses.mapTo(hashSetOf()) { it.resource }) {
            events.getOrPut(id) { mutableListOf() }.add(event)
        }
        if (metadata.degraded) continue
        for (key in event.shaders) {
            if (!entries.add(key)) continue
            val match = graph.matches[key] ?: continue
            if (!match.current || match.confidence != Confidence.VERIFIED) continue
            val source = sources[match.source] ?: continue
            val shader = frame.shaders[key] ?: continue
            source.entry(shader)?.let {
                entryOffsets[key] = it
                row(source.file.path).used.add(it)
            }
        }
        for (access in event.accesses) {
            val identity = graph.matches[access.shader]
            val exact = identity?.current == true && identity.confidence == Confidence.VERIFIED
            val output = access.mode == AccessMode.WRITE
            val site = if (exact) endpoint(access, output) else null
            val resource = inventory[access.resource]
            val candidate = site?.takeIf {
                output && resource?.kind == "Texture" && resource.allocations.none { it in shared }
            }
            pending.visit(event.id, access, candidate) { previous, id, kind ->
                report(previous, id, kind, access.resource)
            }
            if (site != null) {
                declarations[access] = site
                row(site.path)
                val module = frame.shaders.getValue(access.shader)
                mismatch(module, access, resource, module.binding(access))?.let {
                    report(site, event.id, it, access.resource)
                }
            }
            val match = graph.matches[access.shader] ?: continue
            if (!match.current || match.confidence != Confidence.VERIFIED) continue
            if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY) continue
            if (!access.evidence.endsWith("_Resource") && !access.evidence.endsWith("_RWResource")) continue
            val shader = frame.shaders[access.shader] ?: continue
            val binding = shader.binding(access) ?: continue
            val input = endpoint(access, false) ?: continue
            row(input.path).used.add(input.fact.offset)
            if (inventory[access.resource]?.kind != "Buffer" || binding.offsets.isEmpty()) continue
            if (access.region.size <= 0) continue
            val stride = binding.stride.takeIf { it > 0 } ?: access.stride
            if (stride <= 0 || access.stride > 0 && access.stride != stride ||
                binding.offsets.values.any { it !in 0 until stride }
            ) continue
            val record = layouts.getOrPut(access.shader to binding) {
                val type = sources[input.path]?.elementType(binding)
                    ?: binding.record.substringAfterLast("::").removePrefix("struct ")
                match.revisions.keys.mapNotNull { file ->
                    sources[file]?.record(binding, type)?.let { file to it }
                }.singleOrNull()
            } ?: continue
            val (offset, fields) = record.second
            val target = row(record.first)
            target.used.add(offset)
            target.used.addAll(fields)
            val observation = BufferObservation(
                path, "${shader.entry}:${binding.name}", binding.offsets, stride,
                access.region.offset, access.region.size,
            )
            target.buffers.getOrPut(offset) { linkedSetOf() }.add(observation)
            row(input.path).buffers.getOrPut(input.fact.offset) { linkedSetOf() }.add(observation)
        }
    }
    pending.finish { source, event, resource -> report(source, event, FindingKind.UNCONSUMED, resource) }
    return RuntimeFragment(metadata.sha256, refresh, graph, dependencies, events, rows.mapValues { (_, r) ->
        RuntimeFile(r.source.file, r.links, r.used, r.buffers, r.findings)
    }, entryOffsets, declarations)
}
