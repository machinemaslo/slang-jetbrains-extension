package slanglsp.editor.navigation

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.concurrency.AppExecutorUtil
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.CodePointLocations
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.SharedAnalysis
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.compiler.ModuleWitnesses
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

internal data class NavigationSite(val path: Path, val offset: Int, val name: String)
internal data class TargetSite(val site: NavigationSite, val label: String)

@Service(Service.Level.PROJECT)
internal class ConformanceIndex(private val project: Project) : Disposable {
    data class Revision(
        val structure: Long,
        val roots: Long,
        val environment: Long,
        val fileTypes: Long,
        val settings: SourceAnalysisSettings,
    )
    data class SourceRevision(val index: Revision, val changes: Long)
    data class GutterRevision(val sources: SourceRevision, val slangPsi: Long, val indexing: Long)
    private data class Toolchain(
        val executable: Path,
        val revision: DiskRevision,
    ) {
        fun checkCurrent() {
            if (DiskRevision.read(executable, followLinks = true) != revision) {
                throw ProcessCanceledException()
            }
        }
    }
    private data class Batch(
        val sources: ConformanceDependencies,
        val graph: ConformanceGraph,
        val external: ExternalConformanceInputs,
        val structuralInputs: ExternalConformanceInputs?,
    )

    private data class Group(
        val batches: Map<List<Path>, Batch>,
        val splits: Set<List<Path>>,
        val recovery: ExternalConformanceInputs = ExternalConformanceInputs.NONE,
    ) {
        fun dependencies() = batches.values.map(Batch::sources)
        fun external() = batches.values.map(Batch::external)
        fun structural() = batches.values.mapNotNull { batch -> batch.structuralInputs?.takeIf { it !== batch.external } }
    }

    private class RefreshedGroup(
        val group: Group,
        val transient: Map<Path, ConformanceGraph>,
        val failed: Boolean,
    )

    private class Inventory(
        val files: PersistentMap<Path, Input> = persistentHashMapOf(),
        val roots: PersistentMap<Path, PersistentSet<Path>> = persistentHashMapOf(),
        val headerUsers: PersistentMap<Path, PersistentSet<Path>> = persistentHashMapOf(),
        val nextId: Int = 0,
    )

    private class SourceDelta(
        val previous: Inventory,
        val inventory: Inventory,
        val updated: Map<Path, Input>,
        val removed: Set<Path>,
        val regroup: Set<Path>,
        val complete: Boolean,
    )

    private class ViewResult(val view: ConformanceView, val shareable: Boolean = true)
    private class Published(
        val revision: SourceRevision,
        val toolchain: Toolchain?,
        val workspace: List<String>,
        val inventory: Inventory,
        val plans: PersistentMap<Path, Map<Path, List<Path>>> = persistentHashMapOf(),
        val groups: PersistentMap<Path, Group> = persistentHashMapOf(),
        val retry: PersistentSet<Path> = persistentHashSetOf(),
        val subscribers: ConformanceSubscribers = ConformanceSubscribers(),
        val external: ExternalConformanceInputs.Index = ExternalConformanceInputs.Index(MAX_CACHED_BATCH_PATHS),
        val structural: ExternalConformanceInputs.Index = ExternalConformanceInputs.Index(MAX_CACHED_BATCH_PATHS),
        val recovery: ExternalConformanceInputs.Index = ExternalConformanceInputs.Index(MAX_CACHED_BATCH_PATHS),
        val view: ConformanceView = ConformanceView(),
    )

    private class Publication(snapshot: Published, editorsOpen: Boolean) {
        private val reference = SoftReference(snapshot)
        @Volatile private var retained = snapshot.takeIf { editorsOpen }

        val snapshot: Published? get() = retained ?: reference.get()

        fun retainWhileEditorsOpen(open: Boolean) {
            retained = if (open) reference.get() else null
        }
    }

    private class Input(
        val id: Int,
        val path: Path,
        val revision: FileRevision,
        text: CharSequence,
        predefinedMacros: Boolean,
    ) {
        val header = ModuleDirectives.header(text)
        val hasRemappedLines = lineDirective.containsMatchIn(text)
        val primary: Boolean get() = header?.primary != false
        val proof = if (primary && !predefinedMacros) ConformanceSourceProof.scan(path, text) else null

        fun needsCompilation(files: Map<Path, Input>): Boolean {
            if (!primary) return false

            val known = proof ?: return true
            val headerPath = known.constantHeader ?: return false
            return files[headerPath]?.proof?.definesOnlyConstants != true
        }

        fun isCurrent(): Boolean = revision.file.isValid && revision == fileRevision(revision.file)

        fun document(): Document? {
            if (!isCurrent()) return null
            return FileDocumentManager.getInstance().getDocument(revision.file)
                ?.takeIf { it.modificationStamp == revision.sourceStamp }
        }

        fun text(): CharSequence = runReadActionBlocking {
            document()?.immutableCharSequence ?: throw ProcessCanceledException()
        }
    }

    private class Staging(val directory: Path) {
        val overlay = CompilerSourceOverlay(directory.resolve("sources"))
        var inventory: Inventory? = null
        var clean = false
    }

    private class ProbeWrites(
        private val staging: Staging,
        private val scratch: Path,
        private val label: String,
    ) : AutoCloseable {
        private val originals = linkedMapOf<Path, Path>()
        private var backupComplete = true
        val hasChanges: Boolean get() = originals.isNotEmpty()

        fun write(path: Path, text: String) {
            val staged = staging.overlay.staged(path)
            val backup = scratch.resolve("navigation-original-${originals.size}")
            staging.clean = false
            backupComplete = false
            Files.move(staged, backup)
            originals[staged] = backup
            backupComplete = true
            staging.overlay.write(path, text)
        }

        override fun close() {
            if (originals.isEmpty()) return
            // Restore the exact staged bytes without reading a document under a canceled indicator.
            AnalysisTiming.start("conformance probe restoration", label).use {
                for ((staged, backup) in originals) {
                    Files.move(backup, staged, REPLACE_EXISTING)
                }
            }
            // If moving an original failed, the overlay is discarded even after restoring the other files.
            staging.clean = backupComplete
        }
    }

    private val publicationLock = Any()
    @Volatile private var publication: Publication? = null
    private val published: Published? get() = publication?.snapshot
    private val pending = mutableMapOf<Path, VirtualFile>()
    private var rescan = false
    private val rebuilds = SharedAnalysis<SourceRevision, ViewResult>()
    private val graphFragments = ConformanceGraph.Fragments()
    private val dependencies = ConformanceDependencies.Pool()
    private val externalFacts = ExternalConformanceInputs.Pool()
    private val sourceChanges = AtomicLong()
    private val localChanges = service<LocalSourceChanges>()
    private val slangPsi = PsiModificationTracker.getInstance(project).forLanguage(SlangLanguage.INSTANCE)
    private val indexing = DumbService.getInstance(project).modificationTracker
    private val stagingLock = Any()
    private var idleStaging: Staging? = null
    @Volatile private var disposed = false

    init {
        localChanges.onBufferInvalidation(this) { file ->
            if (file != null) {
                sourceChanged(file)
            } else {
                synchronized(publicationLock) {
                    rescan = true
                    sourceChanges.incrementAndGet()
                }
            }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                for (event in events) if (event is VFileContentChangeEvent) sourceChanged(event.file)
            }
        })
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                    if (file.isSlangSource()) {
                        synchronized(publicationLock) {
                            publication?.retainWhileEditorsOpen(source.hasOpenSlangSource())
                        }
                    }
                }

                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    // Idle navigation can reuse the graph until the JVM needs the memory.
                    synchronized(publicationLock) {
                        if (source.hasOpenSlangSource()) return
                        publication?.retainWhileEditorsOpen(false)
                    }
                    val idle = synchronized(stagingLock) {
                        if (source.hasOpenSlangSource()) return
                        idleStaging.also { idleStaging = null }
                    }
                    if (idle != null) {
                        AppExecutorUtil.getAppExecutorService().execute {
                            FileUtil.delete(idle.directory.toFile())
                        }
                    }
                }
            },
        )
    }

    override fun dispose() {
        val idle = synchronized(stagingLock) {
            disposed = true
            idleStaging.also { idleStaging = null }
        }
        synchronized(publicationLock) {
            publication = null
            pending.clear()
        }
        idle?.let { FileUtil.delete(it.directory.toFile()) }
    }

    private fun sourceChanged(file: VirtualFile) {
        if (!file.isInLocalFileSystem || project.isDisposed) return

        val local = file.fileType === SlangFileType && ProjectFileIndex.getInstance(project).isInContent(file)
        if (!local && published == null) return

        val path = file.sourcePath()
        synchronized(publicationLock) {
            val current = published
            if (local || current?.inventory?.files?.containsKey(path) == true) {
                if (current != null) {
                    pending[path] = file
                } else {
                    // With no baseline, the next build discovers all current sources.
                    pending.clear()
                }
            } else if (current?.external?.contains(path) != true && current?.recovery?.contains(path) != true) {
                return
            }
            sourceChanges.incrementAndGet()
        }
    }

    private fun revision() = Revision(
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
        ProjectRootModificationTracker.getInstance(project).modificationCount,
        ServerSettings.semanticGeneration(project),
        localChanges.fileTypeRevision,
        ProjectSettings.getInstance(project).sourceAnalysisSettings(),
    )

    private fun sourceRevision() = SourceRevision(revision(), sourceChanges.get())

    fun gutterRevision() = GutterRevision(sourceRevision(), slangPsi.modificationCount, indexing.modificationCount)

    fun view(): ConformanceView {
        ProgressManager.checkCanceled()
        val revision = runReadActionBlocking { sourceRevision() }
        return rebuilds.compute(
            revision,
            checkAfterJoin = { runReadActionBlocking { checkRevision(revision) } },
            shareable = ViewResult::shareable,
        ) {
            refresh(revision)
        }.view
    }

    private fun sourceDelta(revision: SourceRevision, previous: Published?): SourceDelta = runReadActionBlocking {
        checkRevision(revision)
        val inventory = previous?.inventory ?: Inventory()
        val index = revision.index
        val old = previous?.revision?.index
        val predefinedMacros = index.settings.predefinedMacros.isNotEmpty()
        val (changed, needsDiscovery) = synchronized(publicationLock) {
            pending.toMap() to (rescan || old == null || index.structure != old.structure ||
                index.roots != old.roots || index.fileTypes != old.fileTypes ||
                predefinedMacros != old.settings.predefinedMacros.isNotEmpty())
        }
        if (!needsDiscovery && changed.isEmpty()) {
            return@runReadActionBlocking SourceDelta(inventory, inventory, emptyMap(), emptySet(), emptySet(), true)
        }
        val scope = GlobalSearchScope.projectScope(project)
        val discover = needsDiscovery || changed.any { (path, file) ->
            path !in inventory.files && file.isValid && file.fileType === SlangFileType && scope.contains(file)
        }
        val candidates = if (discover) {
            IndexedSourceFiles.inProject(project).asSequence()
                .filter { it.isValid && it.isInLocalFileSystem }.associateBy(VirtualFile::sourcePath)
        } else {
            changed.filterKeys { it in inventory.files }
        }

        val removed = if (discover) (inventory.files.keys - candidates.keys).toMutableSet() else mutableSetOf()
        val files = inventory.files.builder()
        val roots = inventory.roots.builder()
        val regroup = mutableSetOf<Path>()
        val updated = mutableMapOf<Path, Input>()
        var nextId = inventory.nextId
        var complete = true

        for (path in removed) {
            ProgressManager.checkCanceled()
            files.remove(path)
        }
        for ((path, file) in candidates) {
            ProgressManager.checkCanceled()
            if (!file.isValid) throw ProcessCanceledException()

            val oldInput = files[path]
            if (oldInput?.revision == fileRevision(file) &&
                predefinedMacros == old?.settings?.predefinedMacros?.isNotEmpty()) continue

            val document = FileDocumentManager.getInstance().getDocument(file)
            if (document == null) {
                complete = false
                if (oldInput != null) {
                    files.remove(path)
                    removed.add(path)
                }
                continue
            }
            val input = Input(oldInput?.id ?: nextId++, path, fileRevision(file), document.immutableCharSequence, predefinedMacros)
            files[path] = input
            updated[path] = input
        }

        val headerUsers = inventory.headerUsers.builder()
        val affectedRoots = removed + updated.keys
        val dependentRoots = hashSetOf<Path>()
        for (path in affectedRoots) {
            ProgressManager.checkCanceled()
            dependentRoots.addAll(inventory.headerUsers[path].orEmpty())
            val before = inventory.files[path]?.proof?.constantHeader
            val after = files[path]?.proof?.constantHeader
            if (before == after) continue

            if (before != null) {
                val users = headerUsers.getValue(before).removing(path)
                if (users.isEmpty()) headerUsers.remove(before) else headerUsers[before] = users
            }
            if (after != null) {
                val users = headerUsers[after] ?: persistentHashSetOf()
                headerUsers[after] = users.adding(path)
            }
        }
        // A header that acquires code must put its previously skipped includers back into the plan.
        for (path in affectedRoots + dependentRoots) {
            ProgressManager.checkCanceled()
            val directory = path.parent
            val current = roots[directory] ?: persistentHashSetOf()
            val compile = files[path]?.needsCompilation(files) == true
            if (compile == (path in current)) continue

            val next = if (compile) current.adding(path) else current.removing(path)
            if (next.isEmpty()) roots.remove(directory) else roots[directory] = next
            regroup.add(directory)
        }
        val snapshot = files.build()
        val next = if (snapshot === inventory.files) {
            inventory
        } else {
            Inventory(snapshot, roots.build(), headerUsers.build(), nextId)
        }
        SourceDelta(inventory, next, updated, removed, regroup, complete)
    }

    private fun checkRevision(expected: SourceRevision) {
        if (sourceRevision() != expected) throw ProcessCanceledException()
    }

    private fun toolchain(settings: SourceAnalysisSettings): Toolchain {
        val executable = AnalysisTiming.start("compiler discovery", project.name).use {
            Compiler.executable(project, settings)
        }
        val revision = DiskRevision.read(executable, followLinks = true)?.takeIf { it.regularFile }
            ?: throw ProcessCanceledException()
        return Toolchain(executable, revision)
    }

    private fun hasExternalSearchPaths(settings: SourceAnalysisSettings): Boolean {
        val configured = settings.additionalIncludePaths.filterNotNull().filter(String::isNotBlank)
        if (configured.isEmpty()) return false

        val roots = runReadActionBlocking {
            ProjectRootManager.getInstance(project).contentRoots
                .filter { it.isInLocalFileSystem }
                .mapNotNull { it.fileSystem.getNioPath(it)?.normalize() }
        }
        return Compiler.resolveSearchPaths(project, configured).any { path ->
            val resolved = path.normalize()
            roots.none(resolved::startsWith)
        }
    }

    private fun refresh(revision: SourceRevision): ViewResult {
        val previous = published
        val delta = sourceDelta(revision, previous)
        val files = delta.inventory.files
        val index = revision.index
        val settings = index.settings
        val selected = if (delta.inventory.roots.isEmpty()) null else toolchain(settings)
        val oldIndex = previous?.revision?.index
        val workspace = if (previous != null && index == oldIndex) {
            previous.workspace
        } else {
            Compiler.workspaceSearchPaths(project, settings)
        }
        val base = previous?.takeIf {
            oldIndex != null && oldIndex.roots == index.roots &&
                oldIndex.fileTypes == index.fileTypes && oldIndex.settings == index.settings &&
                oldIndex.environment == index.environment && it.toolchain == selected && it.workspace == workspace
        } ?: Published(revision, selected, workspace, delta.previous)
        // Keep batches when the search order is unchanged, and check any lookups affected by
        // files entering or leaving the overlay even if the corresponding disk paths did not change.
        val stagedChanges = if (base === previous && (delta.updated.isNotEmpty() || delta.removed.isNotEmpty())) {
            val paths = delta.updated.keys.filterTo(delta.removed.toMutableSet()) { it !in delta.previous.files }
            paths.takeIf { it.isNotEmpty() }?.let { ExternalConformanceInputs.StagedChanges(it) }
        } else {
            null
        }
        val structuralChange = base === previous && (oldIndex?.structure != index.structure || stagedChanges != null)
        val newRevision = base.revision != revision
        val changedIds = delta.updated.values.mapTo(hashSetOf(), Input::id)
        for (path in delta.removed) changedIds.add(delta.previous.files.getValue(path).id)
        val disk = ExternalConformanceInputs.Check()
        val invalidExternal = base.external.invalid(disk, stagedChanges)
        if (base === previous && !newRevision && !structuralChange && base.retry.isEmpty() && invalidExternal.isEmpty()) {
            return runReadActionBlocking {
                checkRevision(revision)
                ViewResult(base.view)
            }
        }
        val invalidStructural = if (structuralChange) base.structural.invalid(disk, stagedChanges) else emptySet()
        val dirty = base.retry.toMutableSet()
        dirty.addAll(base.subscribers.affected(changedIds))
        dirty.addAll(invalidExternal)
        dirty.addAll(invalidStructural)
        if (structuralChange) {
            for ((group, state) in base.groups) {
                ProgressManager.checkCanceled()
                if (state.batches.values.any { it.structuralInputs == null }) dirty.add(group)
            }
        }

        val plans = base.plans.builder()
        val groups = base.groups.builder()
        val retry = base.retry.builder()
        var subscribers = base.subscribers
        var external = base.external
        var structural = base.structural
        var recovery = base.recovery
        val updates = mutableMapOf<Path, ConformanceGraph?>()
        val transient = mutableMapOf<Path, ConformanceGraph>()
        val transientExternal = hashSetOf<ExternalConformanceInputs>()
        var shareable = true

        fun replace(group: Path, next: Group?) {
            if (groups[group] == next) return

            val before = if (next == null) groups.remove(group) else groups.put(group, next)
            subscribers = subscribers.replace(group, before?.dependencies().orEmpty(), next?.dependencies().orEmpty())
            for (entries in before?.batches.orEmpty().keys) updates[entries.first()] = null
            for ((entries, batch) in next?.batches.orEmpty()) updates[entries.first()] = batch.graph
        }

        val directories = if (base === previous) delta.regroup else delta.inventory.roots.keys
        for (directory in directories) {
            ProgressManager.checkCanceled()
            val old = base.plans[directory].orEmpty()
            val next = planBatches(old.values, delta.inventory.roots[directory].orEmpty())
            for ((group, entries) in old) {
                if (next[group] == entries) continue

                val before = groups[group]
                external = checkNotNull(external.replace(group, before?.external().orEmpty(), emptyList()))
                structural = checkNotNull(structural.replace(group, before?.structural().orEmpty(), emptyList()))
                recovery = checkNotNull(recovery.replace(group, listOfNotNull(before?.recovery), emptyList()))
                replace(group, null)
                dirty.remove(group)
                retry.remove(group)
            }
            for ((group, entries) in next) {
                if (old[group] != entries) dirty.add(group)
            }
            if (next.isEmpty()) plans.remove(directory) else plans[directory] = next
        }

        if (selected != null && dirty.isNotEmpty()) {
            val markedSources = MarkedProbeSources()
            val externalSearchPaths = hasExternalSearchPaths(settings)
            val capture = ExternalConformanceInputs.Capture({ files.getValue(it).text() }, settings.predefinedMacros, externalFacts)
            withStaging(delta) { staging, scratch ->
                val includePaths = staging.overlay.includePathsForBuild()
                val siblingScratch by lazy { Files.createDirectory(scratch.resolve("sibling")) }
                for (group in dirty.sorted()) {
                    val before = groups[group]
                    val diskChanged = group in invalidExternal || group in invalidStructural
                    val refreshed = refreshGroup(
                        plans.getValue(group.parent).getValue(group), before, newRevision || diskChanged, revision,
                        canReuse = {
                            !diskChanged && (!structuralChange || it.structuralInputs != null) &&
                                !it.sources.intersects(changedIds)
                        },
                        prepare = { entries, slot ->
                            prepareCompilation(
                                entries, files.keys, selected, workspace, staging.overlay,
                                if (slot == 0) scratch else siblingScratch, includePaths, settings,
                            )
                        },
                        finish = { initial ->
                            checkRevision(revision)
                            val built = finishCompilation(
                                initial, files, staging, scratch, markedSources, capture, externalSearchPaths,
                            )
                            if (built != null) {
                                runReadActionBlocking {
                                    checkRevision(revision)
                                    if (!built.sources.all(Input::isCurrent)) throw ProcessCanceledException()
                                }
                            }
                            built
                        },
                    )

                    transient.putAll(refreshed.transient)
                    if (refreshed.transient.isNotEmpty()) shareable = false
                    var next = refreshed.group
                    val priorExternal = before?.external().orEmpty()
                    val priorStructural = before?.structural().orEmpty()
                    val required = external.replace(group, priorExternal, next.external())
                    if (required == null) {
                        next.batches.forEach { (paths, batch) -> transient[paths.first()] = batch.graph }
                        transientExternal.addAll(next.external())
                        external = checkNotNull(external.replace(group, priorExternal, emptyList()))
                        structural = checkNotNull(structural.replace(group, priorStructural, emptyList()))
                        next = Group(emptyMap(), emptySet())
                    } else {
                        external = required
                        val optional = structural.replace(group, priorStructural, next.structural())
                        if (optional == null) {
                            structural = checkNotNull(structural.replace(group, priorStructural, emptyList()))
                            next = next.copy(batches = next.batches.mapValues { (_, batch) ->
                                if (batch.structuralInputs === batch.external) batch else batch.copy(structuralInputs = null)
                            })
                        } else {
                            structural = optional
                        }
                    }
                    val priorRecovery = before?.recovery ?: ExternalConformanceInputs.NONE
                    val incomplete = required == null || refreshed.failed || refreshed.transient.isNotEmpty()
                    if (incomplete) {
                        retry.add(group)
                        // A failed build no longer has a current proof. Still notice edits to its last known inputs.
                        val known = priorRecovery.withSelectedFiles(priorExternal + refreshed.group.external())
                        val watched = recovery.replace(group, listOf(priorRecovery), listOf(known))
                        if (watched != null) recovery = watched
                        next = next.copy(recovery = if (watched == null) priorRecovery else known)
                    } else {
                        retry.remove(group)
                        recovery = checkNotNull(recovery.replace(group, listOf(priorRecovery), emptyList()))
                    }
                    replace(group, next)
                }
            }
        }

        val finalCheck = if (dirty.isEmpty()) disk else ExternalConformanceInputs.Check()
        if (dirty.isNotEmpty() && (external.invalid(finalCheck).isNotEmpty() || !transientExternal.all(finalCheck::current) ||
                structuralChange && structural.invalid(finalCheck).isNotEmpty())) {
            throw ProcessCanceledException()
        }
        selected?.checkCurrent()
        val view = base.view.replace(updates)
        return runReadActionBlocking {
            synchronized(publicationLock) {
                checkRevision(revision)
                if (!disposed && published === previous && delta.complete) {
                    val snapshot = Published(
                        revision, selected, workspace, delta.inventory, plans.build(), groups.build(), retry.build(),
                        subscribers, external, structural, recovery, view,
                    )
                    publication = Publication(snapshot, FileEditorManager.getInstance(project).hasOpenSlangSource())
                    pending.clear()
                    rescan = false
                }
            }
            val result = if (retry.isEmpty()) view else view.replace(transient, reuseIfUnchanged = false)
            ViewResult(result, shareable)
        }
    }

    private fun planBatches(previous: Collection<List<Path>>, roots: Set<Path>): Map<Path, List<Path>> {
        val unassigned = roots.toMutableSet()
        val retained = previous.mapNotNull { batch ->
            ProgressManager.checkCanceled()
            val members = batch.filter(unassigned::remove)
            members.takeIf { it.isNotEmpty() }?.let { if (it.size == batch.size) batch else it }
        }
        val added = ArrayDeque(unassigned.sorted())

        return buildMap {
            // Fill spare slots without shifting roots from one existing batch to another.
            for (batch in retained) {
                ProgressManager.checkCanceled()
                val count = minOf(MAX_ROOTS_PER_BATCH - batch.size, added.size)
                val entries = if (count == 0) batch else (batch + List(count) { added.removeFirst() }).sorted()
                put(entries.first(), entries)
            }
            while (added.isNotEmpty()) {
                ProgressManager.checkCanceled()
                val entries = List(minOf(MAX_ROOTS_PER_BATCH, added.size)) { added.removeFirst() }
                put(entries.first(), entries)
            }
        }
    }

    private fun refreshGroup(
        roots: List<Path>,
        before: Group?,
        retryRoot: Boolean,
        revision: SourceRevision,
        canReuse: (Batch) -> Boolean,
        prepare: (List<Path>, Int) -> Compilation?,
        finish: (InitialPass) -> Built?,
    ): RefreshedGroup {
        val batches = linkedMapOf<List<Path>, Batch>()
        val splits = hashSetOf<List<Path>>()
        val transient = linkedMapOf<Path, ConformanceGraph>()
        var failed = false

        fun build(siblings: List<List<Path>>) {
            ProgressManager.checkCanceled()
            val cached = siblings.map { before?.batches?.get(it)?.takeIf(canReuse) }
            val commands = siblings.mapIndexed { slot, entries ->
                if (cached[slot] != null || !retryRoot && before?.splits?.contains(entries) == true) {
                    null
                } else {
                    prepare(entries, slot)
                }
            }
            val initial = runInitialPasses(commands, revision)

            // Both initial passes are finished. Visit the left branch first as before, and keep probes serial.
            for ((slot, entries) in siblings.withIndex()) {
                ProgressManager.checkCanceled()
                val previous = cached[slot]
                if (previous != null) {
                    batches[entries] = previous
                    continue
                }

                val built = initial[slot]?.let(finish)
                if (built == null) {
                    // Failed compilations emit partial IR. Discard it and isolate the failing roots.
                    if (entries.size > 1) {
                        splits.add(entries)
                        build(splitBatch(entries))
                    } else {
                        failed = true
                    }
                } else if (built.external == null) {
                    transient[entries.first()] = built.graph
                } else {
                    batches[entries] = Batch(
                        dependencies.capture(built.sources.map(Input::id)), built.graph, built.external, built.structuralInputs,
                    )
                }
            }
        }

        build(listOf(roots))
        return RefreshedGroup(Group(batches, splits), transient, failed)
    }

    private fun withStaging(delta: SourceDelta, build: (Staging, Path) -> Unit) {
        val staging = synchronized(stagingLock) {
            idleStaging.also { idleStaging = null }
        } ?: Staging(FileUtil.createTempDirectory("slang-navigation-", null).toPath().toRealPath())
        try {
            staging.clean = false
            val inventory = delta.inventory
            AnalysisTiming.start("conformance source staging", project.name).use {
                if (staging.inventory === delta.previous) {
                    staging.overlay.updateChanged(delta.removed, delta.updated.mapValues { it.value.revision }) {
                        inventory.files.getValue(it).text()
                    }
                } else if (staging.inventory !== inventory) {
                    staging.overlay.update(inventory.files.mapValues { it.value.revision }) { inventory.files.getValue(it).text() }
                }
            }
            staging.inventory = inventory
            staging.clean = true
            val scratch = Files.createTempDirectory(staging.directory, "build-")
            try {
                build(staging, scratch)
            } finally {
                FileUtil.delete(scratch.toFile())
            }
        } finally {
            // A concurrent rebuild can lease its own staging tree without waiting under an IDE read lock.
            val keep = synchronized(stagingLock) {
                if (staging.clean && !disposed && idleStaging == null &&
                    !project.isDisposed && FileEditorManager.getInstance(project).hasOpenSlangSource()) {
                    idleStaging = staging
                    true
                } else {
                    false
                }
            }
            if (!keep) {
                FileUtil.delete(staging.directory.toFile())
            }
        }
    }

    private fun FileEditorManager.hasOpenSlangSource(): Boolean =
        openFiles.any { it.isSlangSource() }

    private fun VirtualFile.isSlangSource(): Boolean =
        isValid && isInLocalFileSystem && fileType === SlangFileType

    private data class Built(
        val sources: List<Input>,
        val graph: ConformanceGraph,
        val external: ExternalConformanceInputs?,
        val structuralInputs: ExternalConformanceInputs?,
    )
    private data class Output<T>(val modules: List<T>, val dependencies: Set<Path>)

    private data class InitialPass(
        val compilation: Compilation,
        val output: Output<ModuleWitnesses>,
        val started: FileTime,
    )

    private class Compilation(
        val compiler: Compiler,
        val directory: Path,
        val entry: Path,
        val entryText: String?,
        private val command: GeneralCommandLine,
        private val depfile: Path,
        private val toolchain: Toolchain,
        private val stagedEntries: List<Path>,
        private val projectSources: Set<Path>,
    ) {
        fun initialPass(timeoutMillis: Int): InitialPass? {
            val started = FileTime.from(Instant.now())
            val output = run(timeoutMillis, ::ModuleWitnesses) ?: return null
            return InitialPass(this, output, started)
        }

        fun <T> run(timeoutMillis: Int, readModule: (Sequence<String>) -> T): Output<T>? {
            Files.deleteIfExists(depfile)
            toolchain.checkCurrent()
            val output = AnalysisTiming.start("conformance compiler", entry.fileName.toString()).use {
                Compiler.run(command, null, timeoutMillis)
            }
            toolchain.checkCurrent()
            if (output.exitCode != 0) return null
            val deps = CompilerSourceOverlay.dependencies(depfile, directory)
            if (!deps.containsAll(stagedEntries) || deps.any(projectSources::contains)) return null

            // IR IDs are local to a single LOWER-TO-IR section, even within the same process.
            val modules = sequenceOf(output.stderr, output.stdout)
                .flatMap(ModuleWitnesses::sections)
                .map(readModule)
                .toList()
            return if (modules.isEmpty()) null else Output(modules, deps)
        }
    }

    private fun runInitialPasses(commands: List<Compilation?>, revision: SourceRevision): List<InitialPass?> {
        val first = commands.first()
        val second = commands.getOrNull(1)
        if (first == null || second == null) {
            return commands.map { it?.initialPass(AnalysisDeadline.remainingMillis()) }
        }

        val progress = ProgressManager.getInstance()
        val parent = progress.progressIndicator
        val stopped = AtomicBoolean()
        val compilerFailure = AtomicReference<Throwable?>()
        val timeoutMillis = AnalysisDeadline.remainingMillis()
        val jobs = ArrayList<CompletableFuture<InitialPass?>>(2)

        fun start(compilation: Compilation): CompletableFuture<InitialPass?> =
            CompletableFuture.supplyAsync({
                @Suppress("JavaDefaultMethodsNotOverriddenByDelegation") // Keep the deprecated section methods as no-ops.
                val indicator = object : ProgressIndicator by EmptyProgressIndicator() {
                    override fun isCanceled(): Boolean =
                        stopped.get() || parent?.isCanceled == true || disposed || project.isDisposed ||
                            revision != sourceRevision()

                    override fun checkCanceled() {
                        if (isCanceled) throw ProcessCanceledException()
                    }
                }
                try {
                    progress.runProcess(Computable {
                        indicator.checkCanceled()
                        compilation.initialPass(timeoutMillis).also { indicator.checkCanceled() }
                    }, indicator)
                } catch (failure: Throwable) {
                    compilerFailure.compareAndSet(null, failure)
                    stopped.set(true)
                    throw failure
                }
            }, AppExecutorUtil.getAppExecutorService())

        try {
            jobs.add(start(first))
            jobs.add(start(second))
            return checkNotNull(AnalysisDeadline.await(jobs[0].thenCombine(jobs[1]) { left, right -> listOf(left, right) }))
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (failure: Exception) {
            throw compilerFailure.get() ?: failure
        } finally {
            stopped.set(true)
            // These passes do no IDE read actions. Wait for them to exit before scratch cleanup or overlay reuse.
            for (job in jobs) {
                job.handle<Void?> { _, _ -> null }.join()
            }
        }
    }

    private fun prepareCompilation(
        entries: List<Path>,
        projectSources: Set<Path>,
        toolchain: Toolchain,
        workspace: List<String>,
        overlay: CompilerSourceOverlay,
        scratch: Path,
        includePaths: (List<Path>) -> List<Path>,
        settings: SourceAnalysisSettings,
    ): Compilation? {
        val directory = entries.first().parent
        val paths = Compiler.searchPaths(project, entries.first(), settings, workspace)
        val compiler = Compiler.forExecutable(project, toolchain.executable, paths, settings)
        val includes = includePaths(compiler.searchPaths)
        val entryText: String?
        val entry = if (entries.size == 1) {
            entryText = null
            overlay.staged(entries.single())
        } else {
            val names = entries.map { it.fileName.toString().removeSuffix(".slang") }
            if (names.any { !importName.matches(it) } || names.distinct().size != names.size) return null
            val name = "jbNavigation" + UUID.randomUUID().toString().replace("-", "")
            entryText = names.joinToString("\n", prefix = "module $name;\n") { module -> "import $module;" }
            Files.writeString(scratch.resolve("$name.slang"), entryText)
        }
        val depfile = scratch.resolve("navigation.d")
        val command = compiler.command(directory, includes).withParameters(
            "-g1", "-dump-ir", "-notes-disable", "88", "-depfile", depfile.toString(),
            "-o", scratch.resolve("navigation.slang-module").toString(), "--", entry.toString(),
        )
        return Compilation(
            compiler, directory, entry, entryText, command, depfile, toolchain, entries.map(overlay::staged), projectSources,
        )
    }

    private fun finishCompilation(
        initial: InitialPass,
        files: Map<Path, Input>,
        staging: Staging,
        scratch: Path,
        markedSources: MarkedProbeSources,
        externalInputs: ExternalConformanceInputs.Capture,
        externalSearchPaths: Boolean,
    ): Built? {
        val (compilation, original, started) = initial
        val overlay = staging.overlay
        val directory = compilation.directory
        val entry = compilation.entry
        val external = original.dependencies.filter { overlay.original(it) == null && it != entry }.toSet()
        if (ExternalConformanceInputs.hasUnsaved(external)) return null
        val dependencyInputs = buildMap {
            for (staged in original.dependencies) {
                overlay.original(staged)?.let { put(staged, files.getValue(it)) }
            }
        }
        val dependencies = dependencyInputs.values.toList()
        val names = dependencies.filter(Input::primary).map { it.header?.name ?: it.path.fileName.toString() }
        if (names.size != names.distinct().size) return null
        val lookupRoots = buildSet {
            add(directory)
            compilation.compiler.searchPaths.mapTo(this) { directory.resolve(it).normalize() }
            dependencies.mapTo(this) { it.path.parent }
            external.mapTo(this, Path::getParent)
        }
        val observed = externalInputs.inputs(external, lookupRoots, started, dependencies.map(Input::path), compilation.entryText)
        // A configured include directory can shadow staged imports even when the depfile is all local.
        // For an entirely local batch this proof is only needed across structure changes.
        val diskInputs = if (external.isNotEmpty() || externalSearchPaths) observed else ExternalConformanceInputs.NONE
        val contracts = original.modules.flatMap(ModuleWitnesses::contracts).distinct().groupBy { it.link }
        val owners = mutableMapOf<String, InterfaceProbe>()
        val instrumented = if (contracts.values.any { it.size == 1 }) {
            val label = entry.fileName.toString()
            ProbeWrites(staging, scratch, label).use { writes ->
                AnalysisTiming.start("conformance probe staging", label).use {
                    for (input in dependencies) {
                        ProgressManager.checkCanceled()
                        val probe = markedSources.probe(input.path, input::text)
                        val marked = markedSources.text(probe, input::text) ?: continue
                        writes.write(input.path, marked)
                        for (marker in probe.contractMarkers) {
                            owners[marker] = probe
                        }
                    }
                }
                if (!writes.hasChanges) return@use null
                compilation.run(AnalysisDeadline.remainingMillis(), ModuleWitnesses::readContracts) ?: return null
            }
        } else {
            null
        }

        val graph = ConformanceGraph.Builder()
        val types = mutableMapOf<String, NavigationSite>()
        val requirements = mutableMapOf<String, NavigationSite>()
        val properties = mutableMapOf<NavigationSite, NavigationSite>()
        if (instrumented != null) {
            if (instrumented.dependencies != original.dependencies) return null
            for (contract in instrumented.modules.flatten().distinct()) {
                val clean = contracts[contract.link]?.singleOrNull() ?: continue
                val marker = contract.keys.asSequence().map { it.name.substringAfterLast('.') }
                    .filter { it in owners }.take(2).singleOrNull() ?: continue
                owners.getValue(marker).bind(marker, clean, contract, types, requirements, properties)
            }
            types.values.forEach(graph::markInterface)
        }
        val typePositions = original.modules.flatMap(ModuleWitnesses::types)
        val implementationPositions = if (requirements.isEmpty()) {
            emptyList()
        } else {
            original.modules.flatMap { module -> module.implementations().filter { it.first.link in requirements } }
        }
        val sites = navigationSites(
            directory, dependencyInputs,
            typePositions.asSequence().map { it.second } + implementationPositions.asSequence().map { it.second },
        )
        for ((link, position) in typePositions) {
            sites[position]?.let { types[link] = it }
        }
        for ((key, position) in implementationPositions) {
            val body = sites[position] ?: continue
            val declaration = requirements.getValue(key.link)
            val label = position.function.removeSuffix($$"$defaultImpl")
            val implementation = TargetSite(body, label)
            val requirement = TargetSite(declaration, key.name.ifEmpty { declaration.name })
            graph.implementation(declaration, implementation)
            properties[declaration]?.let { graph.implementation(it, implementation) }
            graph.requirement(body, requirement)
            val input = files.getValue(body.path)
            markedSources.probe(input.path, input::text).properties[body.offset]?.let { property ->
                graph.requirement(property, requirement)
            }
        }
        for ((subtype, supertype) in original.modules.flatMap(ModuleWitnesses::parents)) {
            val child = types[subtype] ?: continue
            val parent = types[supertype] ?: continue
            graph.parent(child, parent)
        }
        // The probe compile can run after capture's validation, so observe external inputs again.
        val externalChanged = if (diskInputs == null) {
            ExternalConformanceInputs.hasUnsaved(external)
        } else {
            !diskInputs.isCurrent(requireSameDirectories = true)
        }
        if (externalChanged) {
            throw ProcessCanceledException()
        }
        val structuralInputs = observed?.takeIf(ExternalConformanceInputs::hasReliableFileRevisions)
        return Built(dependencies, graph.build(graphFragments), diskInputs, structuralInputs)
    }

    private fun navigationSites(
        directory: Path,
        inputs: Map<Path, Input>,
        positions: Sequence<ModuleWitnesses.SourcePosition>,
    ): Map<ModuleWitnesses.SourcePosition, NavigationSite> {
        val paths = mutableMapOf<String, Path>()
        val byFile = mutableMapOf<Input, MutableSet<ModuleWitnesses.SourcePosition>>()
        for (position in positions) {
            ProgressManager.checkCanceled()
            val path = paths.getOrPut(position.path) { directory.resolve(position.path).normalize() }
            val input = inputs[path]?.takeUnless(Input::hasRemappedLines) ?: continue
            byFile.getOrPut(input, ::hashSetOf).add(position)
        }

        return buildMap {
            for ((input, sites) in byFile) {
                runReadActionBlocking {
                    val document = input.document() ?: throw ProcessCanceledException()
                    val text = document.immutableCharSequence
                    val columns = CodePointLocations(document, text)
                    for (position in sites) {
                        ProgressManager.checkCanceled()
                        val offset = columns.strictOffset(position.line, position.column) ?: continue
                        val name = position.function.removeSuffix($$"$defaultImpl").substringAfterLast('.')
                        if (text.startsWith(name, offset)) {
                            put(position, NavigationSite(input.path, offset, name))
                        }
                    }
                }
            }
        }
    }
}

private data class FileRevision(val file: VirtualFile, val diskStamp: Long, val sourceStamp: Long)

private fun VirtualFile.sourcePath(): Path = toNioPath().toAbsolutePath().normalize()

private fun splitBatch(entries: List<Path>): List<List<Path>> = entries.chunked((entries.size + 1) / 2)

private fun fileRevision(file: VirtualFile): FileRevision {
    val disk = file.modificationStamp
    // A saved buffer loaded by FileDocumentManager inherits the VFS stamp.
    val stamp = FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp ?: disk
    return FileRevision(file, disk, stamp)
}

private val importName = Regex("""[A-Za-z_]\w*""")
private val lineDirective = Regex("""(?m)^[\t ]*#[\t ]*line\b""")

private const val MAX_ROOTS_PER_BATCH = 8
private const val MAX_CACHED_BATCH_PATHS = 65536
