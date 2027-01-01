package slanglsp.build

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.HexFormat
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.sha256
import slanglsp.build.engine.OutputChecks
import slanglsp.build.engine.compileShader
import slanglsp.build.engine.outputChecks
import slanglsp.build.targets.shaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.compiler.Compiler
import slanglsp.gpu.runtime.PreviewToolchain
import slanglsp.gpu.runtime.previewToolchain
import slanglsp.gpu.validation.hasPipelineDecoder
import slanglsp.gpu.validation.pipelineFile
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

private fun dependencyPath(project: Project): Path =
    PathManager.getSystemDir().resolve("slang/dependencies/${dependencyDigest(project.locationHash)}-v1")

/** Called on the IO dispatcher before creating the project service. */
internal fun hasStoredDependencies(project: Project): Boolean = Files.isRegularFile(dependencyPath(project))

/** Share the process budget between manual builds and background validation. */
@Service(Service.Level.PROJECT)
internal class ShaderCompiler(private val project: Project, scope: CoroutineScope) : Disposable {
    private val permits = Semaphore(2)
    private val settings = ProjectSettings.getInstance(project)
    private val roots = ProjectRootModificationTracker.getInstance(project)
    private val dependencies = linkedMapOf<CompilerEntry, Checked>()
    private val reverse = mutableMapOf<VirtualFile, MutableSet<CompilerEntry>>()
    private val watched = TreeMap<String, MutableSet<CompilerEntry>>(String.CASE_INSENSITIVE_ORDER)
    private val storage = CompilerDependencyStore(dependencyPath(project))
    private val revision = AtomicLong()
    val dependencyRevision: Long get() = revision.get()
    private val writes = Mutex()
    private val restoration: Job

    init {
        service<LocalSourceChanges>().onBufferInvalidation(this) { file ->
            synchronized(dependencies) {
                if (file != null) changed(file) else {
                    for (checked in dependencies.values) checked.invalidate()
                }
            }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    synchronized(dependencies) {
                        if (dependencies.isEmpty()) return
                        for (event in events) {
                            if (event is VFileContentChangeEvent) {
                                changed(event.file)
                                for (entry in watched[event.path].orEmpty()) {
                                    val checked = dependencies[entry] ?: continue
                                    if (checked.tools.any { it.equals(event.path, ignoreCase = true) }) checked.invalidate()
                                }
                                continue
                            }
                            val directory = event.file?.isDirectory == true
                            if (event is VFileMoveEvent) invalidate(event.oldPath, directory)
                            if (event is VFilePropertyChangeEvent && event.isRename) invalidate(event.oldPath, directory)
                            invalidate(event.path, directory || event is VFileDeleteEvent)
                        }
                    }
                }
            },
        )
        restoration = scope.launch(Dispatchers.IO) {
            if (!ProjectTrust.isTrusted(project)) return@launch
            val records = writes.withLock { storage.snapshot() }
            if (records.isEmpty()) return@launch
            smartReadAction(project) {}
            for (record in records.asReversed()) {
                ensureActive()
                if (!ProjectTrust.isTrusted(project)) break
                try {
                    restore(record)
                } catch (_: IOException) {
                    // Compiler discovery or a cached path may no longer be available.
                } catch (_: InvalidPathException) {
                    // Ignore incompatible cached paths.
                }
            }
        }
    }

    suspend fun awaitDependencies() = restoration.join()

    override fun dispose() = Unit

    private data class Key(
        val entry: CompilerEntry,
        val settings: SourceAnalysisSettings,
        val compiler: PreviewToolchain,
        val paths: List<Path>,
        val contentRoots: List<String>,
        val roots: Long,
        val reflect: Boolean,
        val checks: OutputChecks,
    ) {
        fun environment(search: String) =
            dependencyDigest(listOf(settings, compiler.toString(), contentRoots, paths.map(Path::toString), search))
    }

    private class Checked(
        val key: Key,
        val target: ShaderTarget,
        val files: Set<VirtualFile>,
        val inputs: Map<VirtualFile, String>?,
        val search: DependencySearch?,
        val searchRevision: String?,
        val result: ShaderResult?,
    ) {
        var verified = searchRevision != null && inputs != null
        val evidence = if (inputs != null && searchRevision != null && result?.shaderInterface != null) {
            CompilationEvidence(
                key.entry, key.settings, key.compiler, inputs, result.shaderInterface, result.downstream, key.checks.tools,
            )
        } else null

        val tools = buildList {
            for (tool in key.checks.tools.values) add(tool.path)
            key.checks.prelude?.let(::add)
            add(key.compiler.executable)
            add(key.compiler.executable.resolveSibling(System.mapLibraryName("slang-compiler")))
            result?.downstream?.let {
                add(it.path)
                it.validatorPath?.let(::add)
            }
        }.map { it.toString().replace('\\', '/') }
        val paths = buildList {
            addAll(tools)
            files.mapTo(this) { it.path }
            addAll(search?.paths.orEmpty())
        }
    }

    private fun Checked.invalidate() {
        if (!verified) return
        verified = false
        revision.incrementAndGet()
        if (evidence != null) project.getServiceIfCreated(ShaderValidation::class.java)?.refreshDiagnostics()
    }

    /** No disk reads or process launches during publication. A report alone cannot prove freshness. */
    fun currentEvidence(target: ShaderTarget, variant: ShaderVariant, result: ShaderResult): CompilationEvidence? {
        val artifact = result.shaderInterface ?: return null
        if (!result.success || !result.completeInputs || !target.file.isValid) return null
        val recipe = effectiveVariant(project, target, variant)
        val entry = CompilerEntry(target.file.path, target.entry, target.stage, recipe)
        val checked = synchronized(dependencies) {
            dependencies[entry]?.takeIf { it.verified && it.result?.shaderInterface === artifact }
        } ?: return null
        val key = checked.key
        if (checked.target.file != target.file || key.roots != roots.modificationCount ||
            key.settings != settings.sourceAnalysisSettings(recipe)
        ) return null
        return checked.evidence
    }

    private fun invalidate(path: String, directory: Boolean) {
        for (entry in watched[path].orEmpty()) dependencies[entry]?.invalidate()
        if (!directory) return
        val prefix = "$path/"
        for ((name, entries) in watched.tailMap(prefix)) {
            if (!name.startsWith(prefix, ignoreCase = true)) break
            for (entry in entries) dependencies[entry]?.invalidate()
        }
    }

    private fun changed(file: VirtualFile) {
        for (entry in reverse[file].orEmpty()) dependencies[entry]?.invalidate()
    }

    private fun stamp(file: VirtualFile): Long =
        FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp ?: file.modificationStamp

    /** Compiler depfiles cover macro-generated includes the source index cannot resolve. */
    fun consumers(file: VirtualFile): Set<VirtualFile> = matching(file, null, scheduling = false)

    fun consumers(file: VirtualFile, variant: ShaderVariant): Set<VirtualFile> = matching(file, variant, scheduling = false)

    /** Edits, deletions and new shadowing files still need to schedule the previous translation unit. */
    fun schedulingConsumers(file: VirtualFile, variant: ShaderVariant? = null): Set<VirtualFile> =
        matching(file, variant, scheduling = true)

    private fun matching(file: VirtualFile, variant: ShaderVariant?, scheduling: Boolean): Set<VirtualFile> {
        val candidates = synchronized(dependencies) {
            val entries = if (scheduling && file.isValid) {
                reverse[file].orEmpty() + watched[file.path].orEmpty()
            } else reverse[file]
            entries?.mapNotNull { entry ->
                dependencies[entry]?.takeIf {
                    it.target.file != file && (scheduling || it.verified)
                }
            } ?: return emptySet()
        }
        if (candidates.isEmpty() || !ProjectTrust.isTrusted(project)) return emptySet()
        val state = settings.state
        val builds = state.shaderBuilds
        val configured = if (scheduling && variant == null && builds.validation == ValidationMode.SAVE_ALL) {
            builds.variants.toHashSet()
        } else emptySet()
        val fallback = when {
            variant != null -> null
            configured.isEmpty() -> builds.active
            else -> ShaderVariant().takeIf { it in configured }
        }
        return buildSet {
            for (checked in candidates) {
                val key = checked.key
                val target = checked.target
                if (!target.file.isValid || target.file.path != key.entry.source || roots.modificationCount != key.roots) continue
                val recipe = when {
                    variant != null -> variant
                    key.entry.variant in configured -> effectiveVariant(project, target, key.entry.variant)
                    fallback != null -> effectiveVariant(project, target, fallback)
                    else -> continue
                }
                if (recipe != key.entry.variant || state.sourceAnalysisSettings(recipe) != key.settings) continue
                add(target.file)
            }
        }
    }

    private fun remove(entry: CompilerEntry) {
        val previous = dependencies.remove(entry) ?: return
        if (previous.verified) previous.invalidate() else revision.incrementAndGet()
        for (path in previous.paths) {
            val entries = watched[path] ?: continue
            entries.remove(entry)
            if (entries.isEmpty()) watched.remove(path)
        }
        for (input in previous.files) {
            val entries = reverse[input] ?: continue
            entries.remove(entry)
            if (entries.isEmpty()) reverse.remove(input)
        }
    }

    private fun remember(checked: Checked) = synchronized(dependencies) {
        val entry = checked.key.entry
        remove(entry)
        dependencies[entry] = checked
        for (path in checked.paths) watched.getOrPut(path) { linkedSetOf() }.add(entry)
        for (input in checked.files) {
            reverse.getOrPut(input) { linkedSetOf() }.add(entry)
        }
        if (dependencies.size > 512) remove(dependencies.keys.first())
        revision.incrementAndGet()
    }

    suspend fun compile(target: ShaderTarget, variant: ShaderVariant, validation: Boolean = false): ShaderResult =
        permits.withPermit {
            if (!ProjectTrust.isTrusted(project)) throw IOException(message("build.trust.required"))
            val snapshot = effectiveVariant(project, target, variant).snapshot()
            if (!snapshot.isValid()) throw IOException(message("build.variant.invalid", snapshot.name))
            withContext(Dispatchers.IO) { build(target, snapshot, validation) }
        }

    private suspend fun build(target: ShaderTarget, snapshot: ShaderVariant, validation: Boolean): ShaderResult {
        val revisions = project.service<ProjectSlangChanges>()
        val revision = revisions.projectRevision()
        val structure = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
        val key = key(target, snapshot)
        val cached = synchronized(dependencies) { dependencies[key.entry] }?.takeIf { it.key == key }
        if (validation && cached?.result != null && !cached.result.retryCheck && cached.inputs != null && cached.search != null &&
            synchronized(dependencies) { cached.verified } &&
            cached.result.downstream?.current() != false &&
            cached.inputs == fingerprints(cached.inputs.keys) && cached.searchRevision == cached.search.revision() &&
            revision == revisions.projectRevision() && structure == VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount &&
            key == key(target, snapshot) && ProjectTrust.isTrusted(project)
        ) return cached.result

        val started = FileTime.from(Instant.now())
        val result = compileShader(project, target, snapshot, validation, reflect = key.reflect, checks = key.checks)
        val complete = result.success && result.completeInputs && target.file in result.inputs
        val files = if (complete) result.inputs else result.inputs + cached?.files.orEmpty()
        val inputs = if (complete && files.size <= 512) fingerprints(files, started) else null
        val search = if (cached != null && files == cached.files) cached.search else if (files.size <= 512) {
            dependencySearch(key.paths, target.file.toNioPath(), files.mapTo(hashSetOf()) { it.toNioPath() })
        } else null
        val knownTools = shaderOutput(snapshot.target)?.downstream == null || result.downstream?.predates(started) == true
        val searchRevision = if (inputs != null && knownTools) search?.revision(started) else null
        val checked = if (files.size <= 512) {
            val reusable = if (searchRevision != null) result.copy(output = null, log = result.checkSummary) else null
            Checked(key, target, files, inputs, search, searchRevision, reusable)
        } else null
        val record = if (inputs != null && searchRevision != null && result.downstream == null &&
            files.none(FileDocumentManager.getInstance()::isFileModified)
        ) {
            DependencyRecord(key.entry, key.environment(searchRevision), inputs.mapKeys { it.key.path })
        } else null
        writes.withLock {
            if (!ProjectTrust.isTrusted(project) || revision != revisions.projectRevision() || key != key(target, snapshot) ||
                structure != VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
            ) {
                return result
            }
            currentCoroutineContext().ensureActive()
            if (checked != null) remember(checked) else synchronized(dependencies) { remove(key.entry) }
            storage.replace(key.entry, record)
        }
        return result
    }

    private suspend fun restore(record: DependencyRecord) {
        val entry = record.entry
        if (shaderOutput(entry.variant.target)?.downstream != null) return
        val local = LocalFileSystem.getInstance()
        val files = record.inputs.keys.associate { path ->
            val file = local.findFileByPath(path) ?: return
            file to record.inputs.getValue(path)
        }
        val source = local.findFileByPath(entry.source) ?: return
        val target = ShaderTarget(source, entry.name, entry.stage, 0)
        val key = key(target, entry.variant)
        val structure = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
        val search = dependencySearch(key.paths, source.toNioPath(), files.keys.mapTo(hashSetOf()) { it.toNioPath() }) ?: return
        val searchRevision = search.revision() ?: return
        if (key.entry != entry || key.environment(searchRevision) != record.environment) return
        val stamps = files.keys.associateWith(::stamp)
        if (files != fingerprints(files.keys) || stamps != files.keys.associateWith(::stamp)) return
        writes.withLock {
            currentCoroutineContext().ensureActive()
            if (ProjectTrust.isTrusted(project) && key == key(target, entry.variant) &&
                synchronized(dependencies) { entry !in dependencies } &&
                structure == VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
            ) remember(Checked(key, target, files.keys, files, search, searchRevision, null))
        }
    }

    private suspend fun key(target: ShaderTarget, variant: ShaderVariant): Key {
        val settings = analysisSettings(project, variant)
        val source = target.file.toNioPath()
        val compiler = Compiler.forProject(project, source, settings)
        val reflect = hasPipelineDecoder(variant.target) && pipelineFile(project) != null
        val output = shaderOutput(variant.target) ?: throw IOException(message("build.engine.invalid"))
        return Key(
            CompilerEntry(target.file.path, target.entry, target.stage, variant),
            settings, previewToolchain(compiler.executable),
            compiler.searchPaths.map { source.parent.resolve(it).normalize() }.distinct(),
            readAction { ProjectRootManager.getInstance(project).contentRoots.map { it.url } },
            roots.modificationCount,
            reflect, outputChecks(project, output, reflect, compiler.executable),
        )
    }

    /** Only reuse successful validations for the exact inputs reported by slangc. */
    private suspend fun fingerprints(
        files: Set<VirtualFile>,
        started: FileTime? = null,
    ): Map<VirtualFile, String>? = withContext(Dispatchers.IO) {
        val documents = FileDocumentManager.getInstance()
        val result = mutableMapOf<VirtualFile, String>()
        var budget = 32L * 1024 * 1024
        for (file in files) {
            ensureActive()
            if (!file.isValid || !file.isInLocalFileSystem || file.length > budget) return@withContext null
            val unsaved = readAction {
                documents.getCachedDocument(file)?.takeIf(documents::isDocumentUnsaved)?.immutableCharSequence
            }
            val bytes = if (unsaved != null) {
                if (unsaved.length > budget) return@withContext null
                unsaved.toString().toByteArray()
            } else {
                try {
                    val path = file.toNioPath()
                    val revision = DiskRevision.read(path, followLinks = true) ?: return@withContext null
                    if (!revision.regularFile || revision.size > budget ||
                        started != null && !revision.predates(started)
                    ) return@withContext null
                    revision.readBytes(path, followLinks = true)
                } catch (_: IOException) {
                    return@withContext null
                }
            }
            budget -= bytes.size
            if (budget < 0) return@withContext null
            result[file] = HexFormat.of().formatHex(sha256(bytes))
        }
        result
    }
}
