package slanglsp.gpu.runtime

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.renderdoc.CaptureAnalysis
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.shaderConfiguration

/** A batch of cold fragments shares one workspace overlay. A cache miss never starts replay. */
@Service(Service.Level.PROJECT)
internal class CaptureGraph(private val project: Project) {
    val inventory = SourceInventory(project)
    private val renamed = ConcurrentHashMap<String, VirtualFile>()

    fun trackRename(file: VirtualFile) {
        renamed[file.path] = file
    }

    suspend fun build(
        paths: Set<String>,
        previous: Map<String, RuntimeFragment>,
        reuseMappings: Boolean = true,
    ): Map<String, RuntimeFragment> = withContext(Dispatchers.IO) {
        val registry = project.service<CaptureRegistry>()
        if (!ProjectTrust.isTrusted(project)) return@withContext emptyMap()
        val state = registry.state
        val revision = registry.changes.value
        val captures = linkedMapOf<String, CaptureMetadata>()
        for (path in paths) {
            ensureActive()
            if (path in state.disabled) continue
            val digest = state.captures[path] ?: continue
            val capture = try {
                service<CaptureAnalysis>().cached(Path.of(path)) ?: continue
            } catch (_: IOException) {
                continue
            } catch (_: InvalidPathException) {
                continue
            }
            if (capture.metadata.sha256 == digest) captures[path] = capture.metadata
        }
        if (captures.isEmpty()) return@withContext emptyMap()
        // A PSI commit can race a document overlay read. Retry the source snapshot, never replay.
        repeat(3) {
            val graph = snapshot(captures, state, registry, previous, reuseMappings)
            if (registry.changes.value != revision || !ProjectTrust.isTrusted(project)) return@withContext emptyMap()
            if (graph != null) return@withContext graph
        }
        emptyMap()
    }

    private suspend fun snapshot(
        captures: Map<String, CaptureMetadata>,
        state: CaptureRegistry.State,
        registry: CaptureRegistry,
        previous: Map<String, RuntimeFragment>,
        reuseMappings: Boolean,
    ): Map<String, RuntimeFragment>? = withContext(Dispatchers.Default) {
        val changes = project.service<ProjectSlangChanges>()
        val before = changes.projectRevision()
        val configuration = project.shaderConfiguration()
        val keys = captures.mapValues { (path, metadata) ->
            previous[path]?.takeIf {
                it.digest == metadata.sha256 && it.refresh == (registry.refreshes[path] ?: 0L)
            }?.versions?.history?.sourceKeys ?: SourceKeys(metadata.analysis)
        }
        val selection = withContext(Dispatchers.IO) { inventory.selectKeys(keys) } ?: return@withContext null
        val runtime = selection.sources
        renamed.entries.removeIf { !it.value.isValid }
        val workspace = ShaderWorkspace(
            emptyMap(), configuration, selection.artifacts, runtime.values.map { it.source }, selection.builds,
            SourceRoots(state.recordedRoot, state.localRoot),
            renamed.mapNotNull { (path, file) ->
                if (runtime[file.path]?.file == file) path to file.path else null
            }.toMap(),
        )
        val graph = captures.mapValues { (path, metadata) ->
            ensureActive()
            val candidates = selection.candidates.getValue(path)
            val refresh = registry.refreshes[path] ?: 0L
            val prior = previous[path]?.takeIf { it.digest == metadata.sha256 && refresh == it.refresh }
            if (reuseMappings && prior != null && prior.candidates == candidates) return@mapValues prior
            val history = prior?.versions?.history ?: CaptureHistory(metadata, keys.getValue(path))
            ensureActive()
            val mapping = prior?.versions?.takeIf { reuseMappings }
            val versions = ResourceVersions(history, workspace, state.configurations[path].orEmpty(), mapping)
            ensureActive()
            runtimeFragment(path, refresh, versions, runtime, candidates, prior.takeIf { reuseMappings })
        }
        if (project.shaderConfiguration() != configuration) return@withContext null
        ensureActive()
        graph.takeIf { before == changes.projectRevision() && selection.revision == inventory.revision }
    }
}
