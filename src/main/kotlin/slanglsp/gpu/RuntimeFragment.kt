package slanglsp.gpu

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.PushBlock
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
    val imports: Map<Int, String> = emptyMap(),
)

internal data class BufferSource(
    val path: String,
    val offset: Int,
    val type: String,
    val fields: Map<String, Int>,
)

internal data class SourceLocation(val path: String, val offset: Int)

internal data class RuntimeFragment(
    val digest: String,
    val refresh: Long,
    val versions: ResourceVersions,
    val dependencies: Set<String>,
    val events: Map<String, List<FrameEvent>>,
    val files: Map<String, RuntimeFile>,
    val entries: Map<String, SourceLocation>,
    val declarations: Map<ResourceAccess, Endpoint>,
    val bufferSources: Map<ResourceAccess, BufferSource> = emptyMap(),
    val pushSources: Map<Pair<String, String>, BufferSource> = emptyMap(),
    val reviewSources: Map<String, String> = emptyMap(),
    val outputs: List<OutputObservation> = emptyList(),
    val pushDeclarations: Map<Pair<String, String>, SourceLocation> = emptyMap(),
) {
    val frame = versions.capture.analysis
    val byEvent = frame.events.associateBy { it.id }
    val byResource = versions.byResource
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

    val imports by lazy {
        buildMap {
            for (i in tokens.indices) {
                if (word(i) != "import") continue
                val end = (i + 1 until minOf(i + 64, tokens.size)).firstOrNull {
                    word(it) == ";" || word(it) == "{" || word(it) == "}"
                } ?: continue
                if (end > i + 1 && word(end) == ";") {
                    put(tokens[i].start, tokens.subList(i + 1, end).joinToString("") { it.text })
                }
            }
        }
    }

    fun endpoint(shader: ShaderModule, access: ResourceAccess, output: Boolean): Endpoint? {
        val entry = shader.entryName
        val binding = shader.binding(access)
        if (binding == null && access.evidence != "ColorTarget") return null
        val kind = if (output) Kind.OUTPUT else Kind.INPUT
        val fact = facts.singleOrNull {
            it.kind == kind && it.owner == entry && it.slot.toLong() == access.slot && it.set.toLong() == access.space
        }
        if (fact != null && (access.address.isEmpty() || binding?.name == fact.name)) {
            return Endpoint(file.path, fact)
        }
        if (binding == null) return null
        val id = tokens.indices.singleOrNull { i ->
            word(i) == binding.name && (word(i + 1) == ";" ||
                word(i + 1) == ":" && word(i + 2) == "register") && (word(i - 1) == ">" ||
                word(i - 1)?.let { it.contains("Buffer") || it.contains("Texture") } == true)
        } ?: return null
        return Endpoint(file.path, Fact(
            kind, binding.name, binding.slot.toInt(), binding.space.toInt(), entry, tokens[id].start, source.digest,
        ))
    }

    fun bufferType(binding: Binding): String? {
        val declaration = tokens.indices.singleOrNull { i ->
            word(i) == binding.name && word(i - 1) == ">" && word(i - 3) == "<" &&
                word(i - 4) in setOf("StructuredBuffer", "RWStructuredBuffer", "ConstantBuffer")
        } ?: return null
        return "${word(declaration - 4)}<${word(declaration - 2)}>"
    }

    fun pushDeclaration(name: String): Pair<String, SourceLocation>? {
        val index = tokens.indices.singleOrNull { i ->
            word(i) == name && word(i - 4) == "ConstantBuffer" && word(i - 3) == "<" && word(i - 1) == ">" &&
                word(i + 1) in setOf(";", ":")
        } ?: return null
        return tokens[index - 2].text to SourceLocation(file.path, tokens[index].start)
    }

    fun record(binding: Binding, name: String): Pair<Int, Map<String, Int>>? {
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
        return tokens[i].start to members
    }
}

// A failed source lookup is stable for the lifetime of this fragment, too.
private inline fun <K, V> MutableMap<K, V?>.lookup(key: K, resolve: () -> V?): V? {
    if (containsKey(key)) return get(key)
    return resolve().also { put(key, it) }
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
    val inventory = graph.byResource
    val rows = hashMapOf<String, Rows>()
    val dependencies = graph.matches.values.flatMapTo(hashSetOf()) { it.revisions.keys + listOfNotNull(it.binary) }
    val events = hashMapOf<String, MutableList<FrameEvent>>()
    val entries = hashSetOf<String>()
    val locations = hashMapOf<String, SourceLocation>()
    val declarations = hashMapOf<ResourceAccess, Endpoint>()
    val layouts = hashMapOf<Pair<String, Binding>, BufferSource?>()
    val bufferSources = hashMapOf<ResourceAccess, BufferSource>()
    val pushSources = hashMapOf<Pair<String, String>, BufferSource>()
    val pushDeclarations = hashMapOf<Pair<String, String>, SourceLocation>()
    val seenBlocks = hashSetOf<Pair<String, String>>()
    fun locateBlock(block: PushBlock) {
        val key = block.shader to block.name
        if (!seenBlocks.add(key)) return
        val match = graph.verifiedMatch(block.shader) ?: return
        val (type, declaration) = sources[match.source]?.pushDeclaration(block.name) ?: return
        pushDeclarations[key] = declaration
        val binding = Binding(offsets = block.fields.filter { it.offset >= 0 }.associate { it.name to it.offset.toLong() })
        val record = match.revisions.keys.mapNotNull { file ->
            sources[file]?.record(binding, type)?.let { (offset, fields) -> BufferSource(file, offset, type, fields) }
        }.singleOrNull() ?: return
        pushSources[key] = record
    }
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
        return endpoints.lookup(access to output) { sources[file]?.endpoint(shader, access, output) }
    }
    for ((_, version, consumer, confidence, current) in graph.connections) {
        ProgressManager.checkCanceled()
        if (!current || confidence == Confidence.UNKNOWN) continue
        val writer = version.writer ?: continue
        val output = endpoint(writer.access, true) ?: continue
        val input = endpoint(consumer.access, false) ?: continue
        val resource = inventory[version.resource] ?: continue
        val detail = RuntimeDetail(
            path, metadata.sha256, resource, writer.event, consumer.event,
            version.copies, version.generation,
        )
        val verified = confidence == Confidence.VERIFIED
        row(output.path).add(output, input, detail, verified)
        row(input.path).add(input, output, detail, verified)
    }
    for (event in frame.events) {
        ProgressManager.checkCanceled()
        for (id in event.accesses.mapTo(hashSetOf()) { it.resource }) {
            events.getOrPut(id) { mutableListOf() }.add(event)
        }
        if (metadata.degraded) continue
        for (block in event.push) {
            locateBlock(block)
            pushSources[block.shader to block.name]?.let { row(it.path) }
        }
        for (key in event.shaders) {
            if (!entries.add(key)) continue
            val match = graph.verifiedMatch(key) ?: continue
            val source = sources[match.source] ?: continue
            val shader = frame.shaders[key] ?: continue
            val index = source.source.entryIndex(shader) ?: continue
            val location = SourceLocation(source.file.path, source.source.code[index].start)
            locations[key] = location
            row(location.path).used.add(location.offset)
        }
        val uses = event.accesses.filter { it.mode != AccessMode.BARRIER }.groupingBy { it.resource }.eachCount()
        for (access in event.accesses) {
            val match = graph.verifiedMatch(access.shader)
            val output = access.mode == AccessMode.WRITE
            val resource = inventory[access.resource]
            val eligible = output && access.shader.isNotBlank() && uses[access.resource] == 1 && resource?.kind == "Texture" &&
                !graph.sharesAllocation(access.resource)
            pending.visit(event.id, access, eligible)
            if (match == null) continue
            val site = endpoint(access, output) ?: continue
            declarations[access] = site
            val input = row(site.path)
            val shader = frame.shaders.getValue(access.shader)
            val binding = shader.binding(access)
            mismatch(shader, access, resource, binding)?.let {
                report(site, event.id, it, access.resource)
            }
            if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY && !output) continue
            if (binding == null) continue
            input.used.add(site.fact.offset)
            if (resource?.kind != "Buffer" || binding.offsets.isEmpty()) continue
            if (access.region.size <= 0) continue
            val stride = binding.stride.takeIf { it > 0 } ?: access.stride
            if (stride <= 0 || binding.layoutConflict(access) || binding.offsets.values.any { it !in 0 until stride }) continue
            val record = layouts.lookup(access.shader to binding) {
                val type = input.source.bufferType(binding)
                val name = type?.substringAfter('<')?.removeSuffix(">")
                    ?: binding.record.substringAfterLast("::").removePrefix("struct ")
                match.revisions.keys.mapNotNull { file ->
                    sources[file]?.record(binding, name)?.let { (offset, fields) ->
                        BufferSource(file, offset, type ?: name, fields)
                    }
                }.singleOrNull()
            } ?: continue
            val target = row(record.path)
            target.used.add(record.offset)
            target.used.addAll(record.fields.values)
            bufferSources[access] = record
            // Constant buffer ranges include alignment padding and do not describe an array of records.
            if (binding.kind == "constant") continue
            val observation = BufferObservation(
                path, "${shader.entryName}:${binding.name}", binding.offsets, stride,
                access.region.offset, access.region.size,
            )
            target.buffers.getOrPut(record.offset) { linkedSetOf() }.add(observation)
            input.buffers.getOrPut(site.fact.offset) { linkedSetOf() }.add(observation)
        }
    }
    val outputs = pending.finish()
    for (observation in outputs) {
        val site = declarations[observation.access] ?: continue
        report(site, observation.event, observation.kind, observation.access.resource)
    }
    return RuntimeFragment(metadata.sha256, refresh, graph, dependencies, events, rows.mapValues { (_, r) ->
        RuntimeFile(r.source.file, r.links, r.used, r.buffers, r.findings, r.source.imports)
    }, locations, declarations, bufferSources, pushSources, graph.matches.values.mapNotNull {
        val file = it.comparisonPath ?: it.source ?: return@mapNotNull null
        sources[file]?.source?.text?.let { text -> file to text }
    }.toMap() + rows.mapValues { it.value.source.source.text }, outputs, pushDeclarations)
}
