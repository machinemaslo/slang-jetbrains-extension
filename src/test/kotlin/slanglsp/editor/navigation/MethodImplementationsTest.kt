package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.ide.hierarchy.HierarchyNodeDescriptor
import com.intellij.ide.hierarchy.LanguageTypeHierarchy
import com.intellij.ide.hierarchy.TypeHierarchyBrowserBase
import com.intellij.icons.AllIcons
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.ui.UIUtil
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.NativeServerSupport
import slanglsp.replaceAllText
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

internal class MethodImplementationsTest {
    @Test
    fun sharedConformanceEdgesKeepMethodLabelsAndBatchSpecificMarkerDirections() {
        val path = Path.of("conformance.slang")
        val source = NavigationSite(path, 0, "source")
        val method = NavigationSite(path, 1, "method")
        val child = NavigationSite(path, 2, "child")
        val parent = NavigationSite(path, 3, "parent")
        val fragments = ConformanceGraph.Fragments()
        fun firstBatch() = ConformanceGraph.Builder().apply {
            markInterface(source)
            implementation(source, TargetSite(source, "self"))
            implementation(source, TargetSite(method, "specialized"))
            parent(child, source)
        }.build(fragments)
        val first = firstBatch()
        val duplicate = firstBatch()
        val second = ConformanceGraph.Builder().apply {
            requirement(source, TargetSite(method, "requirement"))
            parent(child, source)
            parent(source, parent)
        }.build(fragments)
        assertSame(first.sites(path), duplicate.sites(path))
        assertNotSame(first.sites(path), second.sites(path))
        val firstBatch = Path.of("a.slang")
        val view = ConformanceView().replace(mapOf(firstBatch to first, Path.of("b.slang") to second, Path.of("c.slang") to duplicate))
        assertTrue(view.isInterface(source))
        assertEquals(
            listOf(TargetSite(source, "self"), TargetSite(method, "specialized"), TargetSite(method, "requirement")),
            view.methods(source).toList(),
        )
        assertEquals(setOf(child), view.children(source).toSet())
        assertEquals(listOf(parent), view.parents(source).toList())
        assertEquals(
            mapOf(
                ImplementationMarkers.Direction.IMPLEMENTATIONS to setOf(method, child),
                ImplementationMarkers.Direction.REQUIREMENTS to setOf(method),
                ImplementationMarkers.Direction.SUBTYPES to setOf(child),
                ImplementationMarkers.Direction.SUPERTYPES to setOf(parent),
            ),
            view.markers(path).getValue(source.offset).associate { it.direction to it.targets },
        )
        val markers = view.markerSnapshot(path, null)
        val unrelatedPath = Path.of("unrelated.slang")
        val unrelated = ConformanceGraph.Builder().apply {
            markInterface(NavigationSite(unrelatedPath, 0, "Other"))
        }.build(fragments)
        val updated = view.replace(mapOf(unrelatedPath to unrelated))
        assertSame(markers, updated.markerSnapshot(path, markers))

        val replaced = view.replace(mapOf(firstBatch to null))
        assertNotSame(markers, replaced.markerSnapshot(path, markers))
        assertTrue(replaced.isInterface(source), "Another batch still provides the interface fragment")
        assertSame(replaced, replaced.replace(emptyMap()))
        assertEquals(view.methods(source).toSet(), replaced.methods(source).toSet())
    }

    @Test
    fun sharingConformanceFragmentsPreservesEdgeOrderAndMethodLabels() {
        val path = Path.of("conformance.slang")
        val source = NavigationSite(path, 0, "source")
        val method = NavigationSite(path, 1, "method")
        val fragments = ConformanceGraph.Fragments()
        fun build(vararg labels: String) = ConformanceGraph.Builder().apply {
            for (label in labels) implementation(source, TargetSite(method, label))
        }.build(fragments)

        val first = build("first", "second")
        val reordered = build("second", "first")
        val relabeled = build("first", "third")
        assertNotSame(first.sites(path), reordered.sites(path))
        assertNotSame(first.sites(path), relabeled.sites(path))
        val view = ConformanceView().replace(mapOf(Path.of("a.slang") to reordered, Path.of("b.slang") to first, Path.of("c.slang") to relabeled))
        assertEquals(
            listOf(TargetSite(method, "second"), TargetSite(method, "first"), TargetSite(method, "third")),
            view.methods(source).toList(),
        )
    }

    @Test
    @Timeout(60)
    fun keepsConformanceMarkersAndLiveSymbolsAcrossUnrelatedPsiCommits() {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceWithUnrelatedJava")
        lateinit var shader: PsiFile
        lateinit var unrelated: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    shader = fixture.addFileToProject("contract.slang", """
                        module contract;
                        public interface IValue { int getValue(); }
                        public struct Value : IValue { public int getValue() { return 1; } }
                    """.trimIndent() + "\n")
                    unrelated = fixture.addFileToProject("Unrelated.java", "class Unrelated {}")
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
                FileEditorManager.getInstance(fixture.project).openFile(shader.virtualFile, true)
            }
            val project = fixture.project
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            NativeServerSupport.awaitLiveSymbols(shader)
            val documents = PsiDocumentManager.getInstance(project)
            val buffer = runReadActionBlocking { checkNotNull(documents.getDocument(shader)) }
            val analysis = project.service<ImplementationMarkerAnalysis>()
            fun markers(refresh: Boolean) = runReadActionBlocking { analysis.targets(shader, refresh) }
            fun symbols() = checkNotNull(
                DocumentSymbolRequests.get(shader, buffer, buffer.modificationStamp, batch = false).get(10, TimeUnit.SECONDS),
            )
            val previousMarkers = checkNotNull(NativeServerSupport.awaitResult { markers(true).takeIf { it.isNotEmpty() } })
            val previousSymbols = symbols()
            val psi = PsiModificationTracker.getInstance(project)
            val stamp = psi.modificationCount

            runInEdtAndWait {
                val java = checkNotNull(documents.getDocument(unrelated))
                WriteCommandAction.runWriteCommandAction(project) {
                    java.insertString(0, "// changed in memory\n")
                    documents.commitDocument(java)
                }
            }
            assertTrue(psi.modificationCount > stamp)
            assertSame(previousMarkers, markers(false))
            assertSame(previousSymbols, symbols())

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    buffer.insertString(0, "// changed shader\n")
                    documents.commitDocument(buffer)
                }
            }
            assertTrue(markers(false).isEmpty())
            assertNotSame(previousSymbols, symbols())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun playgroundMarkerInterfaceNavigatesToItsConformingStruct() {
        val fixture = NativeServerSupport.isolatedFixture("MarkerInterfaceImplementation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val diskText = StringUtil.convertLineSeparators(
                Files.readString(Path.of("dev/playground/implementing/same_file.slang")),
                "\r\n",
            )
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("same_file.slang", diskText)
                    fixture.tempDirPath
                }
            }
            val declaration = site(file, "IValue {}")
            val implementation = site(file, "SampleValue")
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                val markers = conformanceMarkers(fixture, "gutter.conformance.to.implementations", "gutter.conformance.to.supertypes")
                    .associateBy { it.element?.textOffset }
                val down = markers.getValue(declaration.second)
                val up = markers.getValue(implementation.second)
                assertEquals(AllIcons.Gutter.ImplementedMethod, down.createGutterRenderer().icon)
                assertEquals(AllIcons.Gutter.ImplementingMethod, up.createGutterRenderer().icon)
                assertEquals(implementation.second, down.createGotoRelatedItems().single().element?.textOffset)
                assertEquals(declaration.second, up.createGotoRelatedItems().single().element?.textOffset)
                clickMarker(fixture, down)
                PlatformTestUtil.waitWithEventsDispatching(
                    "The implementation gutter icon selects SampleValue",
                    { fixture.editor.caretModel.offset == implementation.second },
                    10,
                )
                clickMarker(fixture, up)
                PlatformTestUtil.waitWithEventsDispatching(
                    "The supertype gutter icon selects IValue",
                    { fixture.editor.caretModel.offset == declaration.second },
                    10,
                )

                val analysis = fixture.project.service<ImplementationMarkerAnalysis>()
                val index = fixture.project.service<ConformanceIndex>()
                val revision = index.gutterRevision()
                val job = Job()
                val pending = ImplementationMarkerAnalysis(fixture.project, CoroutineScope(job))
                try {
                    assertTrue(pending.targets(file, refresh = true).isEmpty())
                    val refresh = job.children.single()
                    val editors = FileEditorManager.getInstance(fixture.project)
                    editors.closeFile(file.virtualFile)
                    assertFalse(editors.isFileOpen(file.virtualFile))
                    assertEquals(revision, index.gutterRevision())
                    assertTrue(refresh.isCancelled)
                    assertTrue(analysis.targets(file, refresh = false).isEmpty())
                } finally {
                    job.cancel()
                    Disposer.dispose(pending)
                }
            }
            assertEquals(setOf(implementation), targets(file, declaration.second))
            assertEquals(setOf(declaration), targets(file, implementation.second))
            val documentText = runReadActionBlocking { file.text }
            assertEquals(setOf(implementation), targets(file, documentText.indexOf("IValue", implementation.second)))
            assertEquals(setOf(implementation), targets(file, documentText.lastIndexOf("IValue")))
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                fixture.editor.caretModel.moveToOffset(declaration.second)
                fixture.performEditorAction(IdeActions.ACTION_GOTO_IMPLEMENTATION)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Go to Implementation selects SampleValue",
                    { fixture.editor.caretModel.offset == implementation.second },
                    15,
                )
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val manager = PsiDocumentManager.getInstance(fixture.project)
                    val document = fixture.editor.document
                    val start = document.text.indexOf(" : IValue", implementation.second)
                    document.deleteString(start, start + " : IValue".length)
                    manager.commitDocument(document)
                }
                val analysis = fixture.project.service<ImplementationMarkerAnalysis>()
                assertTrue(analysis.targets(file, refresh = false).isEmpty())
                val tooltip = SlangBundle.message("gutter.conformance.to.supertypes")
                assertTrue(fixture.findGuttersWithAsyncRefresh().filterIsInstance<GutterIconRenderer>().none { it.tooltipText == tooltip })
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun overlapsSiblingCompilesButStopsThemBeforeProbesOrCleanup(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceParallelSplit")
        val sdk = Files.createDirectory(temp.resolve("sdk"))
        val state = Files.createDirectory(temp.resolve("calls"))
        val block = Files.createFile(state.resolve("block"))
        val installed = Path.of(TestDependencies.slangd()).toRealPath().resolveSibling("slangc")
        fun shellPath(path: Path) = "'" + path.toString().replace("'", "'\"'\"'") + "'"
        val compiler = Files.writeString(sdk.resolve("slangc"), $$$"""
            #!/bin/sh
            state=$$${shellPath(state)}
            real=$$${shellPath(installed)}
            depfile=
            previous=
            for argument do
                if [ "$previous" = -depfile ]; then depfile=$argument; fi
                previous=$argument
            done
            case "$previous" in
                */healthy.slang) root=healthy; peer=broken ;;
                */broken.slang) root=broken; peer=healthy ;;
                *) exec "$real" "$@" ;;
            esac
            if [ -f "$state/$root.ready" ]; then
                touch "$state/probe-started"
                if [ ! -f "$state/$peer.done" ]; then
                    touch "$state/probe-overlapped"
                    exit 1
                fi
                exec "$real" "$@"
            fi
            printf '%s\n%s\n' "$$" "$depfile" > "$state/$root.tmp"
            mv "$state/$root.tmp" "$state/$root.ready"
            if [ -f "$state/block" ]; then exec sleep 30; fi
            remaining=100
            while [ ! -f "$state/$peer.ready" ]; do
                if [ "$remaining" -eq 0 ]; then exit 1; fi
                remaining=$((remaining - 1))
                sleep 0.05
            done
            if [ "$root" = broken ]; then
                while [ ! -f "$state/healthy.done" ]; do sleep 0.05; done
                sleep 0.25
            fi
            "$real" "$@"
            result=$?
            touch "$state/$root.done"
            exit "$result"
        """.trimIndent() + "\n")
        val server = Files.writeString(sdk.resolve("slangd"), "Only compiler requests are used in this test.")
        assertTrue(compiler.toFile().setExecutable(true))
        assertTrue(server.toFile().setExecutable(true))
        runInEdtAndWait { fixture.setUp() }

        try {
            lateinit var healthy: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, server.toString()) {
                    healthy = fixture.addFileToProject(
                        "healthy.slang", "module healthy;\npublic interface Contract {}\npublic struct Working : Contract {}\n",
                    )
                    fixture.addFileToProject("broken.slang", "module broken;\npublic interface Broken { MissingType value(); }\n")
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
            }
            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val ready = listOf(state.resolve("healthy.ready"), state.resolve("broken.ready"))
            val indicator = EmptyProgressIndicator()
            val interrupted = CompletableFuture.supplyAsync {
                ProgressManager.getInstance().runProcess(Computable { view() }, indicator)
            }
            try {
                runInEdtAndWait {
                    PlatformTestUtil.waitWithEventsDispatching("Both sibling compilers started", { ready.all(Files::exists) }, 10)
                    val manager = PsiDocumentManager.getInstance(fixture.project)
                    val document = checkNotNull(manager.getDocument(healthy))
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.insertString(document.textLength, "// Edited during compilation\n")
                        manager.commitDocument(document)
                    }
                }
                val failure = assertThrows(ExecutionException::class.java) { interrupted.get(10, TimeUnit.SECONDS) }
                assertTrue(failure.cause is ProcessCanceledException)
                val calls = ready.map(Files::readAllLines)
                assertEquals(2, calls.map { Path.of(it[1]).parent }.distinct().size)
                for ((pid, depfile) in calls) {
                    val running = ProcessHandle.of(pid.toLong()).filter(ProcessHandle::isAlive).isPresent
                    assertFalse(running, "Compiler process $pid is still running")
                    assertFalse(Files.exists(Path.of(depfile).parent))
                }
            } finally {
                indicator.cancel()
                interrupted.handle<Void?> { _, _ -> null }.get(15, TimeUnit.SECONDS)
            }

            Files.delete(block)
            ready.forEach(Files::delete)
            val recovered = view()
            val contract = NavigationSite(healthy.virtualFile.toNioPath(), site(healthy, "Contract").second, "Contract")
            assertEquals(listOf("Working"), recovered.children(contract).map(NavigationSite::name).toList())
            assertTrue(Files.exists(state.resolve("probe-started")))
            assertFalse(Files.exists(state.resolve("probe-overlapped")))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun keepsSameDirectoryBatchesAcrossMembershipAndDisplaySettingChanges() {
        val fixture = NativeServerSupport.isolatedFixture("SameDirectoryConformance")
        val roots = mutableListOf<PsiFile>()
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    for (n in 10..25) {
                        roots.add(fixture.addFileToProject("entry_$n.slang", "module entry_$n; public interface Contract$n {}"))
                    }
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.loadState(settings.state.copy(enableSearchingSubDirectoriesOfWorkspace = false))
            }

            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val initial = view()
            val originalGraphs = initial.graphs
            assertEquals(2, originalGraphs.size)
            val revision = index.gutterRevision()
            runInEdtAndWait {
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.loadState(settings.state.copy(clangFormatStyle = "LLVM", enableInlayHints = false))
                ServerSettings.notifySettingsChanged(fixture.project)
            }
            assertEquals(revision, index.gutterRevision())
            assertSame(initial, view(), "Display-only settings must not recompile the batches")

            runInEdtAndWait {
                fixture.addFileToProject("aaa.slang", "module aaa; public interface First {}")
            }
            val expanded = view()
            assertEquals(3, expanded.graphs.size)
            assertTrue(expanded.graphs.containsAll(originalGraphs), "An earlier filename must not shift full batches")

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { roots.first().virtualFile.delete(this) }
            }
            val reduced = view()
            assertEquals(3, reduced.graphs.size)
            assertTrue(originalGraphs.last() in reduced.graphs, "Removal must preserve the other batch in the directory")
            assertFalse(originalGraphs.first() in reduced.graphs)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(75)
    fun genericsPropertiesReverseNavigationAndTypeHierarchyShareVerifiedResults() {
        val fixture = NativeServerSupport.isolatedFixture("SlangConformances")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var api: PsiFile
            lateinit var code: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    api = fixture.addFileToProject("api.slang", """
                        module api;
                        public interface IValue {
                            T copy<T>(T value);
                            property int level { get; set; }
                            property int number;
                            __subscript(int i) -> int { get; set; }
                            static int make();
                        }
                        public interface IChild : IValue {}
                        public interface IOther { T copy<T>(T value); }
                    """.trimIndent())
                    code = fixture.addFileToProject("value.slang", """
                        module value;
                        import api;
                        public struct Value { int number; }
                        public extension Value : IChild, IOther {
                            public U copy<U>(U value) { return value; }
                            public property int level { get {return 1;} set {} }
                            public __subscript(int i) -> int { get {return i;} set { } }
                            public static int make() { return 1; }
                        }
                    """.trimIndent())
                    fixture.addFileToProject("broken.slang", "module broken;\nstruct Broken { Invalid type; }")
                    fixture.tempDirPath
                }
            }
            fun at(file: PsiFile, text: String) = site(file, text).second
            fun supers(file: PsiFile, text: String): Set<Pair<String, Int>> {
                val leaf = runReadActionBlocking { checkNotNull(file.findElementAt(at(file, text))) }
                return sites(ConformanceNavigation.targets(leaf, GlobalSearchScope.projectScope(fixture.project),
                    ConformanceNavigation.Direction.SUPERTYPES))
            }
            val method = site(code, "copy<U>")
            val first = site(api, "copy<T>")
            val last = runReadActionBlocking { api.name to api.text.lastIndexOf("copy<T>") }
            assertEquals(setOf(method), targets(api, first.second))
            assertEquals(setOf(first, last), targets(code, method.second))
            assertEquals(setOf(site(code, "get {")), targets(api, at(api, "get;")))
            assertEquals(setOf(site(api, "set;")), targets(code, at(code, "set {}")))
            assertEquals(setOf(site(code, "get {"), site(code, "set {}")), targets(api, at(api, "level")))
            assertEquals(setOf(site(api, "get;"), site(api, "set;")), targets(code, at(code, "level")))
            assertEquals(setOf(site(code, "number")), targets(api, at(api, "number")))
            assertEquals(setOf(site(api, "number")), targets(code, at(code, "number")))
            assertEquals(setOf(site(code, "get {return i;"), site(code, "set { }")), targets(api, at(api, "__subscript")))
            assertEquals(setOf(site(api, "make()")), targets(code, at(code, "make()")))
            assertEquals(setOf(site(api, "IChild"), site(code, "Value {")), targets(api, at(api, "IValue")))
            assertEquals(setOf(site(api, "IChild"), site(api, "IOther")), supers(code, "Value {"))
            assertEquals(setOf(site(api, "IValue")), supers(api, "IChild"))
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(api.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(api.virtualFile, true)
                val markers = conformanceMarkers(fixture, "gutter.conformance.to.implementations")
                val generic = markers.single { it.element?.textOffset == first.second }
                assertEquals(method.second, generic.createGotoRelatedItems().single().element?.textOffset)
                fixture.editor.caretModel.moveToOffset(at(api, "IValue"))
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.PSI_FILE, api)
                    .add(CommonDataKeys.EDITOR, fixture.editor)
                    .build()
                val provider = LanguageTypeHierarchy.INSTANCE.forLanguage(api.language) as TypeHierarchy
                val browser = provider.createHierarchyBrowser(checkNotNull(provider.getTarget(context))) as TypeHierarchyBrowserBase
                try {
                    provider.browserActivated(browser)
                    var branch: Pair<JTree, TreePath>? = null
                    PlatformTestUtil.waitWithEventsDispatching("Type hierarchy displays the direct child interface", {
                        branch = UIUtil.findComponentsOfType(browser.component, JTree::class.java).firstNotNullOfOrNull { tree ->
                            val path = (0 until tree.rowCount).asSequence().mapNotNull(tree::getPathForRow)
                                .firstOrNull { it.lastPathComponent.toString().startsWith("IChild") }
                            path?.let { tree to it }
                        }
                        branch != null
                    }, 12)
                    val (tree, child) = checkNotNull(branch)
                    val descriptor = (child.lastPathComponent as DefaultMutableTreeNode).userObject as HierarchyNodeDescriptor
                    assertFalse(tree.model.isLeaf(child.lastPathComponent))
                    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                    assertNull(descriptor.cachedChildren, "Rendering an expander must not validate the branch")

                    tree.expandPath(child)
                    PlatformTestUtil.waitWithEventsDispatching("Expanding the branch displays its implementation", {
                        (0 until tree.rowCount).asSequence().mapNotNull(tree::getPathForRow).any { path ->
                            path.parentPath == child && path.lastPathComponent.toString().startsWith("Value")
                        }
                    }, 12)
                } finally {
                    Disposer.dispose(browser)
                }
                fixture.configureFromExistingVirtualFile(code.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(code.virtualFile, true)
                val reverse = conformanceMarkers(fixture, "gutter.conformance.to.requirements")
                    .single { it.element?.textOffset == method.second }
                assertEquals(setOf(first.second, last.second), reverse.createGotoRelatedItems().map { it.element?.textOffset }.toSet())
            }
            // Unsaved implementation edit removes one conformance and moves the method.
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val manager = PsiDocumentManager.getInstance(fixture.project)
                    val document = checkNotNull(manager.getDocument(code))
                    document.replaceAllText("\n" + document.text.replace("IChild, IOther", "IChild"))
                    manager.commitDocument(document)
                }
            }
            assertEquals(setOf(first), targets(code, at(code, "copy<U>")))
            assertEquals(emptySet<Pair<String, Int>>(), targets(api, last.second))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun usesExactWitnessesAcrossOverloadsExtensionsAndInheritedConformances() {
        val fixture = NativeServerSupport.isolatedFixture("MethodImplementations")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var contract: PsiFile
            lateinit var implementation: PsiFile
            lateinit var inherited: PsiFile
            lateinit var callers: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject("separate/other.slang", "module other; public interface Unrelated {}")
                    contract = fixture.addFileToProject(
                        "contract.slang",
                        """
                        module contract;
                        public interface IShade {
                            associatedtype Input;
                            int shade(float x);
                            int shade(Input x);
                            int alpha() { return 7; }
                        }
                        """.trimIndent(),
                    )
                    fixture.addFileToProject(
                        "adapters.slang",
                        "module adapters;\nimport contract;\n__include \"parts ü/impl.slang\";\n",
                    )
                    implementation = fixture.addFileToProject(
                        "parts ü/impl.slang",
                        """
                        implementing adapters;
                        public struct Added {}
                        public extension Added : IShade {
                            typealias Input = int;
                            public int shade(int x) { return x; }
                            public int shade(float x) { return 1; }
                            override int alpha() { return 2; }
                        }
                        struct Decoy { int shade(int x) { return x; } }
                        """.trimIndent(),
                    )
                    fixture.addFileToProject(
                        "child_types.slang",
                        "module child_types;\nimport contract;\npublic interface Child : IShade {}\n",
                    )
                    inherited = fixture.addFileToProject(
                        "inherited.slang",
                        """
                        module inherited;
                        import child_types;
                        struct Inherited<T> : Child {
                            typealias Input = int;
                            int shade(float x) { return 3; }
                            int shade(int x) { return x; }
                        }
                        """.trimIndent(),
                    )
                    callers = fixture.addFileToProject(
                        "callers.slang",
                        """
                        module callers;
                        import contract;
                        int callFloat<T : IShade>(T value, float arg) { return value.shade(arg); }
                        """.trimIndent(),
                    )
                    fixture.tempDirPath
                }
                FileDocumentManager.getInstance().saveAllDocuments()
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val manager = PsiDocumentManager.getInstance(fixture.project)
                    val document = checkNotNull(manager.getDocument(implementation))
                    document.insertString(document.text.indexOf("public int shade(int"), "\n/*é🙂*/ ")
                    manager.commitDocument(document)
                }
            }

            val index = fixture.project.service<ConformanceIndex>()
            val start = CyclicBarrier(2)
            val builds = List(2) {
                CompletableFuture.supplyAsync {
                    start.await(5, TimeUnit.SECONDS)
                    AnalysisDeadline.open().use { index.view() }
                }
            }
            val (firstBuild, secondBuild) = builds.map { it.get(15, TimeUnit.SECONDS) }
            assertTrue(firstBuild.graphs.isNotEmpty())
            assertSame(firstBuild, secondBuild)

            val intTargets = setOf(site(implementation, "shade(int"), site(inherited, "shade(int"))
            val floatTargets = setOf(site(implementation, "shade(float"), site(inherited, "shade(float"))
            val intOffset = site(contract, "shade(Input").second
            val first = elements(contract, intOffset)
            assertEquals(intTargets, sites(first))
            assertEquals(first.toSet(), elements(contract, intOffset).toSet())
            runReadActionBlocking {
                assertEquals(
                    setOf("Added.shade", "Inherited.shade"),
                    first.mapTo(linkedSetOf()) { (it as NavigationItem).presentation?.presentableText },
                )
            }
            assertEquals(floatTargets, targets(contract, site(contract, "shade(float").second))
            assertEquals(floatTargets, targets(callers, site(callers, "shade(arg").second))
            assertEquals(setOf(site(contract, "shade(Input")), targets(implementation, site(implementation, "shade(int").second))
            val warmed = AnalysisDeadline.open().use {
                val view = index.view()
                val path = contract.virtualFile.toNioPath().toAbsolutePath().normalize()
                val markers = view.markers(path)
                assertTrue(markers.isNotEmpty())
                val repeated = index.view()
                assertSame(view, repeated)
                assertEquals(markers, repeated.markers(path))
                view
            }
            val unchanged = warmed.graphs.single { graph -> graph.paths.any { it.fileName.toString() == "other.slang" } }
            val defaultTargets = setOf(site(contract, "alpha()"), site(implementation, "alpha()"))
            assertEquals(defaultTargets, targets(contract, site(contract, "alpha()").second))
            val decoy = runReadActionBlocking { implementation.text.lastIndexOf("shade(int") }
            assertEquals(emptySet<Pair<String, Int>>(), targets(implementation, decoy))
            // Invalidate the published view before PSI commits the edited dependency.
            val documents = PsiDocumentManager.getInstance(fixture.project)
            val doc = runReadActionBlocking { checkNotNull(documents.getDocument(contract)) }
            val beforeEdit = index.gutterRevision()
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    doc.insertString(0, "\n")
                    assertFalse(documents.isCommitted(doc))
                    assertTrue(index.gutterRevision().sources.changes > beforeEdit.sources.changes)
                }
            }
            val updated = AnalysisDeadline.open().use { index.view() }
            assertNotSame(warmed, updated)
            assertTrue(unchanged in updated.graphs)
            runInEdtAndWait { documents.commitDocument(doc) }
            assertEquals(setOf(contract.name to intOffset + 1), targets(inherited, site(inherited, "shade(int").second))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun keepsUnchangedConformanceBatchesWhenAProjectSourceIsAddedAndRemoved() {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceSourceMembership")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var api: PsiFile
            lateinit var implementation: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    api = fixture.addFileToProject("api.slang", "module api; public interface Contract {}")
                    implementation = fixture.addFileToProject(
                        "child/implementation.slang",
                        "module implementation; import api; public struct Implementation : Contract {}",
                    )
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.loadState(settings.state.copy(enableSearchingSubDirectoriesOfWorkspace = false))
            }

            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val contract = NavigationSite(api.virtualFile.toNioPath(), site(api, "Contract").second, "Contract")
            val initial = view()
            val originalGraphs = initial.graphs
            assertEquals(listOf("Implementation"), initial.children(contract).map(NavigationSite::name).toList())
            assertEquals(2, originalGraphs.size)

            lateinit var added: PsiFile
            runInEdtAndWait {
                added = fixture.addFileToProject("other/unrelated.slang", "module unrelated; public struct Unrelated {}")
            }
            assertEquals(originalGraphs, view().graphs, "A standalone struct does not need its own compiler batch")
            runInEdtAndWait {
                val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(added))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(document.textLength, "\npublic interface Contract {}\n")
                }
            }
            val expanded = view()
            assertEquals(3, expanded.graphs.size)
            assertTrue(expanded.graphs.containsAll(originalGraphs), "Adding an unrelated root keeps both compiled batches")

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { added.virtualFile.delete(this) }
            }
            assertEquals(originalGraphs, view().graphs, "Removing the unrelated root only retires its batch")

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { implementation.virtualFile.delete(this) }
            }
            val withoutImplementation = view()
            assertTrue(withoutImplementation.children(contract).none())
            assertTrue(withoutImplementation.graphs.single() in originalGraphs)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun recompilesPreviouslySkippedIncludersWhenAConstantHeaderGainsCode() {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceConstantHeader")
        lateinit var header: PsiFile
        lateinit var source: PsiFile
        val constants = "#pragma once\n#define DERIVE 0\n"
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    header = fixture.addFileToProject("settings.slangh", constants)
                    source = fixture.addFileToProject("value.slang", """
                        #include "settings.slangh"
                        public struct Value {}
                        #if DERIVE
                        EXTEND Value : Contract {}
                        #endif
                    """.trimIndent() + "\n")
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
            }

            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            assertTrue(view().graphs.isEmpty(), "A shader with only a numeric include has no conformance batch")

            fun editHeader(text: String) {
                runInEdtAndWait {
                    val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(header))
                    WriteCommandAction.runWriteCommandAction(fixture.project) { document.replaceAllText(text) }
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
                }
            }
            editHeader("#pragma once\n#define DERIVE 1\n#define EXTEND extension\npublic interface Contract {}\n")
            val value = NavigationSite(source.virtualFile.toNioPath(), site(source, "Value").second, "Value")
            val contract = NavigationSite(header.virtualFile.toNioPath(), site(header, "Contract").second, "Contract")
            assertEquals(listOf(contract), view().parents(value).toList())

            editHeader(constants)
            assertTrue(view().graphs.isEmpty(), "Restoring the constant header drops its includer's batch")
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun retriesTheOriginalBatchAfterAnUnsavedEditToAnIncludedShader() {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceBatchRecovery")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var api: PsiFile
            lateinit var part: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    api = fixture.addFileToProject("api.slang", "module api;\npublic interface Contract {}\n")
                    fixture.addFileToProject(
                        "working.slang",
                        "module working;\nimport api;\npublic struct Working : Contract {}\n",
                    )
                    fixture.addFileToProject("broken.slang", "module broken;\n__include broken_part;\n")
                    part = fixture.addFileToProject(
                        "broken_part.slang",
                        "implementing broken;\nimport api;\npublic struct Recovered : Contract { MissingType value; }\n",
                    )
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
            }

            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val contract = NavigationSite(api.virtualFile.toNioPath().toAbsolutePath().normalize(), site(api, "Contract").second, "Contract")
            fun conformers(view: ConformanceView) = view.children(contract).map(NavigationSite::name).toSet()

            val split = view()
            val repeated = view()
            assertEquals(2, split.graphs.size)
            assertEquals(setOf("Working"), conformers(split))
            assertNotSame(split, repeated)
            split.graphs.zip(repeated.graphs).forEach { (first, next) -> assertSame(first, next) }

            val beforeEdit = index.gutterRevision().sources.index
            fun changeType(from: String, to: String) {
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        val manager = PsiDocumentManager.getInstance(fixture.project)
                        val document = checkNotNull(manager.getDocument(part))
                        val offset = document.text.indexOf("$from value")
                        document.replaceString(offset, offset + from.length, to)
                        manager.commitDocument(document)
                        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
                    }
                }
                assertEquals(beforeEdit, index.gutterRevision().sources.index, "The edit did not change structure or settings")
            }

            changeType("MissingType", "int")
            val merged = view()
            assertEquals(1, merged.graphs.size, "The original batch should succeed")
            assertEquals(setOf("Working", "Recovered"), conformers(merged))
            assertSame(merged, view())

            changeType("int", "MissingType")
            val splitAgain = view()
            assertEquals(setOf("Working"), conformers(splitAgain))
            assertTrue(splitAgain.graphs.none { it in split.graphs }, "Publishing the merged batch must evict the old leaves")

            changeType("MissingType", "int")
            runInEdtAndWait {
                fixture.addFileToProject(
                    "new_shader.slang",
                    "module new_shader;\nimport api;\npublic struct Added : Contract {}\n",
                )
            }
            val expanded = view()
            assertNotSame(merged, expanded)
            assertEquals(setOf("Working", "Recovered", "Added"), conformers(expanded))
            assertSame(expanded, view())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun reusesVerifiedExternalInputsAndRebuildsAfterAnEditOrShadowing(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceExternalInputs")
        runInEdtAndWait { fixture.setUp() }
        try {
            val installed = Path.of(TestDependencies.slangd()).toRealPath()
            val sdk = Files.createDirectory(temp.resolve("sdk"))
            val calls = Files.createFile(sdk.resolve("calls"))
            val compiler = sdk.resolve("slangc")
            fun shellPath(path: Path) = "'" + path.toString().replace("'", "'\"'\"'") + "'"
            Files.writeString(
                compiler,
                "#!/bin/sh\nprintf '%s\\n' compile >> ${shellPath(calls)}\nexec ${shellPath(installed.resolveSibling("slangc"))} \"$@\"\n",
            )
            val server = Files.writeString(sdk.resolve("slangd"), "Only compiler requests are used in this test.")
            assertTrue(compiler.toFile().setExecutable(true))
            assertTrue(server.toFile().setExecutable(true))

            val includes = Files.createDirectory(temp.resolve("includes"))
            val defaults = Files.createDirectory(includes.resolve("options"))
            val header = Files.writeString(defaults.resolve("switches.h"), "#define ENABLED 1\n")
            val modified = FileTime.fromMillis(123456000)
            Files.setLastModifiedTime(header, modified)
            val overrides = Path.of(fixture.tempDirPath, "options")
            val searchPaths = List(12) { Files.createDirectory(temp.resolve("empty-$it")) } + listOf(includes)
            // These inactive lookups can miss in every search directory without making the batch uncacheable.
            val unusedIncludes = (1..48).joinToString("\n") { "#include <unused-$it.h>" }
            lateinit var source: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, server.toString()) {
                    source = fixture.addFileToProject("sample.slang", """
                        module sample;
                        #include <options/switches.h>
                        #if ENABLED
                        public interface Contract {}
                        public struct Implementation : Contract {}
                        #endif
                        public int alwaysPresent() { return 1; }
                    """.trimIndent() + "\n#if 0\n$unusedIncludes\n#endif\n")
                    FileDocumentManager.getInstance().saveAllDocuments()
                    includes.toString()
                }
                val settings = ProjectSettings.getInstance(fixture.project)
                val paths = searchPaths.mapTo(mutableListOf<String?>(), Path::toString)
                settings.loadState(settings.state.copy(additionalIncludePaths = paths))
            }
            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val contract = NavigationSite(source.virtualFile.toNioPath(), site(source, "Contract").second, "Contract")
            fun conformers(view: ConformanceView) = view.children(contract).map(NavigationSite::name).toList()

            val first = view()
            assertEquals(listOf("Implementation"), conformers(first))
            assertSame(first, view())
            assertEquals(2, Files.readAllLines(calls).size)

            runInEdtAndWait { fixture.addFileToProject("unrelated.txt", "This is outside the compiler's inputs.") }
            val rechecked = view()
            assertEquals(listOf("Implementation"), conformers(rechecked))
            assertSame(first.graphs.single(), rechecked.graphs.single())
            assertEquals(2, Files.readAllLines(calls).size)

            Files.writeString(header, "#define ENABLED 0\n")
            Files.setLastModifiedTime(header, modified)
            assertEquals(modified, Files.getLastModifiedTime(header))
            val disabled = view()
            assertEquals(emptyList<String>(), conformers(disabled), "The view must detect equal-size edits even with the original mtime")
            assertSame(disabled, view())
            assertEquals(3, Files.readAllLines(calls).size, "Inactive interfaces don't need an instrumented compile")

            val override = Files.writeString(Files.createDirectory(overrides).resolve(header.fileName), "#define ENABLED 1\n")
            val shadowed = view()
            assertEquals(listOf("Implementation"), conformers(shadowed))
            assertSame(shadowed, view())
            assertEquals(5, Files.readAllLines(calls).size)

            val documents = FileDocumentManager.getInstance()
            val headerFile = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(override))
            val buffer = runReadActionBlocking { checkNotNull(documents.getDocument(headerFile)) }
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { buffer.insertString(0, "// unsaved\n") }
            }
            assertTrue(conformers(view()).isEmpty(), "An unsaved external header cannot supply a compiler proof")
            val beforeSave = index.gutterRevision().sources.changes
            runInEdtAndWait { documents.saveDocument(buffer) }
            assertTrue(index.gutterRevision().sources.changes > beforeSave, "Failed groups still watch their known inputs")
            assertEquals(listOf("Implementation"), conformers(view()))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun invalidatesAProjectOnlyConformanceWhenAnExternalImportStartsShadowing(@TempDir includes: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ConformanceImportShadow")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var contract: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    contract = fixture.addFileToProject("api.slang", "module api; public interface Contract {}")
                    fixture.addFileToProject(
                        "child/implementation.slang",
                        "module implementation; import api; public struct Implementation : Contract {}",
                    )
                    FileDocumentManager.getInstance().saveAllDocuments()
                    includes.toString()
                }
                val settings = ProjectSettings.getInstance(fixture.project)
                settings.loadState(settings.state.copy(
                    additionalIncludePaths = mutableListOf(includes.toString(), fixture.tempDirPath),
                ))
            }

            val index = fixture.project.service<ConformanceIndex>()
            fun view() = AnalysisDeadline.open().use { index.view() }
            val requirement = NavigationSite(contract.virtualFile.toNioPath(), site(contract, "Contract").second, "Contract")
            val initial = view()
            assertEquals(listOf("Implementation"), initial.children(requirement).map(NavigationSite::name).toList())
            assertSame(initial, view())

            // Write directly to disk outside the project's VFS roots.
            Files.writeString(includes.resolve("api.slang"), "module api; public interface Contract { int added(); }")
            assertTrue(view().children(requirement).none())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun goToImplementationActionNavigatesFromTheRequirementToTheMethod() {
        val fixture = NativeServerSupport.isolatedFixture("GoToMethodImplementation")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                lateinit var declaration: PsiFile
                lateinit var implementation: PsiFile
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject(
                        "contract.slang",
                        "module contract;\n__include requirement;\n",
                    )
                    declaration = fixture.addFileToProject(
                        "requirement.slang",
                        "implementing contract;\npublic interface Counter { int next(); int next(int step); }\n",
                    )
                    implementation = fixture.addFileToProject(
                        "counter_impl.slang",
                        "import contract;\nstruct Frame : Counter { int next() { return 5; } int next(int step) { return step; } }\n",
                    )
                    fixture.tempDirPath
                }
                fixture.configureFromExistingVirtualFile(declaration.virtualFile)
                fixture.editor.caretModel.moveToOffset(declaration.text.indexOf("next(int"))
                fixture.performEditorAction(IdeActions.ACTION_GOTO_IMPLEMENTATION)
                val editors = FileEditorManager.getInstance(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Go to Implementation opens the implementation",
                    { editors.selectedFiles.firstOrNull() == implementation.virtualFile },
                    15,
                )
                assertEquals(implementation.text.indexOf("next(int"), editors.selectedTextEditor?.caretModel?.offset)
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun site(file: PsiFile, text: String): Pair<String, Int> =
        runReadActionBlocking { file.name to file.text.indexOf(text) }

    private fun targets(file: PsiFile, offset: Int): Set<Pair<String, Int>> = sites(elements(file, offset))

    private fun sites(targets: Collection<PsiElement>): Set<Pair<String, Int>> =
        runReadActionBlocking { targets.mapTo(linkedSetOf()) { it.containingFile.name to it.textOffset } }

    private fun elements(file: PsiFile, offset: Int): Collection<PsiElement> {
        val query = runReadActionBlocking {
            DefinitionsScopedSearch.search(checkNotNull(file.findElementAt(offset)))
        }
        return ProgressManager.getInstance().runProcess<Collection<PsiElement>>({ query.findAll() }, EmptyProgressIndicator())
    }

    private fun conformanceMarkers(fixture: CodeInsightTestFixture, vararg messages: String): List<RelatedItemLineMarkerInfo<*>> {
        val analysis = fixture.project.service<ImplementationMarkerAnalysis>()
        val file = fixture.file
        val tooltips = messages.map(SlangBundle::message).toSet()
        var published = emptyList<RelatedItemLineMarkerInfo<*>>()
        PlatformTestUtil.waitWithEventsDispatching(
            "Compiler verifies implementation gutter targets",
            {
                val matches = analysis.targets(file, refresh = true)
                if (matches.isEmpty()) return@waitWithEventsDispatching false

                val gutters = fixture.findGuttersWithAsyncRefresh().filterIsInstance<GutterIconRenderer>()
                if (analysis.targets(file, refresh = false) !== matches) return@waitWithEventsDispatching false

                val markers = mutableListOf<RelatedItemLineMarkerInfo<*>>()
                val leaves = PsiTreeUtil.collectElements(file) { it.firstChild == null }
                ImplementationMarkers().collectNavigationMarkers(leaves.toList(), markers, false)
                assertEquals(
                    markers.mapNotNull { it.lineMarkerTooltip }.filter { it in tooltips }.toSet(),
                    gutters.mapNotNull { it.tooltipText }.filter { it in tooltips }.toSet(),
                )
                published = markers
                true
            },
            15,
        )
        return published
    }

    private fun CodeInsightTestFixture.findGuttersWithAsyncRefresh(): List<GutterMark> {
        val fixture = this as CodeInsightTestFixtureImpl
        // Compiler publication and server startup can restart the daemon while events are being dispatched.
        fixture.canChangeDocumentDuringHighlighting(true)
        return try {
            fixture.findAllGutters()
        } finally {
            fixture.canChangeDocumentDuringHighlighting(false)
        }
    }

    private fun <T : PsiElement> clickMarker(fixture: CodeInsightTestFixture, marker: RelatedItemLineMarkerInfo<T>) {
        val event = MouseEvent(
            fixture.editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
            0, 0, 0, 1, false, MouseEvent.BUTTON1,
        )
        checkNotNull(marker.navigationHandler).navigate(event, checkNotNull(marker.element))
    }
}
