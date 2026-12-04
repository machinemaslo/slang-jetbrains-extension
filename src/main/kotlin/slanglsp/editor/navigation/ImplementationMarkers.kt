package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.execution.ExecutionException
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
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
                        match.targets.mapNotNull { ConformanceNavigation.leaf(project, it) }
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
internal class ImplementationMarkerAnalysis(private val project: Project, private val scope: CoroutineScope) {
    data class Match(
        val source: NavigationSite,
        val direction: ImplementationMarkers.Direction,
        val targets: Set<NavigationSite>,
    )

    private class Entry(var revision: ConformanceIndex.GutterRevision) {
        var matches: Map<Path, Map<Int, List<Match>>> = emptyMap()
        var task: Job? = null
    }

    private val lock = Any()
    private var current: Entry? = null
    private var publishedFiles = emptySet<Path>()

    fun targets(psi: PsiFile, refresh: Boolean): Map<Int, List<Match>> {
        val file = psi.virtualFile ?: return emptyMap()
        if (file.fileType !== SlangFileType || !file.isInLocalFileSystem ||
            DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return emptyMap()

        val path = file.toNioPath().toAbsolutePath().normalize()
        val index = project.service<ConformanceIndex>()
        val revision = index.gutterRevision()
        return synchronized(lock) {
            val entry = current
            if (entry?.revision == revision) return@synchronized entry.matches[path].orEmpty()
            if (refresh && FileEditorManager.getInstance(project).isFileOpen(file) &&
                EditorSettingsExternalizable.getInstance().areGutterIconsShown() &&
                TYPE_DECLARATION.containsMatchIn(psi.viewProvider.contents)) {
                entry?.task?.cancel()
                val next = Entry(revision)
                current = next
                next.task = scope.launch(Dispatchers.IO) { refresh(index, next) }
            }
            emptyMap()
        }
    }

    private suspend fun refresh(index: ConformanceIndex, entry: Entry) {
        delay(750.milliseconds)
        if (DumbService.isDumb(project) || !ProjectTrust.isTrusted(project)) return

        val revision = index.gutterRevision()
        synchronized(lock) {
            if (current !== entry) return
            // Opening an editor can finish indexing or start slangd during the debounce.
            entry.revision = revision
        }

        val matches = try {
            coroutineToIndicator {
                AnalysisDeadline.open().use { collectMatches(index.graphs()) }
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
            val changedFiles = synchronized(lock) {
                if (current !== entry || index.gutterRevision() != revision) return@withContext
                entry.matches = matches
                (publishedFiles + matches.keys).also { publishedFiles = matches.keys }
            }
            for (file in FileEditorManager.getInstance(project).openFiles) {
                if (!file.isValid || file.fileType !== SlangFileType || !file.isInLocalFileSystem ||
                    file.toNioPath().toAbsolutePath().normalize() !in changedFiles) continue
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@ImplementationMarkerAnalysis)
            }
        }
    }

    private fun collectMatches(graphs: List<ConformanceGraph>): Map<Path, Map<Int, List<Match>>> {
        val targets = mutableMapOf<Pair<NavigationSite, ImplementationMarkers.Direction>, MutableSet<NavigationSite>>()
        for (graph in graphs) {
            ProgressManager.checkCanceled()
            for ((site, implementations) in graph.implementations) {
                val matches = targets.getOrPut(site to ImplementationMarkers.Direction.IMPLEMENTATIONS, ::linkedSetOf)
                implementations.mapTo(matches, TargetSite::site)
            }
            for ((site, requirements) in graph.requirements) {
                val matches = targets.getOrPut(site to ImplementationMarkers.Direction.REQUIREMENTS, ::linkedSetOf)
                requirements.mapTo(matches, TargetSite::site)
            }
            for ((site, children) in graph.children) {
                val direction = if (site in graph.interfaces) {
                    ImplementationMarkers.Direction.IMPLEMENTATIONS
                } else {
                    ImplementationMarkers.Direction.SUBTYPES
                }
                targets.getOrPut(site to direction, ::linkedSetOf).addAll(children)
            }
            for ((site, parents) in graph.parents) {
                targets.getOrPut(site to ImplementationMarkers.Direction.SUPERTYPES, ::linkedSetOf).addAll(parents)
            }
        }
        return targets.mapNotNull { (key, sites) ->
            val (source, direction) = key
            sites.remove(source)
            if (sites.isEmpty()) null else Match(source, direction, sites)
        }.groupBy { it.source.path }.mapValues { (_, matches) -> matches.groupBy { it.source.offset } }
    }

    private fun unavailable(failure: Exception) {
        LOG.debug("Slang implementation gutter markers unavailable", failure)
    }

    private companion object {
        val TYPE_DECLARATION = Regex("""\b(interface|struct|class|enum|extension|__include|implementing)\b""")
        val LOG = Logger.getInstance(ImplementationMarkerAnalysis::class.java)
    }
}
