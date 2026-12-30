package slanglsp.editor.navigation.shaders

import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.Processor
import com.intellij.util.text.matching.MatchingMode
import javax.swing.JList
import javax.swing.ListCellRenderer
import slanglsp.SlangBundle.message

internal class ShaderSearchFactory : SearchEverywhereContributorFactory<ShaderNavigationItem>, DumbAware {
    override fun isAvailable(project: Project?): Boolean = project != null && !project.isDefault

    override fun createContributor(initEvent: AnActionEvent): SearchEverywhereContributor<ShaderNavigationItem> =
        ShaderSearch(checkNotNull(initEvent.project))
}

private val whitespace = Regex("\\s+")

private class ShaderSearch(private val project: Project) : SearchEverywhereContributor<ShaderNavigationItem>, DumbAware {
    override fun getSearchProviderId(): String = "SlangShaderSearch"
    override fun getGroupName(): String = message("search.shaders.tab")
    override fun getSortWeight(): Int = 350
    override fun isShownInSeparateTab(): Boolean = true
    override fun isEmptyPatternSupported(): Boolean = true
    override fun showInFindResults(): Boolean = false

    override fun fetchElements(
        pattern: String,
        progressIndicator: ProgressIndicator,
        consumer: Processor<in ShaderNavigationItem>,
    ) {
        progressIndicator.checkCanceled()
        if (project.isDisposed || !isShaderTab()) return

        val terms = pattern.trim().split(whitespace)
        val matchers = terms.map { NameUtil.buildMatcher("*$it", MatchingMode.IGNORE_CASE) }
        val scope = GlobalSearchScope.projectScope(project)
        val sources = withShaderSources(scope) { it } ?: return
        val first = terms.first()
        val keys = sequence {
            // A common stage or entry can fill the entire result page without enumerating the index.
            if (first.isNotEmpty()) yield(first)
            val remaining = mutableListOf<String>()
            runReadActionBlocking {
                sources.processNames({ key ->
                    progressIndicator.checkCanceled()
                    if (key != first && matchers.first().matches(key)) remaining.add(key)
                    true
                }, null)
            }
            remaining.sortWith(compareBy(
                { !it.equals(first, ignoreCase = true) },
                { !it.startsWith(first, ignoreCase = true) },
                { it },
            ))
            yieldAll(remaining)
        }

        val seen = mutableSetOf<Pair<VirtualFile, Int>>()
        try {
            for (key in keys) {
                progressIndicator.checkCanceled()
                if (project.isDisposed) return
                for ((file, symbols) in sources.files(key)) {
                    for (symbol in symbols) {
                        progressIndicator.checkCanceled()
                        if (matchers.size > 1) {
                            val names = symbol.searchNames(file.name)
                            if (!matchers.all { matcher -> names.any(matcher::matches) }) continue
                        }
                        if (!seen.add(file to symbol.offset)) continue
                        val item = runReadActionBlocking {
                            if (project.isDisposed || !file.isValid) null
                            else ShaderNavigationItem(project, file, symbol, searchResult = true)
                        }
                        if (item != null && !consumer.process(item)) return
                    }
                }
            }
        } catch (_: IndexNotReadyException) {
            // Indexing started between pages. The next request will use the live buffers.
        }
    }

    // All also calls separate-tab contributors. The standard Symbols provider already covers All.
    private fun isShaderTab(): Boolean {
        fun selected(): Boolean {
            val manager = SearchEverywhereManager.getInstance(project)
            return !manager.isShown || manager.selectedTabID == searchProviderId
        }

        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) return selected()
        if (application.isReadAccessAllowed) return false
        var active = false
        application.invokeAndWait({ active = !project.isDisposed && selected() }, ModalityState.any())
        return active
    }

    override fun getElementsRenderer(): ListCellRenderer<in ShaderNavigationItem> =
        object : ColoredListCellRenderer<ShaderNavigationItem>() {
            override fun customizeCellRenderer(
                list: JList<out ShaderNavigationItem>,
                value: ShaderNavigationItem,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean,
            ) {
                icon = value.getIcon(false)
                append(value.presentableText)
                append("  ${value.locationString}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }

    override fun processSelectedItem(selected: ShaderNavigationItem, modifiers: Int, searchText: String): Boolean {
        if (!selected.canNavigate()) return false
        selected.navigate(true)
        return true
    }
}
