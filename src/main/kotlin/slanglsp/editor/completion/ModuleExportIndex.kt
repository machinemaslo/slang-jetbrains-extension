package slanglsp.editor.completion

import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileTypes.FileTypeEvent
import com.intellij.openapi.fileTypes.FileTypeListener
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.findConfiguredIncludePaths
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings

/** Combines indexed workspace exports, saved directory catalogs and committed editor overlays. */
@Service(Service.Level.PROJECT)
internal class ModuleExportIndex(private val project: Project) : Disposable {
    private data class Candidate(
        val file: VirtualFile,
        val symbol: ExportIndexValue.Symbol,
        val declaration: ModuleExports.Declaration?,
    )

    private data class ImportableModule(val name: String, val allowed: Boolean)

    private data class DirectoryKey(val root: VirtualFile, val excludesWorkspace: Boolean)

    private class SavedExport(
        val file: VirtualFile,
        val name: String,
        val symbol: ExportIndexValue.Symbol,
    )

    private class SavedFile(val exports: List<SavedExport>, val bytes: Long, val maskedBytes: Long)

    private class DirectoryCatalog(
        val rootsStamp: Long,
        val omitted: PersistentSet<VirtualFile>,
        val exports: ExportNameCatalog<SavedExport>?,
        val fileWeights: PersistentMap<VirtualFile, Long>,
        val liveBytes: Long,
        val baseBytes: Long = liveBytes - omitted.size * OMITTED_FILE_BYTES,
        val replacements: Map<VirtualFile, SavedFile> = emptyMap(),
        val replacementExports: ExportNameCatalog<SavedExport>? = null,
        replacementBytes: Long = 0,
        val minimumCatalogBytes: Long = 0,
    ) {
        val bytes = baseBytes + replacementBytes + omitted.size * OMITTED_FILE_BYTES

        // The catalog data is immutable; only events under the cache lock record changed files.
        val changed = mutableSetOf<VirtualFile>()
    }

    private val exportNames = ExportNames(project)
    private val directories = WeightedCache<DirectoryKey, DirectoryCatalog>(MAX_DIRECTORY_BYTES, MAX_CATALOGS)
    private var directoryChanges = 0L

    init {
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                synchronized(directories) {
                    for (event in events) {
                        if (event.fileSystem.protocol != StandardFileSystems.FILE_PROTOCOL) continue
                        if (event is VFileContentChangeEvent) {
                            if (couldChangeExports(event.file)) contentChanged(event.file)
                            continue
                        }
                        val file = when (event) {
                            is VFileCreateEvent, is VFileCopyEvent -> null
                            else -> event.file
                        }
                        val parent = when (event) {
                            is VFileCreateEvent -> event.parent
                            is VFileCopyEvent -> event.newParent
                            is VFileMoveEvent -> event.newParent
                            else -> file?.parent
                        }
                        val oldParent = (event as? VFileMoveEvent)?.oldParent
                        val subtree = file?.takeIf { it.isValid && it.isDirectory }
                        directoryChanges++
                        directories.removeKeysMatching { key ->
                            val root = key.root
                            !root.isValid || root == parent || root == oldParent ||
                                (subtree != null && VfsUtilCore.isAncestor(subtree, root, false))
                        }
                    }
                }
            }
        })
        bus.subscribe(FileTypeManager.TOPIC, object : FileTypeListener {
            override fun fileTypesChanged(event: FileTypeEvent) {
                clearDirectories()
            }
        })
        bus.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun fileContentReloaded(file: VirtualFile, document: Document) {
                if (!file.isInLocalFileSystem || !couldChangeExports(file)) return

                synchronized(directories) {
                    contentChanged(file)
                }
            }
        })
    }

    override fun dispose() = clearDirectories()

    // Called with the cache lock held.
    private fun contentChanged(file: VirtualFile) {
        directoryChanges++
        val parent = file.parent ?: return
        for (excludesWorkspace in listOf(false, true)) {
            val key = DirectoryKey(parent, excludesWorkspace)
            val catalog = directories[key] ?: continue
            if (catalog.exports == null || file !in catalog.changed && catalog.changed.size >= MAX_CATALOG_CHANGES) {
                directories.remove(key)
            } else {
                catalog.changed.add(file)
            }
        }
    }

    private fun clearDirectories() {
        synchronized(directories) {
            directoryChanges++
            directories.clear()
        }
    }

    fun matching(
        file: PsiFile,
        matcher: PrefixMatcher,
        visible: Set<String>,
        editor: Editor? = null,
    ): List<ModuleExports.Export> = runReadActionBlocking {
        val source = file.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return@runReadActionBlocking emptyList()
        val site = ModuleExports.importSite(file, editor) ?: return@runReadActionBlocking emptyList()
        val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
        val roots = searchDirectories(source, settings.additionalIncludePaths)
        val workspace = if (settings.enableSearchingSubDirectoriesOfWorkspace) {
            GlobalSearchScope.getScopeRestrictedByFileTypes(GlobalSearchScope.projectScope(project), SlangFileType)
        } else {
            null
        }

        try {
            matching(source, matcher, visible, site, workspace, roots)
        } catch (_: IndexNotReadyException) {
            // Until the workspace can be queried, a local module might have an unseen filename conflict.
            emptyList()
        }
    }

    private fun matching(
        source: VirtualFile,
        matcher: PrefixMatcher,
        visible: Set<String>,
        site: ModuleExports.ImportSite,
        workspace: GlobalSearchScope?,
        roots: Set<VirtualFile>,
    ): List<ModuleExports.Export> {
        val documents = FileDocumentManager.getInstance()
        val committed = PsiDocumentManager.getInstance(project)
        val psi = PsiManager.getInstance(project)
        val overlay = buildSet {
            for (document in documents.unsavedDocuments + committed.uncommittedDocuments) {
                ProgressManager.checkCanceled()
                val file = documents.getFile(document) ?: continue
                if (isSource(file) && (workspace?.contains(file) == true ||
                        file.parent in roots && documents.isDocumentUnsaved(document))) {
                    add(file)
                }
            }
        }
        val uniqueNames = mutableMapOf<String, Boolean>()
        val importable = mutableMapOf<VirtualFile, ImportableModule>()
        val matches = mutableMapOf<String, Candidate?>()
        val query = ExportNameQuery(matcher, visible)

        fun uniqueFileName(file: VirtualFile): Boolean = uniqueNames.getOrPut(file.name) {
            // Files with no exports can still shadow a module import.
            val name = file.name
            val others = workspace?.let { FilenameIndex.getVirtualFilesByName(name, it) }.orEmpty()
            others.none { it != file && isSource(it) } && roots.none { root ->
                val sibling = root.findChild(name)
                sibling != null && sibling != file && sibling.name == name && isSource(sibling)
            }
        }

        fun record(file: VirtualFile, name: String, symbol: ExportIndexValue.Symbol, declaration: ModuleExports.Declaration?) {
            val previous = matches[name]
            if (previous == null && name in matches) return

            val module = importable[file]?.takeIf { it.name == symbol.module } ?: ImportableModule(
                symbol.module, symbol.matchesFile(file) && site.canImport(symbol.module) && uniqueFileName(file),
            ).also { importable[file] = it }
            if (!module.allowed) return

            if (previous == null) {
                matches[name] = Candidate(file, symbol, declaration)
            } else if (previous.symbol.module != symbol.module) {
                matches[name] = null
            }
        }

        if (workspace != null) {
            // Only committed PSI supplies results for edited buffers. The current file is never a candidate.
            val excluded = GlobalSearchScope.filesScope(project, overlay + source)
            val saved = workspace.intersectWith(GlobalSearchScope.notScope(excluded))
            val index = FileBasedIndex.getInstance()
            val names = exportNames.matching(index, workspace, query)
            indexedMatches(index, saved, names) { file, name, symbol ->
                record(file, name, symbol, null)
            }
        }

        fun readDeclarations(file: VirtualFile, saved: Boolean): List<ModuleExports.Declaration>? {
            val document = documents.getCachedDocument(file)
            if (document != null && !committed.isCommitted(document)) {
                // A VFS reload can install the saved buffer before PSI finishes committing it.
                if (!saved || documents.isDocumentUnsaved(document) || document.modificationStamp != file.modificationStamp) {
                    return null
                }
                return ModuleExports.declarations(document.immutableCharSequence)
            }
            return psi.findFile(file)?.let(ModuleExports::declarations).orEmpty()
        }
        for (file in overlay) {
            ProgressManager.checkCanceled()
            if (file == source) continue
            for (declaration in readDeclarations(file, saved = false).orEmpty()) {
                if (query.acceptsRepeated(declaration.name)) {
                    record(file, declaration.name, declaration.symbol(), declaration)
                }
            }
        }

        for (root in roots) {
            directoryMatches(root, roots, workspace, overlay, query, { readDeclarations(it, saved = true) }) { file, name, symbol ->
                if (file != source && file !in overlay && query.acceptsRepeated(name) &&
                    isSource(file) && file.parent == root && workspace?.contains(file) != true) {
                    record(file, name, symbol, null)
                }
            }
        }

        val revisions = mutableMapOf<VirtualFile, ModuleExports.FileRevision>()
        return matches.mapNotNull { (name, candidate) ->
            ProgressManager.checkCanceled()
            val (file, symbol, declaration) = candidate ?: return@mapNotNull null
            val revision = revisions.getOrPut(file) { ModuleExports.FileRevision.capture(file) }
            ModuleExports.Export(name, symbol, file, revision, declaration)
        }.sortedBy(ModuleExports.Export::name)
    }

    private fun directoryMatches(
        root: VirtualFile,
        searchRoots: Set<VirtualFile>,
        workspace: GlobalSearchScope?,
        overlay: Set<VirtualFile>,
        query: ExportNameQuery,
        readSaved: (VirtualFile) -> List<ModuleExports.Declaration>?,
        consume: (VirtualFile, String, ExportIndexValue.Symbol) -> Unit,
    ) {
        val key = DirectoryKey(root, excludesWorkspace = workspace != null)
        val roots = ProjectRootModificationTracker.getInstance(project)
        val rootsStamp = roots.modificationCount
        val (cached, pending, changes) = synchronized(directories) {
            val catalog = directories.getCurrent(key) { it.rootsStamp == rootsStamp }
            val pending = if (catalog == null || catalog.changed.isEmpty() && catalog.omitted.all { it in overlay }) {
                emptySet()
            } else {
                buildSet {
                    addAll(catalog.changed)
                    catalog.omitted.filterNotTo(this) { it in overlay }
                }
            }
            Triple(catalog, pending, directoryChanges)
        }
        val prior = cached?.exports
        if (prior != null) {
            val replacements = cached.replacements
            prior.forEachCandidate(query) { export ->
                if (export.file !in pending && export.file !in replacements) {
                    consume(export.file, export.name, export.symbol)
                }
            }
            cached.replacementExports?.forEachCandidate(query) { export ->
                if (export.file !in pending) consume(export.file, export.name, export.symbol)
            }
            if (pending.isEmpty()) return
        }

        val budget = synchronized(directories) { directoryBudget(key, searchRoots, rootsStamp) }
        var bytes = if (prior != null) cached.liveBytes else EMPTY_CATALOG_BYTES + EXPORT_CATALOG_OVERHEAD_BYTES
        // A streamed directory can retry admission when its search has more space.
        var saved = if (budget >= maxOf(bytes, cached?.minimumCatalogBytes ?: 0L)) {
            linkedMapOf<VirtualFile, SavedFile>()
        } else {
            null
        }
        val fileWeights = (cached?.fileWeights ?: persistentHashMapOf()).builder()
        val omitted = (cached?.omitted ?: persistentHashSetOf()).builder()
        var minimumCatalogBytes = 0L
        for (file in pending) {
            val previousBytes = fileWeights.remove(file) ?: 0L
            bytes -= previousBytes
            if (omitted.remove(file)) bytes -= OMITTED_FILE_BYTES

            // An empty replacement still hides any older postings for this file.
            val maskedBytes = cached?.replacements?.get(file)?.maskedBytes ?: previousBytes
            saved?.put(file, SavedFile(emptyList(), 0L, maskedBytes))
        }

        val changedFiles = if (prior != null) pending else root.children.asList()
        for (file in changedFiles) {
            ProgressManager.checkCanceled()
            if (!isSource(file) || file.parent != root || workspace?.contains(file) == true) continue
            if (file in overlay) {
                // A buffer may return to its saved state without changing the VFS contents.
                if (saved != null) {
                    bytes += OMITTED_FILE_BYTES
                    if (bytes <= budget) {
                        omitted.add(file)
                    } else {
                        minimumCatalogBytes = bytes
                        saved = null
                    }
                }
                continue
            }
            val declarations = readSaved(file)
            if (declarations == null) {
                saved = null
                continue
            }
            if (declarations.isEmpty()) continue

            val previousBytes = bytes
            var exports = saved?.let { ArrayList<SavedExport>(minOf(declarations.size, 64)) }
            if (exports != null) bytes += SAVED_FILE_BYTES
            for (declaration in declarations) {
                ProgressManager.checkCanceled()
                val name = declaration.name
                if (exports != null) {
                    // Summary, symbol, name postings and both names; no PSI or signature text.
                    bytes += 168L + 2L * (name.length + declaration.module.length)
                    if (bytes > budget) {
                        minimumCatalogBytes = bytes
                        saved = null
                        exports = null
                    }
                }
                val passesMask = query.passesMask(name)
                if (exports == null && !passesMask) continue

                val symbol = declaration.symbol()
                exports?.add(SavedExport(file, name, symbol))
                if (passesMask) consume(file, name, symbol)
            }
            if (exports != null) {
                val fileBytes = bytes - previousBytes
                fileWeights[file] = fileBytes
                val maskedBytes = saved?.get(file)?.maskedBytes ?: 0L
                saved?.put(file, SavedFile(exports, fileBytes, maskedBytes))
            }
        }

        val catalog = if (minimumCatalogBytes > 0) {
            // Keep the usable base when only its pending changes overflow the shared space.
            if (prior != null && minimumCatalogBytes <= MAX_DIRECTORY_BYTES) return

            DirectoryCatalog(
                rootsStamp, persistentHashSetOf(), null, persistentHashMapOf(), EMPTY_CATALOG_BYTES,
                minimumCatalogBytes = minimumCatalogBytes,
            )
        } else {
            val updates = saved ?: return
            updatedCatalog(rootsStamp, cached, updates, fileWeights.build(), omitted.build(), bytes, budget)
        }

        synchronized(directories) {
            // The scan runs under a read action; an invalidation during a build must still win.
            if (directoryChanges == changes && roots.modificationCount == rootsStamp && root.isValid &&
                catalog.bytes <= directoryBudget(key, searchRoots, rootsStamp)) {
                directories.put(key, catalog, catalog.bytes)
            }
        }
    }

    // Called with the cache lock held. Touch the other catalogs used by this search so only
    // entries outside it can be evicted to make room.
    private fun directoryBudget(key: DirectoryKey, searchRoots: Set<VirtualFile>, rootsStamp: Long): Long {
        var bytes = MAX_DIRECTORY_BYTES
        var slots = MAX_CATALOGS
        for (other in directories.keys()) {
            if (other == key || other.excludesWorkspace != key.excludesWorkspace || other.root !in searchRoots) continue

            val catalog = directories.getCurrent(other) { it.rootsStamp == rootsStamp } ?: continue
            bytes -= catalog.bytes
            slots--
        }
        return if (slots > 0) bytes else 0L
    }

    private fun updatedCatalog(
        rootsStamp: Long,
        previous: DirectoryCatalog?,
        updates: Map<VirtualFile, SavedFile>,
        fileWeights: PersistentMap<VirtualFile, Long>,
        omitted: PersistentSet<VirtualFile>,
        liveBytes: Long,
        budget: Long,
    ): DirectoryCatalog {
        val base = previous?.exports
        val replacements = previous?.replacements?.takeIf { it.isNotEmpty() }?.plus(updates) ?: updates
        if (base != null && replacements.size <= MAX_CATALOG_CHANGES) {
            val maskedBytes = replacements.values.sumOf(SavedFile::maskedBytes)
            val replacementBytes = EXPORT_CATALOG_OVERHEAD_BYTES + replacements.values.sumOf {
                PATCH_FILE_BYTES + it.bytes + 16L * it.exports.size
            }
            if (maskedBytes <= MAX_PATCH_BYTES && replacementBytes <= MAX_PATCH_BYTES &&
                previous.baseBytes + replacementBytes + omitted.size * OMITTED_FILE_BYTES <= budget) {
                val entries = ArrayList<SavedExport>()
                for (replacement in replacements.values) entries.addAll(replacement.exports)
                val index = entries.takeIf { it.isNotEmpty() }?.let { ExportNameCatalog(it, SavedExport::name) }
                return DirectoryCatalog(
                    rootsStamp, omitted, base, fileWeights, liveBytes, previous.baseBytes,
                    replacements, index, replacementBytes,
                )
            }
        }

        val entries = ArrayList<SavedExport>()
        for (export in base?.entries.orEmpty()) {
            ProgressManager.checkCanceled()
            if (export.file !in replacements) entries.add(export)
        }
        for (replacement in replacements.values) {
            ProgressManager.checkCanceled()
            entries.addAll(replacement.exports)
        }
        return DirectoryCatalog(rootsStamp, omitted, ExportNameCatalog(entries, SavedExport::name), fileWeights, liveBytes)
    }

    private fun indexedMatches(
        index: FileBasedIndex,
        scope: GlobalSearchScope,
        names: Set<String>,
        consume: (VirtualFile, String, ExportIndexValue.Symbol) -> Unit,
    ) {
        val files = filesForBroadQuery(index, scope, names.size)
        if (files != null) {
            for (file in files) {
                ProgressManager.checkCanceled()
                for ((name, value) in index.getFileData(moduleExportsIndex, file, project)) {
                    ProgressManager.checkCanceled()
                    if (value is ExportIndexValue.Symbol && name in names) consume(file, name, value)
                }
            }
            return
        }

        val candidates = mutableListOf<Pair<VirtualFile, ExportIndexValue.Symbol>>()
        for (name in names) {
            ProgressManager.checkCanceled()
            index.processValues(moduleExportsIndex, name, null, { file, value ->
                if (value is ExportIndexValue.Symbol && isSource(file)) candidates.add(file to value)
                true
            }, scope)
            // Check shadowing in the filename index outside the export index processor.
            candidates.forEach { (file, symbol) -> consume(file, name, symbol) }
            candidates.clear()
        }
    }

    private fun filesForBroadQuery(index: FileBasedIndex, scope: GlobalSearchScope, matches: Int): List<VirtualFile>? {
        if (matches < MIN_BROAD_MATCHES) return null

        // A file read has a fixed cost plus the size of its forward index data. Stop inspecting
        // the cheap file markers as soon as the exact name postings are likely to cost less.
        var budget = matches.toLong() * POSTING_COST
        val files = mutableListOf<VirtualFile>()
        val fits = index.processValues(moduleExportsIndex, EXPORTING_FILE_KEY, null, { file, value ->
            if (value is ExportIndexValue.File && isSource(file)) {
                budget -= FILE_READ_COST + value.declarations
                if (budget < 0) return@processValues false
                files.add(file)
            }
            true
        }, scope)
        return files.takeIf { fits }
    }

    private fun searchDirectories(source: VirtualFile, includePaths: List<String?>): Set<VirtualFile> = buildSet {
        source.parent?.let(::add)
        project.findConfiguredIncludePaths(includePaths.asSequence().filterNotNull()).filterTo(this) { it.isDirectory }
    }

    private fun isSource(file: VirtualFile): Boolean =
        !file.isDirectory && file.isValid && file.isInLocalFileSystem && file.fileType === SlangFileType

    private fun couldChangeExports(file: VirtualFile): Boolean {
        if (!file.isValid || file.fileType === SlangFileType) return true
        val byName = FileTypeManager.getInstance().getFileTypeByFileName(file.name)
        // Files without a fixed type can be redetected from their contents.
        return byName === SlangFileType || byName === UnknownFileType.INSTANCE
    }
}

private const val MIN_BROAD_MATCHES = 64
private const val POSTING_COST = 8L
private const val FILE_READ_COST = 64L
private const val MAX_DIRECTORY_BYTES = 2L * 1024 * 1024
private const val MAX_CATALOGS = 24
private const val MAX_CATALOG_CHANGES = 64
private const val MAX_PATCH_BYTES = 128L * 1024
private const val EMPTY_CATALOG_BYTES = 128L
private const val SAVED_FILE_BYTES = 96L
private const val PATCH_FILE_BYTES = 64L
private const val OMITTED_FILE_BYTES = 32L
