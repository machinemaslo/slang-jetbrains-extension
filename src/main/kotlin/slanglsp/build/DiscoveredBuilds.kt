package slanglsp.build

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.trustedProjects.TrustedProjectsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectTrust
import slanglsp.editor.navigation.FunctionRedeclarations
import slanglsp.gpu.runtime.Compilation
import slanglsp.gpu.runtime.CompilationDatabase
import slanglsp.language.SlangFileType
import slanglsp.language.SourceDeclarations
import slanglsp.renderdoc.shaderDatabases
import slanglsp.settings.project.ProjectSettings

private data class Selection(val entry: String, val stage: String)
private typealias Recipes = Map<Selection, ShaderVariant>

private val stages = setOf(
    "vertex", "fragment", "compute", "geometry", "hull", "domain", "raygeneration", "intersection",
    "anyhit", "closesthit", "miss", "callable", "mesh", "amplification", "dispatch", "node",
)

private fun stage(value: String?) = when (value) {
    "pixel" -> "fragment"
    "task" -> "amplification"
    "tesscontrol" -> "hull"
    "tesseval" -> "domain"
    else -> value?.takeIf { it in stages }
}

private fun recipes(commands: List<Compilation>): Recipes = buildMap {
    for ((name, entries) in commands.groupBy { it.entry }) {
        if (entries.any { stage(it.stage) == null }) continue
        for ((kind, choices) in entries.groupBy { checkNotNull(stage(it.stage)) }) {
            val variant = choices.map { recordedVariant("slangc", it.options, it.includePaths) }
                .distinct().singleOrNull() ?: continue
            put(Selection(name, kind), variant)
        }
    }
}

/** Resolve only unique, top-level definitions in the current buffer. Calls and prototypes do not qualify. */
private fun targets(file: VirtualFile, text: CharSequence, recipes: Recipes): List<ShaderTarget> {
    val source = SourceDeclarations(text)
    val names = recipes.keys.mapTo(hashSetOf()) { it.entry }
    val tokens = source.tokens().toList()
    val functions = FunctionRedeclarations.Scanner(tokens)
    val definitions = mutableMapOf<String, MutableList<Int>>()
    var index = 0
    while (index < tokens.size) {
        ProgressManager.checkCanceled()
        val token = tokens[index]
        if (token.text == "{") {
            index = functions.closingToken(index) ?: return emptyList()
        } else if (token.text in names && functions.at(token.start)?.hasBody == true) {
            definitions.getOrPut(token.text) { mutableListOf() }.add(token.start)
        }
        index++
    }
    val declared = source.entryPoints().associateBy { it.offset }
    return recipes.keys.mapNotNull { (entry, stage) ->
        val offset = definitions[entry]?.singleOrNull() ?: return@mapNotNull null
        val annotation = declared[offset]
        if (annotation != null && stage !in annotation.stages) return@mapNotNull null
        ShaderTarget(file, entry, stage, offset)
    }
}

internal fun discoveryTracker(project: Project): ModificationTracker = project.service<DiscoveredBuilds>()

internal fun discoveryChanges(project: Project): StateFlow<Long> = project.service<DiscoveredBuilds>().changes

internal fun discoveredTargets(file: PsiFile): List<ShaderTarget> {
    val source = file.virtualFile ?: return emptyList()
    val discovery = file.project.service<DiscoveredBuilds>()
    if (source !in discovery.snapshot.files) return emptyList()
    val document = FileDocumentManager.getInstance().getDocument(source) ?: return emptyList()
    return CachedValuesManager.getCachedValue(file) {
        val recipes = discovery.snapshot.files[source].orEmpty()
        val result = if (recipes.isEmpty()) emptyList() else targets(source, document.immutableCharSequence, recipes)
        CachedValueProvider.Result.create(result, discovery, document)
    }
}

internal fun discoveredSources(project: Project): Set<VirtualFile> = project.service<DiscoveredBuilds>().snapshot.files.keys

internal fun discoveredVariant(project: Project, target: ShaderTarget): ShaderVariant? {
    if (ProjectSettings.getInstance(project).hasProjectOverrides()) return null
    val recipes = project.service<DiscoveredBuilds>().snapshot.files[target.file] ?: return null
    return recipes[Selection(target.entry, target.stage)]?.snapshot()
}

internal fun discoveredVariants(project: Project): Set<ShaderVariant> {
    if (ProjectSettings.getInstance(project).hasProjectOverrides()) return emptySet()
    return project.service<DiscoveredBuilds>().snapshot.variants.mapTo(linkedSetOf(), ShaderVariant::snapshot)
}

private class Snapshot(val files: Map<VirtualFile, Recipes> = emptyMap(), paths: Set<Path> = emptySet()) {
    val variants = files.values.flatMapTo(linkedSetOf()) { it.values }
    // Also watch missing sources and ancestor directories that may move into or out of a recorded path.
    val watched = buildSet {
        for (path in paths) {
            for (ancestor in generateSequence(path) { it.parent }) {
                if (!add(ancestor)) break
            }
        }
    }
}

/** Read saved build metadata off the UI thread. Never resolve arbitrary paths supplied by the command. */
@Service(Service.Level.PROJECT)
private class DiscoveredBuilds(private val project: Project, scope: CoroutineScope) : Disposable, ModificationTracker {
    private val requests = MutableStateFlow(0L)
    val changes = MutableStateFlow(0L)

    @Volatile
    var snapshot = Snapshot()
        private set

    init {
        watch()
        scope.launch {
            requests.collectLatest { request ->
                if (request != 0L) delay(100.milliseconds)
                val result = if (ProjectTrust.isTrusted(project)) load() else Snapshot()
                withContext(Dispatchers.EDT) {
                    ensureActive()
                    if (project.isDisposed || request != requests.value) return@withContext
                    publish(if (ProjectTrust.isTrusted(project)) result else Snapshot())
                }
            }
        }
    }

    private suspend fun load(): Snapshot {
        val commands = project.service<CompilationDatabase>().discoveryCandidates().groupBy { Path.of(it.source) }
        if (commands.isEmpty()) return Snapshot()
        val candidates = commands.mapValues { recipes(it.value) }.filterValues { it.isNotEmpty() }
        val names = candidates.keys.mapTo(hashSetOf()) { it.fileName.toString() }
        val files = smartReadAction(project) {
            val scope = GlobalSearchScope.projectScope(project)
            buildMap<VirtualFile, Recipes> {
                FilenameIndex.processFilesByNames(names, !SystemInfo.isWindows, scope, null) { file ->
                    ProgressManager.checkCanceled()
                    if (file.isInLocalFileSystem && file.fileType === SlangFileType) {
                        candidates[file.toNioPath()]?.let { put(file, it) }
                    }
                    true
                }
            }
        }
        return Snapshot(files, candidates.keys)
    }

    private fun publish(result: Snapshot) {
        val previous = snapshot.files
        snapshot = result
        if (previous == result.files) return
        changes.value++
        val manager = PsiManager.getInstance(project)
        val daemon = DaemonCodeAnalyzer.getInstance(project)
        for (file in previous.keys + result.files.keys) {
            if (!file.isValid || previous[file] == result.files[file]) continue
            manager.findFile(file)?.let { daemon.restart(it, this) }
        }
        ProjectView.getInstance(project).refresh()
    }

    private fun invalidate() {
        requests.value++
    }

    @Suppress("UnstableApiUsage") // The baseline platform exposes trust revocation through this topic.
    private fun watch() {
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(TrustedProjectsListener.TOPIC, object : TrustedProjectsListener {
            override fun onProjectTrusted(project: Project) {
                if (project == this@DiscoveredBuilds.project) invalidate()
            }

            override fun onProjectUntrusted(project: Project) {
                if (project == this@DiscoveredBuilds.project) {
                    snapshot = Snapshot()
                    changes.value++
                    invalidate()
                }
            }
        })
        service<LocalSourceChanges>().onBufferInvalidation(this) { file ->
            if (file == null || file.name in shaderDatabases) invalidate()
        }
        bus.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun afterDocumentSaved(document: Document) {
                if (FileDocumentManager.getInstance().getFile(document)?.name in shaderDatabases) invalidate()
            }
        })
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun before(events: List<VFileEvent>) {
                if (events.any(::relevant)) invalidate()
            }

            override fun after(events: List<VFileEvent>) {
                if (events.any(::relevant)) invalidate()
            }
        })
        project.messageBus.connect(this).subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = invalidate()
        })
    }

    private fun relevant(event: VFileEvent): Boolean {
        if (event is VFilePropertyChangeEvent && event.propertyName != VirtualFile.PROP_NAME) return false
        val file = if (event is VFileCopyEvent) event.newParent.findChild(event.newChildName) else event.file
        if (file == null || !file.isValid || !file.isInLocalFileSystem) return false
        if (file.name in shaderDatabases) return true
        return event !is VFileContentChangeEvent && file.toNioPath() in snapshot.watched
    }

    override fun getModificationCount(): Long = changes.value
    override fun dispose() = Unit
}
