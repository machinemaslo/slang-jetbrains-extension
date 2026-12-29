package slanglsp.editor.navigation.gpu

import com.intellij.ide.util.scopeChooser.ScopeChooserCombo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchScopeUtil
import com.intellij.psi.search.SearchScope
import com.intellij.ui.awt.RelativePoint
import com.intellij.usageView.UsageInfo
import com.intellij.usages.FindUsagesProcessPresentation
import com.intellij.usages.Usage
import com.intellij.usages.UsageSearcher
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import com.intellij.usages.rules.MergeableUsage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.documentation.ShaderProperty
import slanglsp.editor.documentation.propertyLines
import slanglsp.editor.navigation.UsagePositionPresentation
import slanglsp.gpu.connections.query.NavigationTarget
import slanglsp.gpu.model.Link

/** Separate search so normal Slang Find Usages never includes GPU connections. */
internal class ConnectionUsages(
    private val source: SmartPsiElementPointer<PsiElement>,
    private val choices: ShaderConnections,
    private val scope: SearchScope = GlobalSearchScope.projectScope(source.project),
) {
    private val project = source.project
    private val symbol = choices.routes.first().source.name

    fun show(editor: Editor, anchor: RelativePoint): Future<out Collection<Usage>> {
        val first = CompletableFuture<List<ConnectionUsage>>()
        val pages = mutableListOf<List<ConnectionUsage>>()
        val remaining = choices.destinations.iterator()
        fun page(number: Int) {
            val job = project.service<InspectionTasks>().observe {
                if (number == pages.size) {
                    pages.add(withContext(Dispatchers.Default) {
                        buildList {
                            search(remaining).generate {
                                add(it as ConnectionUsage)
                                size < HISTORY_PAGE
                            }
                        }
                    })
                }
                val rows = pages[number]
                first.complete(rows)
                if (editor.isDisposed || project.isDisposed) return@observe
                if (number == 0 && rows.size == 1 && !remaining.hasNext()) {
                    rows.single().navigate(true)
                    return@observe
                }
                val items = buildList {
                    if (number > 0) add(-1)
                    addAll(0 until minOf(rows.size, HISTORY_PAGE))
                    if (number < pages.lastIndex || remaining.hasNext()) add(-2)
                    add(-3)
                    add(-4)
                }
                capturePopup(choices.title, items, { value ->
                    when (value) {
                        -1 -> CaptureRow(message("vision.previous"))
                        -2 -> CaptureRow(message("vision.next"))
                        -3 -> CaptureRow(message("gpu.nav.scope", scope.displayName))
                        -4 -> CaptureRow(message("gpu.nav.find"))
                        else -> rows[value].let { row ->
                            CaptureRow(row.file?.name.orEmpty(), listOf(row.computeText().joinToString("") { it.text }))
                        }
                    }
                }) { selected ->
                    if (project.isDisposed || editor.isDisposed) return@capturePopup
                    when (selected) {
                        -1 -> page(number - 1)
                        -2 -> page(number + 1)
                        -3 -> showDialog()?.show(editor, anchor)
                        -4 -> findUsages()
                        else -> rows[selected].navigate(true)
                    }
                }.show(anchor)
            }
            job.invokeOnCompletion { error -> if (error != null) first.completeExceptionally(error) }
        }
        page(0)
        return first
    }

    fun createUsageSearcher() = search(choices.destinations.iterator())

    private fun search(groups: Iterator<NavigationTarget>) = UsageSearcher { processor ->
        val links = runReadActionBlocking { source.element?.connections() } ?: return@UsageSearcher
        for (group in groups) {
            ProgressManager.checkCanceled()
            val destination = group.retaining(links) ?: continue
            val usage = runReadActionBlocking {
                val origin = source.element ?: return@runReadActionBlocking null
                val target = resolve(origin, destination) ?: return@runReadActionBlocking null
                if (!PsiSearchScopeUtil.isInScope(scope, target)) return@runReadActionBlocking null
                ConnectionUsage(source, target, destination.routes)
            }
            if (usage != null && !processor.process(usage)) break
        }
    }

    private fun findUsages() {
        val view = UsageViewPresentation().apply {
            tabText = "${choices.title}: $symbol"
            scopeText = scope.displayName
            searchString = symbol
        }
        val process = FindUsagesProcessPresentation(view).apply { isShowPanelIfOnlyOneUsage = false }
        UsageViewManager.getInstance(project).searchAndShowUsages(
            UsageTarget.EMPTY_ARRAY, ::createUsageSearcher, process, view, null,
        )
    }

    private fun showDialog(): ConnectionUsages? {
        val selector = ScopeChooserCombo(project, true, true, scope.displayName)
        val dialog = DialogBuilder(project).title(choices.title).centerPanel(selector)
        dialog.addDisposable(selector)
        if (!dialog.showAndGet()) return null
        return selector.selectedScope?.let(::withScope)
    }

    fun withScope(searchScope: SearchScope) = ConnectionUsages(source, choices, searchScope)
}

internal class ConnectionUsage(
    private val source: SmartPsiElementPointer<PsiElement>,
    target: PsiElement,
    val routes: List<Link>,
) : UsagePositionPresentation(UsageInfo(target)) {
    override fun computeIcon() = directionOf(routes.toSet()).icon

    override fun getTooltipText() = routes.joinToString("", "<html>", "</html>") { route ->
        val capture = route.runtime
        buildList {
            add(ShaderProperty(route.target.key.file, route.target.fact.name))
            add(ShaderProperty(message("vision.pass"), route.target.fact.entry))
            if (capture != null) {
                val events = buildList {
                    capture.writer?.let { add(it.event) }
                    addAll(capture.copies)
                    add(capture.read)
                }
                add(ShaderProperty(message("vision.capture"), capture.capture.substringAfterLast('/').substringAfterLast('\\')))
                add(ShaderProperty(message("vision.history"), events.joinToString(" → ")))
                add(ShaderProperty(message(if (route.verified) "gpu.captured" else "gpu.probable")))
            } else {
                add(ShaderProperty(message("vision.origin"), route.evidence.path.substringAfterLast('/')))
                add(ShaderProperty(message("vision.resource"), route.view))
                add(ShaderProperty(message(if (route.verified) "gpu.verified" else "gpu.nav.inferred")))
            }
        }.propertyLines(EditorColorsManager.getInstance().globalScheme).toString()
    }

    override fun merge(other: MergeableUsage) = false

    override fun isValid() = super.isValid() && runReadActionBlocking {
        val current = source.element?.connections().orEmpty()
        routes.any { it.verifiedDestination && it in current }
    }

    override fun navigate(requestFocus: Boolean) {
        if (isValid) super.navigate(requestFocus)
    }
}
