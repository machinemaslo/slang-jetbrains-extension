package slanglsp.build.validation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.PowerSaveMode
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiManager
import java.io.IOException
import java.nio.file.InvalidPathException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.engine.CompilerOperation
import slanglsp.build.engine.CompilerPriority
import slanglsp.build.engine.ShaderInputs
import slanglsp.compiler.Compiler
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.language.ModuleDirectives
import slanglsp.settings.project.ProjectSettings

/** Frontend checks follow source settings, independently of target validation and artifact generation. */
@Service(Service.Level.PROJECT)
internal class SourceDiagnostics(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private class Pending(val document: Document, val stamp: Long, val path: String) {
        var job: Job? = null
        @Volatile var dependencies: Map<VirtualFile, Long> = emptyMap()
        var structure: Long? = null
        @Volatile var issues: List<ShaderDiagnostic>? = null
    }

    private val settings = ProjectSettings.getInstance(project)
    private val editors = FileEditorManager.getInstance(project)
    private val documents = FileDocumentManager.getInstance()
    private val pending = ConcurrentHashMap<VirtualFile, Pending>()
    private val edits = AtomicLong()

    init {
        val sources = service<LocalSourceChanges>()
        sources.onEditOrDiscard(this) { file ->
            edits.incrementAndGet()
            for ((target, entry) in pending) {
                if (file != target && file in entry.dependencies) changed(target, force = true)
            }
        }
        sources.onChange(this) { file ->
            if (file == null) clear() else if (editors.isFileOpen(file)) changed(file)
        }
        settings.onChange(this) { clear() }
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (!source.isFileOpen(file)) pending.remove(file)?.job?.cancel()
            }
        })
    }

    fun issues(file: VirtualFile): List<ShaderDiagnostic>? {
        val entry = pending[file] ?: return null
        return entry.issues?.takeIf {
            current(file, entry) && (entry.structure == null ||
                entry.structure == VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount &&
                entry.dependencies.all { (dependency, stamp) -> dependency.isValid && dependency.modificationStamp == stamp })
        }
    }

    private fun current(file: VirtualFile, entry: Pending): Boolean =
        pending[file] === entry && file.isValid && file.path == entry.path && documents.getCachedDocument(file) === entry.document &&
            entry.document.modificationStamp == entry.stamp && !PowerSaveMode.isEnabled() && ProjectTrust.isTrusted(project)

    private fun changed(file: VirtualFile, force: Boolean = false, retry: Boolean = true) {
        val document = documents.getCachedDocument(file) ?: return
        if (!force && pending[file]?.let { current(file, it) } == true) return
        val entry = Pending(document, document.modificationStamp, file.path)
        val previous = pending.put(file, entry)
        entry.dependencies = previous?.dependencies.orEmpty()
        previous?.job?.cancel()
        entry.job = scope.launch(Dispatchers.IO) {
            delay(settings.state.shaderBuilds.sourceDelayMillis.milliseconds)
            val text = readAction {
                if (!current(file, entry) || !file.name.endsWith(".slang", true) || file.canonicalPath != file.path ||
                    document.textLength > 1024 * 1024
                ) return@readAction null
                document.text
            } ?: return@launch
            val path = file.toNioPath()
            val config = settings.sourceAnalysisSettings()
            val local = config.predefinedMacros.isEmpty() && isStandaloneSlangSource(file, text)
            val revision = edits.get()
            val vfs = VirtualFileManager.getInstance()
            val disk = vfs.modificationCount
            val structure = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
            val issues = try {
                coroutineToIndicator {
                    // An implementation must be compiled through its owning primary module.
                    if (!local && ModuleDirectives.header(text)?.primary == false) return@coroutineToIndicator null
                    val compiler = Compiler.forProject(project, path, config, searchPathSnapshot = if (local) emptyList() else null)
                    val inputs = ShaderInputs(
                        file, compiler.searchPaths, path.parent, if (local) setOf(file) else null, compiler.macros.isNotEmpty(),
                    )
                    val reply = project.service<ShaderCompiler>().worker.compile(
                        compiler.executable, compiler.arguments(compiler.searchPaths) + listOf("--", path.toString()),
                        inputs.snapshots + (path to text), operation = CompilerOperation.CHECK, priority = CompilerPriority.LIVE,
                    )
                    if (local && (reply.reads != setOf(path) || reply.misses.isNotEmpty())) return@coroutineToIndicator null
                    val result = inputs.result(reply)
                    if (local) {
                        entry.dependencies = emptyMap()
                    } else {
                        entry.dependencies = (result.inputs - file).associateWith { it.modificationStamp }
                        entry.structure = structure
                    }
                    if (result.unavailable || !result.completeInputs || result.diagnostics.any { it.file != file }) {
                        return@coroutineToIndicator null
                    }
                    result.diagnostics
                }
            } catch (_: IOException) {
                null
            } catch (_: InvalidPathException) {
                null
            } ?: return@launch
            withContext(Dispatchers.EDT) {
                ensureActive()
                if (!current(file, entry) || !editors.isFileOpen(file)) return@withContext
                val inputsChanged = edits.get() != revision || vfs.modificationCount != disk ||
                    VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount != structure
                if (!local && inputsChanged) {
                    // A header can change before the first reply tells us which files to watch.
                    if (retry) changed(file, force = true, retry = false)
                    return@withContext
                }
                entry.issues = issues
                val psi = PsiManager.getInstance(project).findFile(file) ?: return@withContext
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@SourceDiagnostics)
            }
        }
    }

    private fun clear() {
        pending.values.forEach { it.job?.cancel() }
        pending.clear()
    }

    override fun dispose() = clear()
}
