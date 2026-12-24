package slanglsp.gpu.connections

import com.intellij.openapi.progress.ProgressManager
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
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

private fun hostGroup(root: String, path: String) = "$root\u0000${path.substringBeforeLast('/', "")}"

private class Source(val path: String, val root: String, val facts: List<ResourceFact>) {
    val shaders = facts.filterIsInstance<ShaderFact>().map { Endpoint(path, it, root) }
    val offsets = buildMap {
        for (site in shaders) {
            put(site.fact.offset, site)
            for (use in site.fact.uses) put(use.offset, site)
        }
    }
    val trace = facts.filterIsInstance<TraceFact>()
    val host = facts.filterIsInstance<HostFact>()
    val candidate = if (shaders.isEmpty()) null else PipelineKey(root, path.substringAfterLast('/').substringBefore('.').lowercase())
    val pipelines = host.filterIsInstance<Pipeline>().map { pipeline(root, it.name) }.toSet()
    fun relative(row: TraceFact) = path.substring(0, path.lastIndexOf('/') + 1) + row.path

    fun sameInterface(other: Source): Boolean = shaders.isNotEmpty() && shaders.size == other.shaders.size &&
        shaders.indices.all { i ->
            val old = shaders[i]
            val next = other.shaders[i]
            old.key == next.key && old.fact.address == next.fact.address &&
                old.fact.uses.map { it.mode }.toSet() == next.fact.uses.map { it.mode }.toSet()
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
    private val edges: PersistentMap<String, Map<Int, Set<Link>>>
    val linkedPaths: Set<String> get() = edges.keys
    val affected: Set<String>
    val joins: Int

    fun targets(path: String): Map<Int, Set<Link>> = edges[path].orEmpty()

    private fun declarations(path: String): List<Endpoint> = sources[path]?.shaders.orEmpty()

    fun declaration(path: String, offset: Int) = sources[path]?.offsets?.get(offset)

    fun incident(path: String, root: String): Set<String> = buildSet {
        add(path)
        val key = PipelineKey(root, path.substringAfterLast('/').substringBefore('.').lowercase())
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
            if (file.trace.isNotEmpty()) dirty.add(file.path)
            for (row in file.trace) references.membership(file.relative(row), file.path, add)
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
            val file = index[path].orEmpty()
            val bucket = file[offset].orEmpty()
            val rows = if (add) bucket + link else bucket - link
            val result = if (rows.isEmpty()) file - offset else file + (offset to rows)
            if (result.isEmpty()) index.remove(path) else index[path] = result
            changed.add(path)
        }
        fun current(site: Endpoint) = declarations(site.path).single { it.key == site.key }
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
            val site = declarations(file.relative(row)).singleOrNull {
                it.root == file.root && it.fact.entry == row.entry && it.fact.stage == "fragment" &&
                    it.fact.digest == row.digest && it.fact.address == row.address
            } ?: continue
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
        fun sites(key: PipelineKey): List<Endpoint> {
            val path = candidates[key]?.singleOrNull() ?: return emptyList()
            return declarations(path)
        }
        for ((key, entries) in pipelines) {
            val pipeline = entries.singleOrNull() ?: continue
            for (output in sites(key)) {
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
            val consumer = sites(key).singleOrNull {
                it.fact.address == address && it.fact.uses.any { use -> use.mode != Access.WRITE }
            } ?: continue
            val evidence = Evidence(Origin.INFERENCE, Confidence.PROBABLE, Reason.HOST_BINDING, file.path)
            add(Link(producer, consumer, view.view, evidence, outgoing = true))
        }
    }
}
