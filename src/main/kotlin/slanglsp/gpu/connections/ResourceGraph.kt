package slanglsp.gpu.connections

import com.intellij.openapi.progress.ProgressManager
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import slanglsp.gpu.model.Access
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.Attachment
import slanglsp.gpu.model.BoundSet
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.DescriptorWrite
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.Evidence
import slanglsp.gpu.model.HostFact
import slanglsp.gpu.model.Link
import slanglsp.gpu.model.Location
import slanglsp.gpu.model.Origin
import slanglsp.gpu.model.Pipeline
import slanglsp.gpu.model.Reason
import slanglsp.gpu.model.ResourceFact
import slanglsp.gpu.model.ShaderFact
import slanglsp.gpu.model.TraceFact

private data class PipelineKey(val root: String, val name: String)

private fun pipeline(root: String, name: String) = PipelineKey(root, name.substringAfterLast("::").lowercase())

private fun shaderKey(root: String, path: String) =
    PipelineKey(root, path.substringAfterLast('/').removeSuffix(".slang").removeSuffix(".frag").lowercase())

private fun hostGroup(root: String, path: String) = "$root\u0000${path.substringBeforeLast('/', "")}"

private class Source(val path: String, val root: String, val facts: List<ResourceFact>) {
    val shaders = facts.filterIsInstance<ShaderFact>().map { Endpoint(path, it, root) }
    private val byKey by lazy { shaders.groupBy { it.key } }
    private val byAddress by lazy { shaders.groupBy { it.fact.address } }

    fun current(site: Endpoint) = byKey.getValue(site.key).single()

    fun resolve(row: TraceFact): Endpoint? {
        val sites = if (shaders.size <= 4) shaders else byAddress[row.address].orEmpty()
        return sites.singleOrNull {
            it.fact.address == row.address && it.fact.entry == row.entry && it.fact.stage == "fragment" &&
                it.fact.digest == row.digest
        }
    }

    val offsets: Map<Int, List<Endpoint>> = buildMap {
        for (site in shaders) {
            fun record(offset: Int) {
                val bucket = get(offset)
                if (bucket == null) put(offset, listOf(site))
                else if (bucket.last() !== site) put(offset, bucket + site)
            }
            record(site.fact.offset)
            for (use in site.fact.uses) record(use.offset)
        }
    }
    val trace = facts.filterIsInstance<TraceFact>()
    val host = facts.filterIsInstance<HostFact>()
    val candidate = if (shaders.isEmpty()) null else shaderKey(root, path)
    val pipelines = host.filterIsInstance<Pipeline>().map { pipeline(root, it.name) }.toSet()
    private val prefix = if (trace.isEmpty()) "" else path.substring(0, path.lastIndexOf('/') + 1)

    fun relative(row: TraceFact) = prefix + row.path

    private fun ShaderFact.accessModes() = uses.fold(0) { modes, use -> modes or (1 shl use.mode.ordinal) }

    fun sameInterface(other: Source): Boolean = shaders.isNotEmpty() && shaders.size == other.shaders.size &&
        shaders.indices.all { i ->
            val old = shaders[i]
            val next = other.shaders[i]
            old.key == next.key && old.fact.address == next.fact.address &&
                old.fact.accessModes() == next.fact.accessModes()
        }
}

private fun <K> MutableMap<K, PersistentSet<String>>.membership(key: K, path: String, add: Boolean) {
    val existing = get(key) ?: persistentHashSetOf()
    val updated = if (add) existing.adding(path) else existing.removing(path)
    if (updated.isEmpty()) remove(key) else put(key, updated)
}

/** Persistent buckets share unaffected files and rows between published revisions. Empty lists remove files. */
internal class ResourceGraph(
    changes: Map<String, List<ResourceFact>>,
    roots: Map<String, String> = emptyMap(),
    previous: ResourceGraph? = null,
) {
    private val sources: PersistentMap<String, Source>
    private val candidates: PersistentMap<PipelineKey, PersistentSet<String>>
    private val hosts: PersistentMap<PipelineKey, PersistentSet<String>>
    private val units: PersistentMap<String, PersistentSet<String>>
    private val traces: PersistentMap<String, PersistentSet<String>>
    private val routes: PersistentMap<String, List<Link>>
    private val edges: PersistentMap<String, PersistentMap<Int, PersistentSet<Link>>>
    val linkedPaths: Set<String> get() = edges.keys
    val affected: Set<String>
    val joins: Int

    fun targets(path: String): Map<Int, Set<Link>> = edges[path].orEmpty()

    private fun declarations(path: String): List<Endpoint> = sources[path]?.shaders.orEmpty()

    fun declarations(path: String, offset: Int) = sources[path]?.offsets?.get(offset).orEmpty()

    fun incident(path: String, root: String): Set<String> = buildSet {
        add(path)
        val key = shaderKey(root, path)
        val owners = buildSet {
            addAll(traces[path].orEmpty())
            addAll(hosts[key].orEmpty())
            if (!path.endsWith(".slang") && !path.endsWith(".slang-gpu.tsv")) add(hostGroup(root, path))
            add(path)
        }
        for (owner in owners) {
            for ((producer, consumer) in routes[owner].orEmpty()) {
                add(producer.path)
                add(consumer.path)
            }
        }
    }

    init {
        val files = (previous?.sources ?: persistentHashMapOf()).builder()
        val shaders = (previous?.candidates ?: persistentHashMapOf()).builder()
        val bindings = (previous?.hosts ?: persistentHashMapOf()).builder()
        val groups = (previous?.units ?: persistentHashMapOf()).builder()
        val changedGroups = hashSetOf<String>()
        val references = (previous?.traces ?: persistentHashMapOf()).builder()
        val dirty = linkedSetOf<String>()
        val rebase = linkedSetOf<String>()
        val changed = linkedSetOf<String>()
        fun update(file: Source, add: Boolean) {
            file.candidate?.let { key ->
                shaders.membership(key, file.path, add)
                dirty.addAll(bindings[key].orEmpty())
                dirty.addAll(references[file.path].orEmpty())
            }
            if (file.host.isNotEmpty()) {
                val group = hostGroup(file.root, file.path)
                groups.membership(group, file.path, add)
                changedGroups.add(group)
                dirty.add(group)
            }
            if (file.trace.isNotEmpty()) {
                dirty.add(file.path)
                for (path in file.trace.mapTo(hashSetOf(), file::relative)) references.membership(path, file.path, add)
            }
        }
        for ((path, facts) in changes) {
            ProgressManager.checkCanceled()
            val old = files[path]
            val root = roots[path] ?: old?.root.orEmpty()
            if (old?.facts == facts && old.root == root) continue
            changed.add(path)
            val file = Source(path, root, facts)
            if (old != null && old.sameInterface(file)) {
                files[path] = file
                dirty.addAll(references[path].orEmpty())
                rebase.addAll(bindings[old.candidate].orEmpty())
                continue
            }
            if (old != null) update(old, false)
            if (facts.isEmpty()) {
                files.remove(path)
            } else {
                files[path] = file
                update(file, true)
            }
        }
        sources = files.build()
        candidates = shaders.build()
        units = groups.build()
        for (group in changedGroups) {
            for (path in previous?.units?.get(group).orEmpty()) {
                for (key in previous?.sources?.get(path)?.pipelines.orEmpty()) bindings.membership(key, group, false)
            }
            for (path in units[group].orEmpty()) {
                for (key in sources.getValue(path).pipelines) bindings.membership(key, group, true)
            }
        }
        hosts = bindings.build()
        traces = references.build()
        val byOwner = (previous?.routes ?: persistentHashMapOf()).builder()
        val index = (previous?.edges ?: persistentHashMapOf()).builder()
        fun apply(link: Link, add: Boolean) {
            val path = if (link.outgoing) link.producer.path else link.consumer.path
            val offset = link.source.offset
            val file = index[path] ?: persistentMapOf()
            val bucket = file[offset] ?: persistentSetOf()
            val rows = if (add) bucket.adding(link) else bucket.removing(link)
            val result = if (rows.isEmpty()) file.removing(offset) else file.putting(offset, rows)
            if (result.isEmpty()) index.remove(path) else index[path] = result
            changed.add(path)
        }
        fun current(site: Endpoint) = sources.getValue(site.path).current(site)
        joins = dirty.count { it in sources || it in units }
        rebase.addAll(dirty)
        for (owner in rebase) {
            ProgressManager.checkCanceled()
            val prior = byOwner.remove(owner).orEmpty()
            for (old in prior) {
                apply(old, false)
                apply(old.copy(outgoing = false), false)
            }
            val links = when (owner) {
                !in dirty -> prior.map { it.copy(producer = current(it.producer), consumer = current(it.consumer)) }
                in units -> inferGroup(units.getValue(owner).map(sources::getValue))
                else -> trace(sources[owner] ?: continue)
            }
            if (links.isNotEmpty()) byOwner[owner] = links
            for (link in links) {
                apply(link, true)
                apply(link.copy(outgoing = false), true)
            }
        }
        routes = byOwner.build()
        edges = index.build()
        affected = changed
    }

    private fun trace(file: Source): List<Link> = buildList {
        val stores = file.trace.filter { it.address is Address.Color }.groupingBy { it.resource }.eachCount()
        val writers = hashMapOf<String, Endpoint>()
        for (row in file.trace) {
            ProgressManager.checkCanceled()
            if (stores[row.resource] != 1) continue
            val source = sources[file.relative(row)] ?: continue
            if (source.root != file.root) continue
            val site = source.resolve(row) ?: continue
            if (row.address is Address.Color) {
                writers[row.resource] = site
            } else if (site.fact.uses.any { it.mode != Access.WRITE }) {
                val producer = writers[row.resource] ?: continue
                val evidence = Evidence(Origin.TRACE, Confidence.VERIFIED, Reason.EXACT_TRACE, file.path)
                add(Link(producer, site, row.resource, evidence, outgoing = true))
            }
        }
    }

    /** A split setup needs a single framebuffer owner and an unambiguous pipeline family among siblings. */
    private fun inferGroup(files: List<Source>): List<Link> {
        val setups = files.filter { file -> file.host.any { it is Attachment } }
        if (setups.size != 1 || files.size == 1) return setups.flatMap { infer(it, it.host) }
        val setup = setups.single()
        val facts = files.flatMap { it.host }
        val families = facts.filterIsInstance<Pipeline>().map { it.name.substringBeforeLast("::") }.toSet()
        if (families.size != 1 || files.count { file -> file.host.any { it is Location } } != 1) {
            return infer(setup, setup.host)
        }
        return infer(setup, facts)
    }

    private fun infer(file: Source, facts: List<HostFact>): List<Link> = buildList {
        val pipelines = facts.filterIsInstance<Pipeline>().groupBy { pipeline(file.root, it.name) }
        val locations = facts.filterIsInstance<Location>().groupBy { it.location }
        val views = facts.filterIsInstance<Attachment>().groupBy { it.view }
        val sets = facts.filterIsInstance<BoundSet>().groupBy { it.name }
        val writes = facts.filterIsInstance<DescriptorWrite>().groupBy { it.set to it.binding }
        val producers = mutableMapOf<Int, MutableList<Endpoint>>()
        val readers = hashMapOf<PipelineKey, Map<Address, List<Endpoint>>>()
        fun sites(key: PipelineKey): List<Endpoint> {
            val path = candidates[key]?.singleOrNull() ?: return emptyList()
            // The supported host convention names both the shader file and its fragment entry.
            val sites = declarations(path).filter { it.fact.stage == "fragment" && it.fact.entry.lowercase() == key.name }
            val entry = sites.firstOrNull()?.fact?.entry ?: return emptyList()
            return sites.takeIf { rows -> rows.all { it.fact.entry == entry } }.orEmpty()
        }
        for ((key, entries) in pipelines) {
            val pipeline = entries.singleOrNull() ?: continue
            val endpoints = sites(key)
            readers[key] = endpoints.filter { it.fact.uses.any { use -> use.mode != Access.WRITE } }
                .groupBy { it.fact.address }
            for (output in endpoints) {
                val address = output.fact.address as? Address.Color ?: continue
                if (address.location !in 0 until pipeline.outputs || address.index != 0) continue
                val attachment = locations[address.location]?.singleOrNull()?.attachment ?: continue
                producers.getOrPut(attachment) { mutableListOf() }.add(output)
            }
        }
        for (entries in writes.values) {
            ProgressManager.checkCanceled()
            val write = entries.singleOrNull() ?: continue
            val view = views[write.view]?.singleOrNull() ?: continue
            val producer = producers[view.index]?.singleOrNull() ?: continue
            val set = sets[write.set]?.singleOrNull() ?: continue
            val key = pipeline(file.root, set.pipeline)
            if (pipelines[key]?.singleOrNull()?.name != set.pipeline) continue
            val address = Address.Vulkan(set.set, write.binding, 0)
            val consumer = readers[key]?.get(address)?.singleOrNull() ?: continue
            val evidence = Evidence(Origin.INFERENCE, Confidence.PROBABLE, Reason.HOST_BINDING, file.path)
            add(Link(producer, consumer, view.view, evidence, outgoing = true))
        }
    }
}
