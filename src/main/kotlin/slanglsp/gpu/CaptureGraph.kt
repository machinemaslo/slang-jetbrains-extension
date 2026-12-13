package slanglsp.gpu

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.IOException
import java.nio.file.Path
import java.util.HexFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sha256
import slanglsp.language.SlangFileType
import slanglsp.renderdoc.CaptureAnalysis
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.shaderConfiguration

private val binaryExtensions = setOf("spv", "dxil", "dxbc", "cso")

/** A batch of cold fragments shares one workspace overlay. A cache miss never starts replay. */
@Service(Service.Level.PROJECT)
internal class CaptureGraph(private val project: Project) {
    private data class Input(
        val path: String,
        val stamp: Pair<Long, Long?>,
        val source: RuntimeSource? = null,
        val binary: String? = null,
    )

    private val inputs = WeightedCache<VirtualFile, Input>(64L * 1024 * 1024, 4096)

    suspend fun resolve(path: String): ResourceVersions? = build(setOf(path))[path]?.versions

    suspend fun build(paths: Set<String>): Map<String, RuntimeFragment> = withContext(Dispatchers.IO) {
        val registry = project.service<CaptureRegistry>()
        val state = registry.state
        val captures = linkedMapOf<String, CaptureMetadata>()
        for (path in paths) {
            val digest = state.captures[path] ?: continue
            val capture = try {
                service<CaptureAnalysis>().cached(Path.of(path)) ?: continue
            } catch (_: IOException) {
                continue
            } catch (_: java.nio.file.InvalidPathException) {
                continue
            }
            if (capture.metadata.sha256 == digest) captures[path] = capture.metadata
        }
        if (captures.isEmpty()) return@withContext emptyMap()
        // A PSI commit can race a document overlay read. Retry the source snapshot, never replay.
        repeat(3) {
            val graph = snapshot(captures, state, registry)
            if (registry.state != state) return@withContext emptyMap()
            if (graph != null) return@withContext graph
        }
        emptyMap()
    }

    private suspend fun snapshot(
        captures: Map<String, CaptureMetadata>,
        state: CaptureRegistry.State,
        registry: CaptureRegistry,
    ): Map<String, RuntimeFragment>? = withContext(Dispatchers.IO) {
        val changes = project.service<ProjectSlangChanges>()
        val before = changes.projectRevision()
        val configuration = project.shaderConfiguration()
        val extensions = captures.values.flatMap { it.analysis.shaders.values }.flatMap { shader ->
            shader.sources.map { it.path.substringAfterLast('.', "") }
        }.filter { it.length in 1..16 && it.all(Char::isLetterOrDigit) }.take(32).toSet()
        val files = smartReadAction(project) {
            val scope = GlobalSearchScope.projectScope(project)
            val sources = FileTypeIndex.getFiles(SlangFileType, scope).toMutableSet()
            for (extension in extensions + binaryExtensions) {
                sources.addAll(FilenameIndex.getAllFilesByExt(project, extension, scope))
            }
            sources
        }
        val runtime = hashMapOf<String, RuntimeSource>()
        val binaries = hashMapOf<String, String>()
        val stamps = hashMapOf<VirtualFile, Pair<Long, Long?>>()
        val documents = FileDocumentManager.getInstance()
        fun stamp(file: VirtualFile) = file.modificationStamp to documents.getCachedDocument(file)?.modificationStamp
        var budget = 128L * 1024 * 1024
        for (file in files) {
            ensureActive()
            if (!file.isValid || file.length > 16 * 1024 * 1024) return@withContext null
            budget -= file.length
            if (budget < 0) return@withContext null
            val (revision, overlay) = readAction {
                stamp(file) to documents.getCachedDocument(file)?.immutableCharSequence
            }
            stamps[file] = revision
            val path = file.path
            try {
                val input = inputs.getCurrent(file) { it.stamp == revision && it.path == path } ?: run {
                    if (file.extension in binaryExtensions) {
                        val digest = HexFormat.of().formatHex(sha256(file.contentsToByteArray()))
                        Input(path, revision, binary = digest)
                    } else {
                        val text = overlay?.toString() ?: file.contentsToByteArray().toString(file.charset)
                        val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n")
                        Input(path, revision, RuntimeSource(file, ShaderSource(path, normalized)))
                    }.also { inputs.put(file, it, 512L + (it.source?.source?.text?.length ?: 0) * 24L) }
                }
                input.source?.let { runtime[path] = it }
                input.binary?.let { binaries[path] = it }
            } catch (_: IOException) {
                return@withContext null
            }
        }
        val workspace = ShaderWorkspace(emptyMap(), configuration, binaries, runtime.values.map { it.source })
        val graph = captures.mapValues { (path, metadata) ->
            ensureActive()
            val versions = ResourceVersions(metadata, workspace, state.configurations[path].orEmpty())
            runtimeFragment(path, registry.refreshes[path] ?: 0L, metadata, versions, runtime)
        }
        if (project.shaderConfiguration() != configuration) return@withContext null
        readAction {
            graph.takeIf {
                before == changes.projectRevision() && stamps.all { (file, old) -> file.isValid && old == stamp(file) }
            }
        }
    }
}
