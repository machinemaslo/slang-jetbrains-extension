package slanglsp.build

import com.intellij.ide.trustedProjects.TrustedProjectsListener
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.sha256
import slanglsp.build.engine.OutputChecks
import slanglsp.build.engine.compileShader
import slanglsp.build.engine.outputChecks
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.shaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.compiler.Compiler
import slanglsp.gpu.runtime.PreviewToolchain
import slanglsp.gpu.runtime.previewToolchain
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

private fun dependencyPath(project: Project): Path =
    PathManager.getSystemDir().resolve("slang/dependencies/${dependencyDigest(project.locationHash)}-v1")

/** Called on the IO dispatcher before creating the project service. */
internal fun hasStoredDependencies(project: Project): Boolean = Files.isRegularFile(dependencyPath(project))

/** Share the process budget between manual builds and background validation. */
@Service(Service.Level.PROJECT)
internal class ShaderCompiler(private val project: Project, private val scope: CoroutineScope) : Disposable {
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
    private val inFlight = mutableMapOf<Key, Flight>()
    private val observations = mutableSetOf<Observation>()

    // A depfile can name inputs unknown when the compiler started, including non-Slang files.
    private class Observation(val job: Job) {
        val changed = mutableSetOf<VirtualFile>()
        var reset = false

        fun current(files: Set<VirtualFile>) = !reset && changed.none { it in files }
    }

    private class Flight(val task: Deferred<ShaderResult>, val entry: CompilerEntry) {
        var consumers = 0
    }

    init {
        watchTrust()
        service<LocalSourceChanges>().onEditOrDiscard(this) { file ->
            synchronized(dependencies) {
                if (file != null) changed(file) else {
                    for (observation in observations) observation.reset = true
                    inFlight.clear()
                    for (checked in dependencies.values) checked.invalidate()
                }
            }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    synchronized(dependencies) {
                        if (dependencies.isEmpty() && observations.isEmpty() && inFlight.isEmpty()) return
                        for (event in events) {
                            if (event is VFileContentChangeEvent) {
                                changed(event.file, saved = event.isFromSave)
                                for (entry in watched[event.path].orEmpty()) {
                                    val checked = dependencies[entry] ?: continue
                                    if (checked.tools.any { it.equals(event.path, ignoreCase = true) }) checked.invalidate()
                                }
                                continue
                            }
                            inFlight.clear()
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

    @Suppress("UnstableApiUsage") // The baseline SDK publishes trust revocation on this topic.
    private fun watchTrust() {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            TrustedProjectsListener.TOPIC, object : TrustedProjectsListener {
                override fun onProjectUntrusted(project: Project) {
                    if (project != this@ShaderCompiler.project) return
                    val jobs = synchronized(dependencies) {
                        val active = observations.mapTo(mutableSetOf()) { it.job }
                        inFlight.values.mapTo(active) { it.task }
                        for (checked in dependencies.values) checked.invalidate()
                        inFlight.clear()
                        active
                    }
                    for (job in jobs) job.cancel()
                }
            },
        )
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
        val disks: Map<VirtualFile, DiskRevision> = emptyMap(),
        val buffers: Map<VirtualFile, BufferStamp> = emptyMap(),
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

    private data class BufferStamp(val stamp: Long, val bytes: Int)

    private fun changed(file: VirtualFile, saved: Boolean = false) {
        // A new caller must never join a pre-edit snapshot. Existing consumers still
        // finish independently; their depfiles decide whether this edit mattered.
        inFlight.clear()
        for (observation in observations) observation.changed.add(file)
        for (entry in reverse[file].orEmpty()) {
            val checked = dependencies[entry] ?: continue
            val buffer = checked.buffers[file]
            // The overlay writes UTF-8 without BOM and with LF. A CRLF conversion
            // changes byte count, even when the document stamp stays unchanged.
            if (saved && buffer != null && file.modificationStamp == buffer.stamp &&
                file.length == buffer.bytes.toLong() && file.charset == Charsets.UTF_8 && file.bom == null
            ) continue
            checked.invalidate()
        }
    }

    fun preservedOnSave(file: VirtualFile): Boolean = synchronized(dependencies) {
        val entries = reverse[file] ?: return false
        entries.all { dependencies[it]?.verified == true }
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
        withContext(Dispatchers.IO) {
            if (!ProjectTrust.isTrusted(project)) throw IOException(message("build.trust.required"))
            val snapshot = effectiveVariant(project, target, variant).snapshot()
            if (!snapshot.isValid()) throw IOException(message("build.variant.invalid", snapshot.name))
            if (!validation) return@withContext permits.withPermit {
                build(target, key(target, snapshot, validation = false), validation = false)
            }
            val entry = CompilerEntry(target.file.path, target.entry, target.stage, snapshot)
            val cached = verified(entry)
            cached?.reusableResult(target)?.let { return@withContext it }
            val key = key(target, snapshot, validation = true)
            sharedValidation(target, key, cached)
        }

    private fun verified(entry: CompilerEntry) = synchronized(dependencies) {
        dependencies[entry]?.takeIf { it.verified }
    }

    private suspend fun Checked.reusableResult(target: ShaderTarget): ShaderResult? {
        if (result == null || result.retryCheck || key.reflect || !currentInputs()) return null
        if (key != key(target, key.entry.variant, validation = true) || !ProjectTrust.isTrusted(project)) return null
        return result.takeIf { verified(key.entry) === this }
    }

    private suspend fun sharedValidation(target: ShaderTarget, key: Key, cached: Checked?): ShaderResult {
        // Display labels and recorded command descriptions never reach the compiler.
        val recipe = key.entry.variant.copy(name = "", recordedFrom = "")
        val identity = key.copy(entry = key.entry.copy(variant = recipe))
        currentCoroutineContext().ensureActive()
        val flight = synchronized(dependencies) {
            val shared = inFlight[identity]?.takeUnless { it.task.isCompleted } ?: run {
                val task = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    permits.withPermit {
                        // Another flight may have committed between the cache miss and admission.
                        val latest = verified(key.entry)
                        if (latest !== cached) latest?.reusableResult(target)?.let { return@withPermit it }
                        build(target, key, validation = true)
                    }
                }
                Flight(task, key.entry).also { inFlight[identity] = it }
            }
            shared.consumers++
            shared
        }
        try {
            val result = flight.task.await()
            currentCoroutineContext().ensureActive()
            if (flight.entry != key.entry && result.success) rememberAlias(flight.entry, key, target, result)
            return result
        } finally {
            val last = synchronized(dependencies) {
                flight.consumers--
                if (flight.consumers == 0) inFlight.remove(identity, flight)
                flight.consumers == 0
            }
            if (last && !flight.task.isCompleted) withContext(NonCancellable) { flight.task.cancelAndJoin() }
        }
    }

    private fun rememberAlias(entry: CompilerEntry, key: Key, target: ShaderTarget, result: ShaderResult) {
        synchronized(dependencies) {
            val source = dependencies[entry] ?: return
            if (!source.verified || source.key.copy(entry = key.entry) != key ||
                source.result?.shaderInterface !== result.shaderInterface || source.inputs?.keys != result.inputs ||
                dependencies[key.entry]?.result === source.result
            ) return
            remember(Checked(
                key, target, source.files, source.inputs, source.search, source.searchRevision,
                source.result, source.disks, source.buffers,
            ))
        }
    }

    private suspend fun build(target: ShaderTarget, key: Key, validation: Boolean): ShaderResult {
        val observation = Observation(currentCoroutineContext().job)
        synchronized(dependencies) { observations.add(observation) }
        try {
            return build(target, key, validation, observation)
        } finally {
            synchronized(dependencies) { observations.remove(observation) }
        }
    }

    private suspend fun Checked.currentInputs(): Boolean {
        if (inputs == null || search == null || result?.downstream?.current() == false) return false
        // All edited buffers invalidate this entry before mutation. A disk-only hit
        // with reliable file identity and ctime needs neither document access nor hashing.
        if (disks.size == files.size) {
            try {
                for ((file, disk) in disks) {
                    currentCoroutineContext().ensureActive()
                    if (!file.isValid || disk != DiskRevision.read(file.toNioPath(), followLinks = true)) return false
                }
            } catch (_: IOException) {
                return false
            }
        } else if (fingerprints(files, previous = this) != inputs) return false
        return searchRevision == search.revision()
    }

    private suspend fun build(target: ShaderTarget, key: Key, validation: Boolean, observation: Observation): ShaderResult {
        currentCoroutineContext().ensureActive()
        if (!ProjectTrust.isTrusted(project)) throw IOException(message("build.trust.required"))
        val snapshot = key.entry.variant
        val structure = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
        val cached = synchronized(dependencies) { dependencies[key.entry] }?.takeIf { it.key == key }
        val verifiedInputs = cached?.takeIf {
            FileDocumentManager.getInstance().unsavedDocuments.isNotEmpty() &&
                synchronized(dependencies) { it.verified } && it.currentInputs() && synchronized(dependencies) { it.verified }
        }?.files
        val started = FileTime.from(Instant.now())
        val result = compileShader(project, target, snapshot, validation, key.reflect, key.checks, verifiedInputs)
        val complete = result.success && result.completeInputs && target.file in result.inputs
        val files = if (complete) result.inputs else result.inputs + cached?.files.orEmpty()
        val disks = mutableMapOf<VirtualFile, DiskRevision>()
        val buffers = mutableMapOf<VirtualFile, BufferStamp>()
        val inputs = if (complete && files.size <= 512) fingerprints(files, started, disks, buffers) else null
        val search = if (cached != null && files == cached.files) cached.search else if (files.size <= 512) {
            dependencySearch(key.paths, target.file.toNioPath(), files.mapTo(hashSetOf()) { it.toNioPath() })
        } else null
        val knownTools = shaderOutput(snapshot.target)?.downstream == null || result.downstream?.predates(started) == true
        val searchRevision = if (inputs != null && knownTools) search?.revision(started) else null
        val checked = if (files.size <= 512) {
            val reusable = if (searchRevision != null) result.copy(output = null, log = result.checkSummary) else null
            Checked(key, target, files, inputs, search, searchRevision, reusable, disks, buffers)
        } else null
        val record = if (inputs != null && searchRevision != null && result.downstream == null &&
            files.none(FileDocumentManager.getInstance()::isFileModified)
        ) {
            DependencyRecord(key.entry, key.environment(searchRevision), inputs.mapKeys { it.key.path })
        } else null
        writes.withLock {
            if (!ProjectTrust.isTrusted(project) || key != key(target, snapshot, validation) ||
                structure != VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
            ) {
                return result
            }
            currentCoroutineContext().ensureActive()
            synchronized(dependencies) {
                if (!observation.current(files)) return result
                if (checked != null) remember(checked) else remove(key.entry)
            }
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
        val key = key(target, entry.variant, validation = true)
        val structure = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
        val search = dependencySearch(key.paths, source.toNioPath(), files.keys.mapTo(hashSetOf()) { it.toNioPath() }) ?: return
        val searchRevision = search.revision() ?: return
        if (key.entry != entry || key.environment(searchRevision) != record.environment) return
        val stamps = files.keys.associateWith(::stamp)
        if (files != fingerprints(files.keys) || stamps != files.keys.associateWith(::stamp)) return
        writes.withLock {
            currentCoroutineContext().ensureActive()
            if (ProjectTrust.isTrusted(project) && key == key(target, entry.variant, validation = true) &&
                synchronized(dependencies) { entry !in dependencies } &&
                structure == VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
            ) remember(Checked(key, target, files.keys, files, search, searchRevision, null))
        }
    }

    private suspend fun key(target: ShaderTarget, variant: ShaderVariant, validation: Boolean): Key {
        val settings = analysisSettings(project, variant)
        val source = target.file.toNioPath()
        val compiler = Compiler.forProject(project, source, settings)
        val output = shaderOutput(variant.target) ?: throw IOException(message("build.engine.invalid"))
        val reflect = !validation && (output == ShaderOutput.DXIL || output == ShaderOutput.CPP)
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
        disks: MutableMap<VirtualFile, DiskRevision>? = null,
        buffers: MutableMap<VirtualFile, BufferStamp>? = null,
        previous: Checked? = null,
    ): Map<VirtualFile, String>? = withContext(Dispatchers.IO) {
        val documents = FileDocumentManager.getInstance()
        val result = mutableMapOf<VirtualFile, String>()
        var budget = 32L * 1024 * 1024
        val edited = readAction {
            buildMap {
                for (document in documents.unsavedDocuments) {
                    val file = documents.getFile(document) ?: continue
                    if (file in files) put(file, document.modificationStamp to document.immutableCharSequence)
                }
            }
        }
        for (file in files) {
            ensureActive()
            if (!file.isValid || !file.isInLocalFileSystem || file.length > budget) return@withContext null
            val unsaved = edited[file]
            val bytes = if (unsaved != null) {
                val (stamp, text) = unsaved
                if (text.length > budget) return@withContext null
                val known = previous?.buffers?.get(file)
                if (known != null && known.stamp == stamp) {
                    result[file] = checkNotNull(previous.inputs).getValue(file)
                    budget -= known.bytes
                    continue
                }
                text.toString().toByteArray().also { buffers?.put(file, BufferStamp(stamp, it.size)) }
            } else {
                try {
                    val path = file.toNioPath()
                    val revision = DiskRevision.read(path, followLinks = true) ?: return@withContext null
                    if (!revision.regularFile || revision.size > budget ||
                        started != null && !revision.predates(started)
                    ) return@withContext null
                    if (revision.canReuseBytes && previous != null && revision == previous.disks[file]) {
                        result[file] = checkNotNull(previous.inputs).getValue(file)
                        budget -= revision.size
                        continue
                    }
                    if (revision.canReuseBytes) disks?.put(file, revision)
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
