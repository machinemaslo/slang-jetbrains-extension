package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.CaptureAccess
import slanglsp.gpu.model.CaptureReference
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.Evidence
import slanglsp.gpu.model.Link
import slanglsp.gpu.model.Origin
import slanglsp.gpu.model.Reason
import slanglsp.gpu.model.SourceLocation
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.PushBlock
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal data class BufferObservation(
    val reference: CaptureReference,
    val consumer: String,
    val offsets: Map<String, Long>,
    val stride: Long,
    val offset: Long,
    val bytes: Long,
) {
    val capture get() = reference.capture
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
    val candidates: Map<String, Long> = emptyMap(),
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

    fun endpoint(shader: ShaderModule, access: ResourceAccess): Endpoint? {
        val entry = shader.entryName
        val binding = shader.binding(access)
        if (binding == null && access.evidence != "ColorTarget") return null
        val address = shader.address(access) ?: return null
        val fact = facts.singleOrNull { it.entry == entry && it.address == address }
        if (fact != null && (binding == null || binding.name == fact.name)) {
            return Endpoint(source.path, fact, source.root)
        }
        if (binding == null) return null
        val declaration = source.declarations.unique(binding.name) ?: return null
        if (declaration.address != null && declaration.address != address) return null
        val stage = if (shader.stage == "Pixel") "fragment" else shader.stage.lowercase()
        return Endpoint(source.path, declaration.fact(entry, stage, address, source.digest), source.root)
    }

    fun bufferType(binding: Binding): String? {
        val declaration = source.declarations.unique(binding.name) ?: return null
        if (declaration.type !in setOf("StructuredBuffer", "RWStructuredBuffer", "ConstantBuffer")) return null
        return "${declaration.type}<${declaration.argument ?: return null}>"
    }

    fun constantDeclaration(block: PushBlock): Pair<String, SourceLocation>? {
        val declaration = source.declarations.unique(block.name) ?: return null
        if (declaration.type != "ConstantBuffer") return null
        val address = declaration.address
        when (block.source) {
            "PushConstants" -> if (address != Address.PushConstants) return null
            "InlineUniform" -> if (address !is Address.Vulkan ||
                address.set.toLong() != block.space || address.binding.toLong() != block.slot
            ) return null
            "RootConstants" -> if (address !is Address.Register || address.kind != 'b' ||
                address.space.toLong() != block.space || address.index.toLong() != block.slot
            ) return null
            else -> return null
        }
        return (declaration.argument ?: return null) to SourceLocation(file.path, declaration.offset)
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

    fun add(link: Link) {
        links.getOrPut(link.source.offset) { linkedSetOf() }.add(link)
        if (link.verified) used.add(link.source.offset)
    }
}

internal fun runtimeFragment(
    path: String,
    refresh: Long,
    metadata: CaptureMetadata,
    graph: ResourceVersions,
    sources: Map<String, RuntimeSource>,
    candidates: Map<String, Long> = emptyMap(),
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
        val (type, declaration) = sources[match.source]?.constantDeclaration(block) ?: return
        pushDeclarations[key] = declaration
        val binding = Binding(offsets = block.fields.filter { it.offset >= 0 }.associate { it.name to it.offset.toLong() })
        val record = match.revisions.keys.mapNotNull { file ->
            sources[file]?.record(binding, type)?.let { (offset, fields) -> BufferSource(file, offset, type, fields) }
        }.singleOrNull() ?: return
        pushSources[key] = record
    }
    fun row(file: String): Rows = rows.getOrPut(file) { Rows(sources.getValue(file)) }
    val pending = PendingOutputs()
    val byEvent = frame.events.associateBy { it.id }
    fun accessAt(event: Long, ordinal: Int): CaptureAccess {
        val access = byEvent.getValue(event).accesses[ordinal]
        val shader = frame.shaders[access.shader]
        val region = access.region
        return CaptureAccess(event, ordinal, access.resource, shader?.stage.orEmpty(), shader?.address(access),
            access.view, region.mip, region.mips, region.layer, region.layers, region.offset, region.size, access.aspect)
    }
    fun reference(event: Long, ordinal: Int, route: ResourceVersion? = null): CaptureReference {
        val access = byEvent.getValue(event).accesses[ordinal]
        val version = route ?: graph.versions(access.resource).singleOrNull { it.event == event && it.writeAccess === access }
            ?: graph.uniqueBefore(access, event)
        val transfers = if (version?.writer == null) emptyList() else version.copies.mapIndexed { i, copy ->
            val (source, destination) = version.transferIndices[i]
            accessAt(copy, source) to accessAt(copy, destination)
        }
        return CaptureReference(
            path, metadata.sha256, refresh, accessAt(event, ordinal), version?.generation,
            version?.writer?.let { accessAt(it.event, it.ordinal) }, transfers,
        )
    }
    fun report(endpoint: Endpoint, reference: CaptureReference, kind: FindingKind) {
        row(endpoint.path).findings.getOrPut(endpoint.fact.offset) { linkedSetOf() }
            .add(Finding(kind, reference))
    }
    val endpoints = hashMapOf<ResourceAccess, Endpoint?>()
    fun endpoint(access: ResourceAccess): Endpoint? {
        val match = graph.matches[access.shader]?.takeIf { it.current } ?: return null
        val file = match.source ?: return null
        val shader = frame.shaders[access.shader] ?: return null
        return endpoints.lookup(access) { sources[file]?.endpoint(shader, access) }
    }
    for ((_, version, consumer, confidence, current) in graph.connections) {
        ProgressManager.checkCanceled()
        if (!current || confidence == Confidence.UNKNOWN) continue
        val writer = version.writer ?: continue
        val output = endpoint(writer.access) ?: continue
        val input = endpoint(consumer.access) ?: continue
        val resource = inventory[version.resource] ?: continue
        val detail = reference(consumer.event, consumer.ordinal, version)
        val reason = when {
            confidence == Confidence.VERIFIED -> Reason.DIRECT
            minOf(writer.match.confidence, consumer.match.confidence) != Confidence.VERIFIED -> Reason.CANDIDATE_SOURCE
            version.copies.isNotEmpty() -> Reason.COPY
            else -> Reason.UNCERTAIN_ACCESS
        }
        val evidence = Evidence(Origin.CAPTURE, confidence, reason, path, capture = detail)
        val link = Link(output, input, resource.id, evidence, outgoing = true)
        row(output.path).add(link)
        row(input.path).add(link.copy(outgoing = false))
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
        for ((ordinal, access) in event.accesses.withIndex()) {
            val match = graph.verifiedMatch(access.shader)
            val output = access.mode == AccessMode.WRITE
            val resource = inventory[access.resource]
            val eligible = output && access.shader.isNotBlank() && uses[access.resource] == 1 && resource?.kind == "Texture" &&
                !graph.sharesAllocation(access.resource)
            pending.visit(event.id, access, eligible)
            if (match == null) continue
            val site = endpoint(access) ?: continue
            declarations[access] = site
            val input = row(site.path)
            val shader = frame.shaders.getValue(access.shader)
            val binding = shader.binding(access)
            mismatch(shader, access, resource, binding)?.let {
                report(site, reference(event.id, ordinal), it)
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
                reference(event.id, ordinal), "${shader.entryName}:${binding.name}", binding.offsets, stride,
                access.region.offset, access.region.size,
            )
            target.buffers.getOrPut(record.offset) { linkedSetOf() }.add(observation)
            input.buffers.getOrPut(site.fact.offset) { linkedSetOf() }.add(observation)
        }
    }
    val outputs = pending.finish()
    for (observation in outputs) {
        val site = declarations[observation.access] ?: continue
        val ordinal = byEvent.getValue(observation.event).accesses.indexOfFirst { it === observation.access }
        report(site, reference(observation.event, ordinal), observation.kind)
    }
    return RuntimeFragment(metadata.sha256, refresh, graph, dependencies, events, rows.mapValues { (_, r) ->
        RuntimeFile(r.source.file, r.links, r.used, r.buffers, r.findings, r.source.imports)
    }, locations, declarations, bufferSources, pushSources, graph.matches.values.mapNotNull {
        val file = it.comparisonPath ?: it.source ?: return@mapNotNull null
        sources[file]?.source?.text?.let { text -> file to text }
    }.toMap() + rows.mapValues { it.value.source.source.text }, outputs, pushDeclarations, candidates)
}
