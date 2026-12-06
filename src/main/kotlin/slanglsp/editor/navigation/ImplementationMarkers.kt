package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.execution.ExecutionException
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CompletionException
import javax.swing.Icon
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.ProjectTrust
import slanglsp.language.SlangFileType

internal class ImplementationMarkers : RelatedItemLineMarkerProvider() {
    override fun getName(): String = SlangBundle.message("gutter.conformance")

    override fun getIcon(): Icon = AllIcons.Gutter.ImplementedMethod

    override fun collectNavigationMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>,
        forNavigation: Boolean,
    ) {
        val file = elements.firstOrNull()?.containingFile ?: return
        val project = file.project
        val analysis = project.service<ImplementationMarkerAnalysis>()
        val matches = analysis.targets(file, refresh = !forNavigation)
        if (matches.isEmpty()) return
        val navigationGroup = SlangBundle.message("gutter.conformance.group")

        for (element in elements) {
            if (element.firstChild != null) continue
            for (match in matches[element.textOffset].orEmpty()) {
                if (!element.textMatches(match.source.name)) continue
                val direction = match.direction
                val text = SlangBundle.message(direction.message)
                val targets = NotNullLazyValue.lazy<Collection<PsiElement>> {
                    runReadActionBlocking {
                        if (match !in analysis.targets(file, refresh = false)[match.source.offset].orEmpty()) {
                            return@runReadActionBlocking emptyList()
                        }
                        ConformanceNavigation.leaves(project, match.targets)
                    }
                }
                result.add(
                    NavigationGutterIconBuilder.create(direction.icon, navigationGroup)
                        .setTargets(targets)
                        .setTooltipText(text)
                        .setPopupTitle(text)
                        .createLineMarkerInfo(element),
                )
            }
        }
    }

    enum class Direction(val icon: Icon, val message: String) {
        IMPLEMENTATIONS(AllIcons.Gutter.ImplementedMethod, "gutter.conformance.to.implementations"),
        REQUIREMENTS(AllIcons.Gutter.ImplementingMethod, "gutter.conformance.to.requirements"),
        SUBTYPES(AllIcons.Gutter.ImplementedMethod, "gutter.conformance.to.subtypes"),
        SUPERTYPES(AllIcons.Gutter.ImplementingMethod, "gutter.conformance.to.supertypes"),
    }
}

/** One debounced refresh per project revision, outside the daemon's read action. */
@Service(Service.Level.PROJECT)
internal class ImplementationMarkerAnalysis(private val project: Project, private val scope: CoroutineScope) : Disposable {
    data class Match(
        val source: NavigationSite,
        val direction: ImplementationMarkers.Direction,
        val targets: Set<NavigationSite>,
    )

    private class Entry(var revision: ConformanceIndex.GutterRevision) {
        var view: ConformanceView? = null
        var task: Job? = null
    }

    private val lock = Any()
    private var current: Entry? = null
    private val publishedFiles = mutableSetOf<VirtualFile>()
    private val markerMatches = mutableMapOf<VirtualFile, ConformanceView.MarkerSnapshot>()

    init {
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    if (source.isFileOpen(file)) return
                    synchronized(lock) {
                        markerMatches.remove(file)
                        publishedFiles.remove(file)
                        if (source.openFiles.none(::isSource)) {
                            clearEntry()
                            publishedFiles.clear()
                            markerMatches.clear()
                        }
                    }
                }
            },
        )
    }

    override fun dispose() {
        synchronized(lock) {
            clearEntry()
            publishedFiles.clear()
            markerMatches.clear()
        }
    }

    private fun clearEntry() {
        val obsolete = current
        current = null
        obsolete?.task?.cancel()
    }

    fun targets(psi: PsiFile, refresh: Boolean): Map<Int, List<Match>> {
        val file = psi.virtualFile ?: return emptyMap()
        if (!isSource(file) || DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return emptyMap()

        val index = project.service<ConformanceIndex>()
        val editors = FileEditorManager.getInstance(project)
        val (entry, view, revision) = synchronized(lock) {
            val revision = index.gutterRevision()
            val entry = current
            if (entry?.revision != revision) {
                if (refresh && editors.isFileOpen(file) && EditorSettingsExternalizable.getInstance().areGutterIconsShown() &&
                    typeDeclaration.containsMatchIn(psi.viewProvider.contents)) {
                    clearEntry()
                    val next = Entry(revision)
                    current = next
                    next.task = scope.launch(Dispatchers.IO) { refresh(index, next) }
                } else if (entry?.view != null) {
                    // A pending refresh will resample the revision after its debounce.
                    clearEntry()
                }
                return emptyMap()
            }
            val view = entry.view ?: return emptyMap()
            markerMatches[file]?.let { return it.matches }
            Triple(entry, view, revision)
        }

        // A file opened after publication can use the same graph.
        val markers = view.markerSnapshot(path(file), null)
        return synchronized(lock) {
            if (current !== entry || index.gutterRevision() != revision) return@synchronized emptyMap()
            if (editors.isFileOpen(file)) {
                markerMatches[file] = markers
                if (markers.matches.isNotEmpty()) publishedFiles.add(file)
            }
            markers.matches
        }
    }

    private suspend fun refresh(index: ConformanceIndex, entry: Entry) {
        delay(750.milliseconds)
        if (DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return

        val (revision, previousMatches) = synchronized(lock) {
            if (current !== entry) return
            // Opening an editor can finish indexing or start slangd during debounce.
            index.gutterRevision().also { entry.revision = it } to markerMatches.toMap()
        }

        val (view, matches) = try {
            coroutineToIndicator {
                AnalysisDeadline.open().use {
                    val view = index.view()
                    val paths = runReadActionBlocking { openSources().associateWith(::path) }
                    view to paths.mapValues { (file, path) -> view.markerSnapshot(path, previousMatches[file]) }
                }
            }
        } catch (failure: IOException) {
            return unavailable(failure)
        } catch (failure: ExecutionException) {
            return unavailable(failure)
        } catch (failure: CompletionException) {
            return unavailable(failure)
        } catch (failure: InvalidPathException) {
            return unavailable(failure)
        }

        withContext(Dispatchers.EDT) {
            val openFiles = openSources()
            val changedFiles = synchronized(lock) {
                if (current !== entry) return@withContext
                if (openFiles.isEmpty() || index.gutterRevision() != revision) {
                    current = null
                    return@withContext
                }
                entry.view = view
                val previous = publishedFiles.toSet()
                publishedFiles.clear()
                markerMatches.clear()
                openFiles.filter { file ->
                    val markers = matches[file]
                    if (markers != null) markerMatches[file] = markers
                    val hasMarkers = markers?.matches?.isNotEmpty() ?: view.hasSites(path(file))
                    if (hasMarkers) publishedFiles.add(file)
                    hasMarkers || file in previous
                }
            }
            for (file in changedFiles) {
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ImplementationMarkerAnalysis)
            }
        }
    }

    private fun openSources(): List<VirtualFile> =
        FileEditorManager.getInstance(project).openFiles.filter(::isSource)

    private fun isSource(file: VirtualFile): Boolean =
        file.isValid && file.isInLocalFileSystem && file.fileType === SlangFileType

    private fun path(file: VirtualFile): Path = file.toNioPath().toAbsolutePath().normalize()

    private fun unavailable(failure: Exception) {
        LOG.debug("Slang implementation gutter markers unavailable", failure)
    }

    private companion object {
        val LOG = Logger.getInstance(ImplementationMarkerAnalysis::class.java)
    }
}

private val typeDeclaration = Regex("""\b(interface|struct|class|enum|extension|__include|implementing)\b""")
