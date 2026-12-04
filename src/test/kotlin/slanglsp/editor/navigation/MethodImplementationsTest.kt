package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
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
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.ui.UIUtil
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JTree
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.analysis.AnalysisDeadline
import slanglsp.editor.NativeServerSupport

internal class MethodImplementationsTest {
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
                assertTrue(fixture.findAllGutters().filterIsInstance<GutterIconRenderer>().none { it.tooltipText == tooltip })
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
                    PlatformTestUtil.waitWithEventsDispatching("Type hierarchy displays the direct child interface", {
                        UIUtil.findComponentsOfType(browser.component, JTree::class.java).any { tree ->
                            (0 until tree.rowCount).any { row -> tree.getPathForRow(row)?.lastPathComponent.toString().startsWith("IChild") }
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
                    document.setText("\n" + document.text.replace("IChild, IOther", "IChild"))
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
                    fixture.addFileToProject("separate/other.slang", "module other; struct Unrelated { int x; };")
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
            val index = fixture.project.service<ConformanceIndex>()
            val unchanged = AnalysisDeadline.open().use {
                val warmed = index.graphs()
                val repeated = index.graphs()
                assertEquals(warmed.size, repeated.size)
                assertTrue(warmed.isNotEmpty())
                warmed.zip(repeated).forEach { (first, second) -> assertSame(first, second) }
                warmed.single { it.implementations.isEmpty() && it.interfaces.isEmpty() }
            }
            val defaultTargets = setOf(site(contract, "alpha()"), site(implementation, "alpha()"))
            assertEquals(defaultTargets, targets(contract, site(contract, "alpha()").second))
            val decoy = runReadActionBlocking { implementation.text.lastIndexOf("shade(int") }
            assertEquals(emptySet<Pair<String, Int>>(), targets(implementation, decoy))
            // Changing the imported interface invalidates consumers and updates reverse locations.
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val manager = PsiDocumentManager.getInstance(fixture.project)
                    val document = checkNotNull(manager.getDocument(contract))
                    document.insertString(0, "\n")
                    manager.commitDocument(document)
                }
            }
            assertEquals(setOf(contract.name to intOffset + 1), targets(inherited, site(inherited, "shade(int").second))
            AnalysisDeadline.open().use { assertTrue(unchanged in index.graphs()) }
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
        fixture.findAllGutters()
        val analysis = fixture.project.service<ImplementationMarkerAnalysis>()
        PlatformTestUtil.waitWithEventsDispatching(
            "Compiler verifies implementation gutter targets",
            { analysis.targets(fixture.file, refresh = false).isNotEmpty() },
            15,
        )
        val tooltips = messages.map(SlangBundle::message).toSet()
        val markers = mutableListOf<RelatedItemLineMarkerInfo<*>>()
        val leaves = PsiTreeUtil.collectElements(fixture.file) { it.firstChild == null }
        ImplementationMarkers().collectNavigationMarkers(leaves.toList(), markers, false)
        val gutters = fixture.findAllGutters().filterIsInstance<GutterIconRenderer>()
            .filter { it.tooltipText in tooltips }
        assertEquals(
            markers.mapNotNull { it.lineMarkerTooltip }.filter { it in tooltips }.toSet(),
            gutters.mapNotNull { it.tooltipText }.toSet(),
        )
        return markers
    }

    private fun <T : PsiElement> clickMarker(fixture: CodeInsightTestFixture, marker: RelatedItemLineMarkerInfo<T>) {
        val event = MouseEvent(
            fixture.editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
            0, 0, 0, 1, false, MouseEvent.BUTTON1,
        )
        checkNotNull(marker.navigationHandler).navigate(event, checkNotNull(marker.element))
    }
}
