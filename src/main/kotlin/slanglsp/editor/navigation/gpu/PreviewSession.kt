package slanglsp.editor.navigation.gpu

import com.intellij.execution.process.ProcessIOExecutorService
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.awt.image.BufferedImage
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.captureText
import slanglsp.analysis.sourceDigest
import slanglsp.compiler.Compiler
import slanglsp.gpu.runtime.PreviewCompiler
import slanglsp.gpu.runtime.PreviewToolchain
import slanglsp.gpu.runtime.ShaderBuild
import slanglsp.gpu.runtime.compilePreview
import slanglsp.gpu.runtime.previewToolchain
import slanglsp.renderdoc.GpuPreferences
import slanglsp.renderdoc.RenderDocOperation
import slanglsp.renderdoc.RenderDocRuntime
import slanglsp.renderdoc.ShaderReplacement
import slanglsp.renderdoc.TexturePreviews
import slanglsp.settings.project.ProjectSettings

internal class PreviewResult(
    val target: PreviewTarget,
    val modified: Boolean,
    val images: List<BufferedImage> = emptyList(),
    val values: List<String> = emptyList(),
)

internal class PreviewInputs(files: Map<String, VirtualFile>) {
    private val manager = FileDocumentManager.getInstance()
    private val revisions = files.mapValues { (_, file) ->
        Triple(file, file.modificationStamp, manager.getCachedDocument(file)?.modificationStamp)
    }

    fun current() = revisions.all { (path, revision) ->
        val (file, stamp, document) = revision
        file.isValid && file.path == path && file.modificationStamp == stamp &&
            manager.getCachedDocument(file)?.modificationStamp == document
    }
}

/** Confined to the EDT. Only a completed result for this exact target may supply its baseline. */
internal class PreviewSession(private val project: Project) : AutoCloseable {
    private var generation = 0L
    private var job: Job? = null
    private var baseline: PreviewResult? = null
    private val compilation = PreviewCompilation(project)

    fun cancel(clear: Boolean = false) {
        generation++
        job?.cancel()
        if (clear) baseline = null
    }

    fun refresh(
        selected: PreviewTarget, live: Boolean, edit: Boolean,
        valid: () -> Boolean, publish: (PreviewResult) -> Unit, failed: (IOException) -> Unit,
    ) {
        cancel(baseline?.target !== selected)
        val ticket = generation
        val prior = baseline
        fun current() = ticket == generation && !project.isDisposed && ProjectTrust.isTrusted(project) && valid()
        job = project.service<InspectionTasks>().observe {
            try {
                if (edit) delay(350.milliseconds)
                if (!current()) return@observe
                val inputs = if (live) {
                    val files = selected.choice.fragment.previewFiles
                    val paths = selected.build.inputs.keys + selected.downstream?.inputs.orEmpty().keys
                    PreviewInputs(paths.associateWith { files[it] ?: throw IOException() })
                } else null
                fun validate() {
                    if (inputs?.current() == false) throw IOException()
                }
                val change = if (live) compilation.changes(selected) else null
                ensureActive()
                if (!current()) return@observe
                validate()
                val output = selected.output
                val result = if (output.resource?.kind == "Buffer") {
                    val first = prior?.values?.firstOrNull() ?: output.sample(project)
                    if (!current()) return@observe
                    validate()
                    val second = if (change == null) first else output.sample(project, change)
                    PreviewResult(selected, change != null, values = listOf(first, second))
                } else {
                    val request = output.imageRequest(true)
                    suspend fun load(replacement: ShaderReplacement?) = project.service<TexturePreviews>().preview(
                        output.site.path, output.fragment.digest, RenderDocOperation.Images(listOf(request), replacement),
                    ).single().image ?: throw IOException()
                    val first = prior?.images?.firstOrNull() ?: load(null)
                    if (!current()) return@observe
                    validate()
                    val second = if (change == null) first else load(change)
                    if (first.width != second.width || first.height != second.height) throw IOException()
                    PreviewResult(selected, change != null, images = listOf(first, second))
                }
                ensureActive()
                if (current()) {
                    validate()
                    baseline = result
                    publish(result)
                }
            } catch (error: IOException) {
                ensureActive()
                if (current()) failed(error)
            }
        }
    }

    override fun close() {
        cancel(clear = true)
        compilation.close()
    }
}

private class PreviewCompilation(private val project: Project) : AutoCloseable {
    private data class Key(val recipe: ShaderBuild, val compiler: PreviewToolchain, val revisions: Map<String, String>)
    private class Input(val file: VirtualFile, val stamp: Long, val overlay: Long?, val text: String, val digest: String)
    private var inputs = emptyMap<String, Input>()
    private val cache = linkedMapOf<Key, String>()
    private var worker: PreviewCompiler? = null

    suspend fun changes(target: PreviewTarget): ShaderReplacement? {
        val recipes = listOfNotNull(target.build, target.downstream)
        val previous = inputs
        val snapshot = withContext(Dispatchers.IO) {
            val result = hashMapOf<String, Input>()
            val manager = FileDocumentManager.getInstance()
            for (recipe in recipes) {
                var remaining = 32_000_000L
                for (path in recipe.inputs.keys) {
                    ensureActive()
                    val file = target.choice.fragment.previewFiles[path]?.takeIf { it.isValid && it.path == path }
                        ?: throw IOException()
                    val stamp = file.modificationStamp
                    val overlay = readAction { manager.getCachedDocument(file)?.let { it.modificationStamp to it.immutableCharSequence } }
                    remaining -= overlay?.second?.length?.toLong() ?: file.length
                    if (remaining < 0) throw IOException()
                    if (path in result) continue
                    result[path] = previous[path]?.takeIf {
                        it.file == file && it.stamp == stamp && it.overlay == overlay?.first
                    } ?: run {
                        val text = captureText(overlay?.second?.toString() ?: file.contentsToByteArray().toString(file.charset))
                        Input(file, stamp, overlay?.first, text, sourceDigest(text))
                    }
                }
            }
            result
        }
        inputs = snapshot
        val changes = recipes.mapNotNull { recipe ->
            val revisions = recipe.inputs.mapValues { snapshot.getValue(it.key).digest }
            if (revisions == recipe.inputs) return@mapNotNull null
            val toolchain = withContext(Dispatchers.IO) {
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                previewToolchain(Compiler.executable(project, settings))
            }
            val compiler = worker ?: PreviewCompiler(
                service<RenderDocRuntime>().installation(service<GpuPreferences>().state.settings()).host,
            ).also { worker = it }
            val key = Key(recipe, toolchain, revisions)
            val code = cache[key] ?: runInterruptible(Dispatchers.IO) {
                if (!ProjectTrust.isTrusted(project)) throw IOException()
                val texts = recipe.inputs.mapValues { snapshot.getValue(it.key).text }
                val result = compilePreview(toolchain.executable, recipe, texts, compiler)
                if (previewToolchain(toolchain.executable) != toolchain) throw IOException()
                result
            }.also {
                cache[key] = it
                if (cache.size > 4) cache.remove(cache.keys.first())
            }
            val event = if (recipe === target.build) target.choice.event.id else target.output.event.id
            ShaderReplacement(event, if (recipe.stage == "compute") "Compute" else "Pixel", recipe.binary, code)
        }
        return changes.firstOrNull()?.copy(additional = changes.drop(1))
    }

    override fun close() {
        inputs = emptyMap()
        cache.clear()
        worker?.let { ProcessIOExecutorService.INSTANCE.execute(it::close) }
    }
}
