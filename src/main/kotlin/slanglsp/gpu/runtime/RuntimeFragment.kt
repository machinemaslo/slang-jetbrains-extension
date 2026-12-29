package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.collections.immutable.toPersistentHashMap
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.CaptureAccess
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.DeclarationKey
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.CaptureReference
import slanglsp.gpu.model.SourceLocation
import slanglsp.gpu.model.TransferPath
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.PushBlock
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

internal class RecordedTransfers(
    private val tail: Transfer,
    private val accessAt: (Long, Int) -> CaptureAccess,
) : TransferPath {
    override fun equals(other: Any?) = other is RecordedTransfers && tail === other.tail
    override fun hashCode() = System.identityHashCode(tail)

    override fun events() = tail.chain().map { it.event }
    override fun accesses() = tail.chain().map {
        accessAt(it.event, it.source) to accessAt(it.event, it.destination)
    }
}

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

/** Ordinals refer to the original event, including repeated bindings of the same view. */
internal data class CapturedSite(val path: String, val event: Long, val ordinal: Int)
internal data class PreviewBinding(
    val declaration: DeclarationKey, val space: Long, val slot: Long, val element: Long,
    val evidence: String, val region: slanglsp.renderdoc.Region,
)

internal fun Endpoint.previewBinding(access: ResourceAccess) =
    PreviewBinding(key, access.space, access.slot, access.element, access.evidence, access.region)

internal class RuntimeFile(
    val file: VirtualFile,
    val links: Map<Int, RecordedLinks>,
    val used: Set<Int>,
    val buffers: Map<Int, ObservationRows<BufferObservation>>,
    val findings: Map<Int, ObservationRows<Finding>>,
    val sites: Map<Int, Set<CapturedSite>> = emptyMap(),
    val invocations: Map<Int, Set<CapturedSite>> = emptyMap(),
    val endpoints: Map<Int, Set<Endpoint>> = emptyMap(),
    val previews: Set<Int> = emptySet(),
    val routes: Map<Int, List<RouteGroup>> = emptyMap(),
    val contributors: Set<String> = emptySet(),
    val limitedOffsets: Set<Int> = emptySet(),
    inspect: (CapturedSite) -> Inspection?,
) {
    val destinationCounts =
        routes.mapValues { (_, values) -> values.mapNotNullTo(hashSetOf()) { it.destination?.key }.size }
    val eventCounts = routes.mapValues { (_, groups) ->
        groups.groupBy { it.capture }.values.sumOf { sameCapture ->
            sameCapture.singleOrNull()?.events?.size ?: run {
                val unique = it.unimi.dsi.fastutil.longs.LongOpenHashSet()
                for (group in sameCapture) for (id in group.events) unique.add(id)
                unique.size
            }
        }
    }
    val choices = indexSites(sites, invocations, endpoints, inspect)
}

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
    val files: Map<String, RuntimeFile>,
    val entries: Map<String, SourceLocation>,
    val declarations: Map<ResourceAccess, Endpoint>,
    val bufferSources: Map<ResourceAccess, BufferSource> = emptyMap(),
    val pushSources: Map<Pair<String, String>, BufferSource> = emptyMap(),
    val reviewSources: Map<String, String> = emptyMap(),
    val pushDeclarations: Map<Pair<String, String>, SourceLocation> = emptyMap(),
    val candidates: Map<String, Long> = emptyMap(),
    val previewFiles: Map<String, VirtualFile> = emptyMap(),
    val outputsByBinding: Map<PreviewBinding, List<CapturedSite>> = emptyMap(),
    val verifiedCount: Int = 0,
) {
    // A new mapping of the same capture must invalidate offsets without retaining the old frame.
    val instance = java.util.UUID.randomUUID().toString()
    val frame = versions.capture.analysis
    val byEvent = versions.history.byEvent
    val byResource = versions.byResource
    val queries = CaptureQueries(versions)
    val producers get() = queries.producers
    val consumers get() = queries.consumers
    val matchedCount = versions.matches.values.count { it.current && it.source != null }
}

/** Source offsets are resolved once per workspace snapshot, never by a highlighting pass. */
internal class RuntimeSource(val file: VirtualFile, val source: ShaderSource) {
    private val tokens get() = source.code
    private val facts by lazy {
        source.interfaceFacts.groupBy { it.entry to it.address }.mapValues { it.value.singleOrNull() }
    }
    private fun word(i: Int) = tokens.getOrNull(i)?.text

    fun endpoint(shader: ShaderModule, access: ResourceAccess, binding: Binding? = shader.binding(access)): Endpoint? {
        val entry = shader.entryName
        if (binding == null && access.evidence != "ColorTarget") return null
        val address = shader.address(access, binding) ?: return null
        val fact = facts[entry to address]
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
        val i = source.recordIndex(name) ?: return null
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
    val contributors = hashSetOf<String>()
    val links = hashMapOf<Int, MutableList<RecordedLinks.Segment>>()
    val used = hashSetOf<Int>()
    val buffers = hashMapOf<Int, MutableList<ObservationGroup<BufferObservation>>>()
    val findings = hashMapOf<Int, MutableList<ObservationGroup<Finding>>>()
    val sites = SiteBuckets()
    val invocations = SiteBuckets()
    val endpoints = hashMapOf<Int, MutableSet<Endpoint>>()
    val previews = hashSetOf<Int>()
    val routes = hashMapOf<Int, RouteRows>()
    val limitedOffsets = hashSetOf<Int>()

    fun add(run: MappedRun, outgoing: Boolean) {
        val offset = (if (outgoing) run.output else run.input).fact.offset
        links.getOrPut(offset) { arrayListOf() }.add(RecordedLinks.Segment(run, outgoing))
        if (run.confidence == Confidence.VERIFIED) used.add(offset)
    }
}

internal fun runtimeFragment(
    path: String,
    refresh: Long,
    graph: ResourceVersions,
    sources: Map<String, RuntimeSource>,
    candidates: Map<String, Long> = emptyMap(),
    previous: RuntimeFragment? = null,
): RuntimeFragment {
    val metadata = graph.capture
    val frame = metadata.analysis
    val inventory = graph.byResource
    val prior = previous?.takeIf { it.versions.history === graph.history && it.refresh == refresh }
    val affected = prior?.let { graph.affectedSources(it.versions) }
    val recorded = graph.history.observations
    // Rebuild both ends of changed routes and all contributors to a shared declaration file.
    val selected = if (prior == null || affected == null) null else buildSet<String> {
        for (id in graph.changedShaders(prior.versions)) if (id in recorded.shaders) add(id)
        for (file in affected) addAll(prior.files[file]?.contributors.orEmpty())
    }
    val shaders = selected?.sortedBy { recorded.shaders.getValue(it).order } ?: recorded.shaders.keys
    val files = prior?.files.orEmpty().toPersistentHashMap().builder()
    affected?.forEach { files.remove(it) }
    val rows = hashMapOf<String, Rows>()
    val dependencies = hashSetOf<String>()
    val reviewSources = hashMapOf<String, String>()
    val previewFiles = hashMapOf<String, VirtualFile>()
    for (match in graph.matches.values) {
        ProgressManager.checkCanceled()
        dependencies.addAll(match.revisions.keys)
        match.binary?.let { dependencies.add(it) }
        val file = (match.resolution as? SourceResolution.Stale)?.path ?: match.source ?: continue
        sources[file]?.let { reviewSources[file] = it.source.text }
    }
    for (file in dependencies) {
        val source = sources[file] ?: continue
        reviewSources[file] = source.source.text
        previewFiles[file] = source.file
    }
    val locations = prior?.entries.orEmpty().toPersistentHashMap().builder()
    val declarations = prior?.declarations.orEmpty().toPersistentHashMap().builder()
    val previews = prior?.outputsByBinding.orEmpty().toPersistentHashMap().builder()
    val outputsByBinding = hashMapOf<PreviewBinding, MutableList<List<CapturedSite>>>()
    val layouts = hashMapOf<Pair<String, Binding>, BufferSource?>()
    val bufferSources = prior?.bufferSources.orEmpty().toPersistentHashMap().builder()
    val pushSources = prior?.pushSources.orEmpty().toPersistentHashMap().builder()
    val pushDeclarations = prior?.pushDeclarations.orEmpty().toPersistentHashMap().builder()
    if (selected != null) {
        for (key in selected) {
            ProgressManager.checkCanceled()
            val group = recorded.shaders.getValue(key)
            locations.remove(key)
            for (name in group.pushes.keys) {
                pushDeclarations.remove(key to name)
                pushSources.remove(key to name)
            }
            for (access in group.accesses.keys) {
                bufferSources.remove(access)
                val old = declarations.remove(access) ?: continue
                if (access.mode == AccessMode.WRITE || access.mode == AccessMode.MODIFY) {
                    previews.remove(old.previewBinding(access))
                }
            }
        }
    }
    fun locateBlock(block: PushBlock) {
        val key = block.shader to block.name
        val match = graph.verifiedMatch(block.shader) ?: return
        val (type, declaration) = sources[match.source]?.constantDeclaration(block) ?: return
        pushDeclarations[key] = declaration
        val binding =
            Binding(offsets = block.fields.filter { it.offset >= 0 }.associate { it.name to it.offset.toLong() })
        val record = match.revisions.keys.mapNotNull { file ->
            sources[file]?.record(binding, type)?.let { (offset, fields) -> BufferSource(file, offset, type, fields) }
        }.singleOrNull() ?: return
        pushSources[key] = record
    }

    fun row(file: String): Rows = rows.getOrPut(file) { Rows(sources.getValue(file)) }
    val references = CaptureReferences(path, refresh, graph.history)
    val byEvent = graph.history.byEvent
    fun report(endpoint: Endpoint, group: ObservationGroup<Finding>) {
        row(endpoint.path).findings.getOrPut(endpoint.fact.offset) { arrayListOf() }.add(group)
    }

    for (key in shaders) {
        val group = recorded.shaders.getValue(key)
        for ((name, push) in group.pushes) {
            ProgressManager.checkCanceled()
            locateBlock(push.block)
            pushDeclarations[key to name]?.let {
                row(it.path).contributors.add(key)
                row(it.path).sites.add(it.offset, RecordedSiteSet(path, push.calls, null))
            }
            pushSources[key to name]?.let { row(it.path).contributors.add(key) }
        }
        val calls = group.invocations ?: continue
        ProgressManager.checkCanceled()
        val match = graph.verifiedMatch(key) ?: continue
        val source = sources[match.source] ?: continue
        val shader = frame.shaders[key] ?: continue
        val index = source.source.entryIndex(shader) ?: continue
        val location = SourceLocation(source.file.path, source.source.code[index].start)
        locations[key] = location
        row(location.path).contributors.add(key)
        if (metadata.header.api == "Vulkan" && shader.encoding == "SPIRV" && match.build?.previewable == true) {
            row(location.path).previews.add(location.offset)
        }
        row(location.path).used.add(location.offset)
        row(location.path).invocations.add(location.offset, RecordedSiteSet(path, calls, null))
    }
    fun projectAccess(access: ResourceAccess, calls: RecordedSites) {
        ProgressManager.checkCanceled()
        val match = graph.verifiedMatch(access.shader) ?: return
        val shader = frame.shaders.getValue(access.shader)
        val binding = shader.binding(access)
        val output = access.mode == AccessMode.WRITE
        val resource = inventory[access.resource]
        val site = sources[match.source]?.endpoint(shader, access, binding) ?: return
        declarations[access] = site
        val input = row(site.path)
        input.contributors.add(access.shader)
        val captured = RecordedSiteSet(path, calls, resource?.inspection(access))
        if (output || access.mode == AccessMode.MODIFY) {
            outputsByBinding.getOrPut(site.previewBinding(access)) { arrayListOf() }.add(captured.rows)
        }
        if (access.mode == AccessMode.READ || access.mode == AccessMode.MODIFY || output) {
            input.sites.add(site.fact.offset, captured)
            if (graph.history.hasLimitedReads(access)) input.limitedOffsets.add(site.fact.offset)
            // Index each source use once, even when a draw repeats thousands of times.
            if (input.endpoints.getOrPut(site.fact.offset) { linkedSetOf() }.add(site)) {
                for (use in site.fact.uses) {
                    input.endpoints.getOrPut(use.offset) { linkedSetOf() }.add(site)
                }
            }
        }
        mismatch(shader, access, resource, binding)?.let { kind ->
            report(site, ObservationGroup(calls.size) { index ->
                Finding(kind, references.reference(calls.event(index), calls.ordinal(index)))
            })
        }
        if (access.mode != AccessMode.READ && access.mode != AccessMode.MODIFY && !output) return
        if (binding == null) return
        input.used.add(site.fact.offset)
        if (resource?.kind != "Buffer" || binding.offsets.isEmpty()) return
        if (access.region.size <= 0) return
        val stride = binding.stride.takeIf { it > 0 } ?: access.stride
        if (stride <= 0 || binding.layoutConflict(access) || binding.offsets.values.any { it !in 0 until stride }) return
        val record = layouts.lookup(access.shader to binding) {
            val type = input.source.bufferType(binding)
            val name = type?.substringAfter('<')?.removeSuffix(">")
                ?: binding.record.substringAfterLast("::").removePrefix("struct ")
            match.revisions.keys.mapNotNull { file ->
                sources[file]?.record(binding, name)?.let { (offset, fields) ->
                    BufferSource(file, offset, type ?: name, fields)
                }
            }.singleOrNull()
        } ?: return
        val target = row(record.path)
        target.contributors.add(access.shader)
        target.sites.add(record.offset, captured)
        for (offset in record.fields.values) {
            target.sites.add(offset, captured)
        }
        target.used.add(record.offset)
        target.used.addAll(record.fields.values)
        bufferSources[access] = record
        // Constant buffer ranges include alignment padding and do not describe an array of records.
        if (binding.kind == "constant") return
        val consumer = "${shader.entryName}:${binding.name}"
        val observations = ObservationGroup(calls.size) { index ->
            BufferObservation(
                references.reference(calls.event(index), calls.ordinal(index)), consumer, binding.offsets, stride,
                access.region.offset, access.region.size,
            )
        }
        target.buffers.getOrPut(record.offset) { arrayListOf() }.add(observations)
        input.buffers.getOrPut(site.fact.offset) { arrayListOf() }.add(observations)
    }
    for (key in shaders) {
        if (graph.verifiedMatch(key) == null) continue
        for ((access, calls) in recorded.shaders.getValue(key).accesses) projectAccess(access, calls)
    }
    for ((binding, parts) in outputsByBinding) previews[binding] = concatenate(parts)
    var verifiedCount = prior?.verifiedCount ?: 0
    recorded.forEachRun(selected) { start, count ->
        if (prior != null) {
            val old = prior.versions.connections[start]
            if (old.current && old.confidence == Confidence.VERIFIED) verifiedCount -= count
        }
        val edge = graph.connections[start]
        val verified = edge.current && edge.confidence == Confidence.VERIFIED
        if (verified) verifiedCount += count
        val writer = checkNotNull(edge.version.writer)
        val output = declarations[writer.access]
        val input = declarations[edge.access]
        val rebuildOutput = output != null && output.path !in files
        val rebuildInput = input != null && input.path !in files
        if (edge.current && edge.confidence != Confidence.UNKNOWN && output != null && input != null &&
            edge.version.resource in inventory
        ) {
            val mapped = MappedRun(references, start, count, output, input, edge.confidence)
            if (rebuildOutput) row(output.path).add(mapped, true)
            if (rebuildInput) row(input.path).add(mapped, false)
        }
        if (!edge.exactAccess) return@forEachRun
        if (rebuildOutput) row(output.path).routes.getOrPut(output.fact.offset) { RouteRows() }
            .add(input.takeIf { verified }, ConnectionEvents(graph.history.connections, start, count, readers = true), outgoing = true)
        if (rebuildInput) {
            val last = graph.history.connections.version(start + count - 1)
            val writers = if (last.writer?.event == writer.event) listOf(writer.event)
                else ConnectionEvents(graph.history.connections, start, count, readers = false)
            row(input.path).routes.getOrPut(input.fact.offset) { RouteRows() }.add(output.takeIf { verified }, writers)
        }
    }
    for (key in shaders) {
        for (observation in recorded.shaders.getValue(key).outputs) {
            val site = declarations[observation.access] ?: continue
            report(site, ObservationGroup(1) {
                Finding(observation.kind, references.reference(observation.event, observation.ordinal))
            })
        }
    }
    for ((file, r) in rows) {
        if (file in files) continue
        files[file] = RuntimeFile(
            r.source.file, r.links.mapValues { RecordedLinks(it.value) }, r.used,
            r.buffers.mapValues { ObservationRows(it.value) }, r.findings.mapValues { ObservationRows(it.value) },
            r.sites.build(), r.invocations.build(), r.endpoints,
            r.previews, r.routes.mapValues { it.value.groups(path) }, r.contributors, r.limitedOffsets) { site ->
            val access = byEvent.getValue(site.event).accesses.getOrNull(site.ordinal)
            access?.let { inventory[it.resource]?.inspection(it) }
        }
    }
    return RuntimeFragment(
        metadata.sha256,
        refresh,
        graph,
        dependencies,
        files.build(),
        locations.build(),
        declarations.build(),
        bufferSources.build(),
        pushSources.build(),
        reviewSources,
        pushDeclarations.build(),
        candidates,
        previewFiles,
        previews.build(),
        verifiedCount
    )
}
