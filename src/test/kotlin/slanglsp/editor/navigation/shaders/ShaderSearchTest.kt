package slanglsp.editor.navigation.shaders

import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SymbolSearchEverywhereContributor
import com.intellij.ide.projectView.PresentationData
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.ChooseByNameRegistry
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.AbstractProgressIndicatorBase
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Pair as PlatformPair
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport
import slanglsp.replaceAllText

internal class ShaderSearchTest {
    @Test
    fun nativeSymbolsMatchesEntryFileModuleAndStageAndOpensTheSelectedOccurrence() = withProject { fixture ->
        val project = fixture.project
        val text = """
            module sceneLighting;
            [shader("vertex")] float4 main() { return 0; }
            [shader("pixel")] float4 shadeSurface() { return 0; }
        """.trimIndent()
        lateinit var source: VirtualFile
        lateinit var symbols: SearchEverywhereContributor<Any>
        runInEdtAndWait {
            source = fixture.addFileToProject("render/GBuffer.slang", text).virtualFile
            fixture.addFileToProject("other/GBuffer.slang", """[shader("compute")] void main() {}""")
            fixture.addFileToProject("unrelated.txt", """[shader("compute")] void unrelated() {}""")
            symbols = registeredSymbols(fixture)
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        fun search(query: String) = symbols.lookup(query).filterIsInstance<ShaderNavigationItem>()
        val mains = search("main")
        assertEquals(2, mains.size) { mains.joinToString { "${it.file.path}: ${it.symbol}" } }
        assertEquals(2, mains.map { it.locationString }.distinct().size)
        assertTrue(search("unrelated").isEmpty())
        assertEquals(3, search("GBuff").count { it.file == source })
        assertEquals(4, search("GBuffer.slang").size)
        assertEquals(3, search("sceneLighting").size)
        assertEquals("shadeSurface", search("fragment").single().name)
        assertEquals("shadeSurface", search("pixel").single().name)
        val selection = symbols.search("shadeSurface", EmptyProgressIndicator()).single { unwrap(it) is ShaderNavigationItem }
        val target = unwrap(selection) as ShaderNavigationItem
        assertTrue("sceneLighting" in target.locationString)
        assertTrue("GBuffer.slang:3" in target.locationString)
        assertTrue("fragment" in target.presentableText)
        assertEquals(text.indexOf("shadeSurface"), target.symbol.offset)
        runInEdtAndWait {
            assertTrue(symbols.processSelectedItem(selection, 0, "shadeSurface"))
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            assertEquals(source, FileDocumentManager.getInstance().getFile(editor.document))
            assertEquals(text.indexOf("shadeSurface"), editor.caretModel.offset)
        }
    }

    @Test
    fun nativeSymbolsDeduplicatesShortPartialAndRepeatedQueriesWithoutRepeatingOtherResults() = withProject { fixture ->
        val project = fixture.project
        lateinit var symbols: SearchEverywhereContributor<Any>
        val other = object : NavigationItem {
            override fun getName(): String = "mainLight"
            override fun getPresentation() = PresentationData(name, null, null, null)
        }
        runInEdtAndWait {
            ChooseByNameContributor.SYMBOL_EP_NAME.point.registerExtension(object : ChooseByNameContributorEx {
                override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
                    processor.process(other.name)
                }

                override fun processElementsWithName(
                    name: String,
                    processor: Processor<in NavigationItem>,
                    parameters: FindSymbolParameters,
                ) {
                    if (name == other.name) processor.process(other)
                }
            }, fixture.testRootDisposable)
            symbols = registeredSymbols(fixture)
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        fun search(query: String) = symbols.lookup(query)
        val before = search("mainLight").filter { it === other }
        assertEquals(1, before.size)
        runInEdtAndWait {
            fixture.addFileToProject("mainLight.slang", """
                module mainLighting;
                [shader("mesh")] void mainLight() {}
                [shader("miss")] void mainLight() {}
            """.trimIndent())
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        for (query in listOf("m", "ma", "main", "ain", "mainLight", "m")) {
            val hits = search(query).filterIsInstance<ShaderNavigationItem>()
            assertEquals(3, hits.size, query)
            assertEquals(3, hits.map { it.symbol.offset }.distinct().size, query)
        }
        assertEquals(before, search("mainLight").filter { it === other })
    }

    @Test
    fun shaderTabCombinesTermsDeduplicatesAndStopsAtTheConsumerLimit() = withProject { fixture ->
        val project = fixture.project
        lateinit var tab: SearchEverywhereContributor<ShaderNavigationItem>
        runInEdtAndWait {
            fixture.addFileToProject("main.slang", """
                module main;
                [shader("compute")] void main() {}
                [shader("vertex")] void dispatch() {}
            """.trimIndent())
            fixture.addFileToProject("blur.slang", """[shader("compute")] void main() {}""")
            tab = registeredShaders(fixture)
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertTrue(tab.isShownInSeparateTab)
        assertTrue(tab is DumbAware)
        assertTrue(tab.isDumbAware)
        assertEquals(message("search.shaders.tab"), tab.groupName)
        assertEquals(4, tab.search("", EmptyProgressIndicator()).size)
        assertEquals(4, tab.search("main", EmptyProgressIndicator()).size)
        assertEquals(4, tab.search("m", EmptyProgressIndicator()).size)
        assertEquals(4, tab.search("ai", EmptyProgressIndicator()).size)
        val blur = tab.search("Compute BLUR main", EmptyProgressIndicator()).single()
        assertEquals("blur.slang", blur.file.name)
        assertEquals("dispatch", tab.search("main vertex", EmptyProgressIndicator()).single().name)
        assertTrue(tab.search("blur vertex", EmptyProgressIndicator()).isEmpty())

        var calls = 0
        tab.fetchElements("main", EmptyProgressIndicator()) {
            calls++
            false
        }
        assertEquals(1, calls)
        val canceled = EmptyProgressIndicator().apply { cancel() }
        assertThrows(ProcessCanceledException::class.java) { tab.search("main", canceled) }
    }

    @Test
    fun shaderTabStopsBeforeWalkingAWholeStageAndContinuesAcrossManyFiles() = withProject { fixture ->
        lateinit var tab: SearchEverywhereContributor<ShaderNavigationItem>
        runInEdtAndWait {
            val entries = (1..2048).joinToString("\n") { """[shader("compute")] void compute$it() {}""" }
            fixture.addFileToProject("large.slang", entries)
            repeat(36) { i ->
                fixture.addFileToProject("pass$i.slang", """[shader("geometry")] void main() {}""")
            }
            tab = registeredShaders(fixture)
        }
        IndexingTestUtil.waitUntilIndexesAreReady(fixture.project)
        var checks = 0
        val indicator = object : AbstractProgressIndicatorBase() {
            override fun checkCanceled() {
                super.checkCanceled()
                checks++
            }
        }
        var count = 0
        tab.fetchElements("compute", indicator) {
            assertFalse(ApplicationManager.getApplication().isReadAccessAllowed)
            ++count < 3
        }
        assertEquals(3, count)
        assertTrue(checks < 256, "Visited $checks candidates for three results")
        val all = tab.search("geometry", EmptyProgressIndicator())
        assertEquals(36, all.size)
        assertEquals(36, all.map { it.file }.distinct().size)
    }

    @Test
    fun replacesIndexedResultsAcrossUnsavedEditsAndLimitsDumbModeToLiveBuffers() = withProject { fixture ->
        val project = fixture.project
        val original = """[shader("compute")] void oldName() {}"""
        val updated = """module live; [shader("vertex")] void changed() {}"""
        lateinit var file: PsiFile
        lateinit var tab: SearchEverywhereContributor<ShaderNavigationItem>
        lateinit var symbols: SearchEverywhereContributor<Any>
        runInEdtAndWait {
            file = fixture.addFileToProject("draft.slang", original)
            fixture.addFileToProject("closed.slang", """[shader("fragment")] void closed() {}""")
            FileDocumentManager.getInstance().saveAllDocuments()
            tab = registeredShaders(fixture)
            symbols = registeredSymbols(fixture)
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val scope = GlobalSearchScope.projectScope(project)
        assertEquals("oldName", items(scope, "oldName").single().name)
        val documents = FileDocumentManager.getInstance()
        val psi = PsiDocumentManager.getInstance(project)
        val document = runReadActionBlocking { checkNotNull(psi.getDocument(file)) }
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText(updated) }
            assertFalse(psi.isCommitted(document))
            assertTrue(items(scope, "oldName").isEmpty())
            val item = items(scope, "changed").single()
            assertEquals(updated.indexOf("changed"), item.symbol.offset)
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "\n") }
            assertTrue(item.canNavigate())
            assertEquals(2, items(scope, "changed").single().symbol.line)
            psi.commitDocument(document)
            assertTrue(documents.isDocumentUnsaved(document))
        }
        assertTrue(items(scope, "oldName").isEmpty())
        assertEquals(2, items(scope, "live").size)
        assertEquals(1, items(scope, "closed").size)
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertTrue(items(scope, "closed").isEmpty())
            assertEquals("changed", items(scope, "vertex").single().name)
            assertTrue("changed" in names(scope))
            assertEquals("changed", tab.search("vertex", EmptyProgressIndicator()).single().name)
            assertTrue(tab.search("closed", EmptyProgressIndicator()).isEmpty())
            assertEquals("changed", symbols.lookup("vertex").filterIsInstance<ShaderNavigationItem>().single().name)
            assertTrue(symbols.lookup("closed").none { it is ShaderNavigationItem })
        }
        runInEdtAndWait {
            val previous = items(scope, "changed").single()
            WriteCommandAction.runWriteCommandAction(project) {
                document.insertString(previous.symbol.offset + "changed".length, "Again")
            }
            assertFalse(previous.canNavigate())
            WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText("void helper() {}") }
            psi.commitDocument(document)
        }
        assertTrue(items(scope, "draft.slang").isEmpty())
        assertTrue(items(scope, "changed").isEmpty())
    }

    @Test
    fun respectsFileScopesAndInvalidatesRenamedAndDeletedFiles() = withProject { fixture ->
        val project = fixture.project
        lateinit var file: VirtualFile
        runInEdtAndWait {
            file = fixture.addFileToProject("first.slang", """[shader("vertex")] void main() {}""").virtualFile
            fixture.addFileToProject("second.slang", """[shader("fragment")] void main() {}""")
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val scope = GlobalSearchScope.projectScope(project)
        assertEquals(2, items(scope, "main").size)
        val fileScope = runReadActionBlocking { GlobalSearchScope.fileScope(project, file) }
        assertEquals(file, items(fileScope, "main").single().file)
        val original = items(scope, "first.slang").single()
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { file.rename(this, "renamed.slang") }
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertTrue(items(scope, "first.slang").isEmpty())
        assertEquals(file, items(scope, "renamed.slang").single().file)
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { file.delete(this) }
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertFalse(original.canNavigate())
        assertEquals("second.slang", items(scope, "main").single().file.name)
    }

    private fun contributor(): ShaderSymbolContributor =
        ChooseByNameRegistry.getInstance().symbolModelContributors.filterIsInstance<ShaderSymbolContributor>().single()

    private fun registeredShaders(fixture: CodeInsightTestFixture): SearchEverywhereContributor<ShaderNavigationItem> {
        val factory = SearchEverywhereContributor.EP_NAME.extensionList.filterIsInstance<ShaderSearchFactory>().single()
        assertFalse(factory.isAvailable(null))
        assertTrue(factory.isAvailable(fixture.project))
        val tab = factory.createContributor(searchEvent(fixture.project))
        Disposer.register(fixture.testRootDisposable, tab)
        return tab
    }

    private fun registeredSymbols(fixture: CodeInsightTestFixture): SearchEverywhereContributor<Any> {
        val factory = SearchEverywhereContributor.EP_NAME.extensionList
            .filterIsInstance<SymbolSearchEverywhereContributor.Factory>().single()
        assertTrue(factory.isAvailable(fixture.project))
        val symbols = factory.createContributor(searchEvent(fixture.project))
        Disposer.register(fixture.testRootDisposable, symbols)
        return symbols
    }

    // IntelliJ's factory pairs each navigation item with its precomputed presentation.
    private fun unwrap(item: Any): Any = (item as? PlatformPair<*, *>)?.first ?: item

    private fun SearchEverywhereContributor<Any>.lookup(query: String) =
        search(query, EmptyProgressIndicator()).map(::unwrap)

    private fun names(scope: GlobalSearchScope): Set<String> = buildSet {
        contributor().processNames({ add(it) }, scope, null)
    }

    private fun items(scope: GlobalSearchScope, key: String): List<ShaderNavigationItem> = buildList {
        contributor().processElementsWithName(key, { add(it as ShaderNavigationItem) }, FindSymbolParameters.wrap(key, scope))
    }

    private fun searchEvent(project: Project): AnActionEvent = AnActionEvent.createEvent(
        SimpleDataContext.getProjectContext(project), null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null,
    )

    private fun withProject(test: (CodeInsightTestFixture) -> Unit) {
        val fixture = NativeServerSupport.isolatedFixture("ShaderSearch")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.disable(fixture.project)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            }
            test(fixture)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
