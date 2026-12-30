package slanglsp.gpu.runtime

import com.intellij.openapi.progress.ProgressManager
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import slanglsp.gpu.model.Confidence
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.ResourceAccess

/** Source confidence belongs to a workspace revision. Recorded accesses survive source edits. */
internal data class RuntimeConnection(
    private val recorded: RecordedConnection,
    val confidence: Confidence,
    val current: Boolean,
) {
    val version get() = recorded.version
    val access get() = recorded.access
    val consumer get() = recorded.consumer
    val synchronizedBytes get() = recorded.synchronizedBytes
}

internal class ResourceVersions(
    val history: CaptureHistory,
    workspace: ShaderWorkspace,
    configuration: String,
    previous: ResourceVersions? = null,
) {
    constructor(capture: CaptureMetadata, workspace: ShaderWorkspace, configuration: String) :
        this(CaptureHistory(capture), workspace, configuration)

    val capture = history.capture
    val byResource = history.byResource
    private val revision = workspace.revision
    private val recorded = configuration
    private val mappings: PersistentMap<String, ShaderMapping>
    private val subscribers: PersistentMap<String, PersistentSet<String>>
    val matches: PersistentMap<String, ShaderResolution>
    private val identity = Any()
    private val predecessor = previous?.takeIf { it.history === history }?.identity
    private val changed = hashSetOf<String>()

    init {
        val shaders = capture.analysis.shaders
        val old = previous?.takeIf { it.history === history }
        val candidates = hashSetOf<String>()
        val incremental = old != null && old.recorded == configuration && revision.changes(old.revision) { input ->
            candidates.addAll(old.subscribers[input].orEmpty())
        }
        val next = (old?.mappings ?: persistentHashMapOf()).builder()
        val resolutions = (old?.matches ?: persistentHashMapOf()).builder()
        val users = (old?.subscribers ?: persistentHashMapOf()).builder()
        for (key in if (incremental) candidates else shaders.keys) {
            ProgressManager.checkCanceled()
            val module = shaders.getValue(key)
            val before = old?.mappings?.get(key)
            val mapping = workspace.mapping(module, configuration, before)
            if (mapping === before) continue
            if (old != null) changed.add(key)
            next[key] = mapping
            resolutions[key] = mapping.resolution
            fun subscribe(name: String) {
                users[name] = (users[name] ?: persistentHashSetOf()).adding(key)
            }
            if (before == null) {
                if (module.binary.isNotEmpty()) subscribe("binary:${module.binary}")
                for (source in module.sources) subscribe("source:${source.digest}")
            }
            for (path in before?.inputs.orEmpty().keys) {
                if (path in mapping.inputs) continue
                val name = "path:$path"
                val remaining = users.getValue(name).removing(key)
                if (remaining.isEmpty()) users.remove(name) else users[name] = remaining
            }
            for (path in mapping.inputs.keys) if (path !in before?.inputs.orEmpty()) subscribe("path:$path")
        }
        mappings = next.build()
        subscribers = users.build()
        matches = resolutions.build()
    }
    val connections = object : AbstractList<RuntimeConnection>() {
        override val size = history.connections.size
        override fun get(index: Int) = resolve(history.connections[index])
    }

    private fun resolve(edge: RecordedConnection): RuntimeConnection {
        val writer = matches[edge.version.writer?.access?.shader]
        val reader = matches[edge.access.shader]
        val current = writer?.current == true && reader?.current == true
        val weakest = minOf(writer?.confidence ?: Confidence.UNKNOWN, reader?.confidence ?: Confidence.UNKNOWN)
        val confidence = if (edge.exactAccess && current) weakest else minOf(weakest, Confidence.PROBABLE)
        return RuntimeConnection(edge, confidence, current)
    }

    /** A verified artifact can support a binary comparison, never a source destination. */
    fun verifiedMatch(key: String) = matches[key]?.verified

    fun changedShaders(previous: ResourceVersions): Set<String> =
        if (predecessor === previous.identity) changed else matches.keys.filterTo(hashSetOf()) { matches[it] !== previous.matches[it] }

    /** A changed endpoint also invalidates the routes displayed at the other end of a connection. */
    fun affectedSources(previous: ResourceVersions): Set<String> {
        require(history === previous.history)
        val changed = changedShaders(previous)
        if (changed.isEmpty()) return emptySet()
        val affected = changed.toMutableSet()
        for (id in changed) {
            affected.addAll(history.observations.stageInterfaces.consumers(id))
            affected.addAll(history.observations.pipelineDescriptors.peers(id))
        }
        val edges = history.connections
        history.observations.forEachRun(changed) { start, _ ->
            val writer = checkNotNull(edges.version(start).writer).access.shader
            val reader = edges.access(start).shader
            if (writer in changed) affected.add(reader)
            if (reader in changed) affected.add(writer)
        }
        return buildSet {
            for (id in affected) {
                addAll(previous.matches[id]?.revisions.orEmpty().keys)
                addAll(matches[id]?.revisions.orEmpty().keys)
            }
        }
    }

    fun versions(resource: String) = history.versions(resource)

    fun reachingBefore(access: ResourceAccess, event: Long) = history.reachingBefore(access, event)

    fun uniqueBefore(access: ResourceAccess, event: Long) = history.uniqueBefore(access, event)
}
