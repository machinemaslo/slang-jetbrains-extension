package slanglsp.projectview

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.AbstractProjectTreeStructure
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.language.NodeIcons
import slanglsp.replaceAllText

internal class SourceViewsTest {
    private lateinit var fixture: CodeInsightTestFixture
    private val withMembers = object : ViewSettings {
        override fun isShowMembers() = true
    }

    @BeforeEach
    fun setUp() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("SourceViews").fixture)
        runInEdtAndWait {
            fixture.setUp()
            NativeServerSupport.disable(fixture.project)
        }
    }

    @AfterEach
    fun tearDown() = runInEdtAndWait { fixture.tearDown() }

    @Test
    fun projectTreeAddsOnlyEntryPointsAndKeepsNativeFileNodes() {
        val text = """
            // [shader("miss")] void fake() {}
            void helper() {}
            [shader("vertex")] float4 draw() : SV_Position { return 0; }
            [[shader("pixel")]] float4 draw(float2 uv) : SV_Target { return 1; }
            #if 0
            [shader("compute")] void disabled() {}
            #endif
        """.trimIndent()
        lateinit var file: PsiFile
        lateinit var library: PsiFile
        lateinit var plain: PsiFile
        runInEdtAndWait {
            library = fixture.addFileToProject("library.slangh", "interface IShape {}")
            plain = fixture.addFileToProject("notes.txt", text)
            file = fixture.configureByText("draw.slang", text)
        }
        val nodes = runReadActionBlocking {
            assertTrue(projectChildren(plain).isEmpty())
            assertTrue(projectChildren(library).isEmpty())
            assertTrue(projectChildren(file, ViewSettings.DEFAULT).isEmpty())
            val children = projectChildren(file)
            assertEquals(listOf("draw [vertex]", "draw [fragment]"), children.map { it.presentation.presentableText })
            assertNotSame(children.first().presentation.getIcon(false), children.last().presentation.getIcon(false))
            for ((child, stage) in children.zip(listOf("vertex", "fragment"))) {
                assertSame(NodeIcons.stage(listOf(stage)), child.presentation.getIcon(false))
                assertSame(file, child.parent.value)
                assertTrue(child.contains(file.virtualFile))
                assertTrue(child.isAlwaysLeaf)
                assertTrue(child.canNavigateToSource())
            }
            children
        }
        runInEdtAndWait {
            nodes.last().navigate(true)
            assertEquals(text.lastIndexOf("draw("), fixture.editor.caretModel.offset)
            replaceSource("void draw() {}")
        }
        runReadActionBlocking { assertTrue(projectChildren(file).isEmpty()) }
    }

    @Test
    fun projectTreePreservesNestedFilesAndKeepsEqualNamedAlternativesDistinct() {
        val text = """
            #if USE_A
            [Shader("compute")] void dispatch() {}
            #else
            [shader("compute")] void dispatch() {}
            #endif
        """.trimIndent()
        lateinit var file: PsiFile
        lateinit var nested: PsiFile
        runInEdtAndWait {
            nested = fixture.addFileToProject("dispatch.slang.json", "{}")
            file = fixture.configureByText("dispatch.slang", text)
        }
        val entries = runReadActionBlocking {
            val parent = PsiFileNode(fixture.project, file, ViewSettings.DEFAULT)
            val companion = PsiFileNode(fixture.project, nested, ViewSettings.DEFAULT)
            val provider = EntryPointTreeProvider()
            val nestedFiles = listOf(companion)
            assertSame(nestedFiles, provider.modify(parent, nestedFiles, ViewSettings.DEFAULT))
            assertSame(nestedFiles, provider.modify(parent, nestedFiles, null))
            val children = provider.modify(parent, nestedFiles, withMembers)
            assertSame(companion, children.first())
            assertEquals(3, children.toSet().size)
            children.drop(1)
        }
        runInEdtAndWait {
            entries.first().navigate(true)
            assertEquals(text.indexOf("dispatch("), fixture.editor.caretModel.offset)
            entries.last().navigate(true)
            assertEquals(text.lastIndexOf("dispatch("), fixture.editor.caretModel.offset)
            withModel(file) { model ->
                assertEquals(listOf("dispatch [compute]", "dispatch [compute]"), model.root.children.labels())
            }
        }
    }

    @Test
    fun registeredStructureViewNavigatesOverloadsAndSelectsEnclosingMethodsWithoutServer() {
        val text = """
            module shapes;
            typealias Scalar = float;
            typedef uint Index;
            public interface IShape { func area() -> float; }
            struct Circle : IShape {
                float radius;
                public func area() -> float { return radius * radius; }
            }
            class Scene {}
            enum class Mode { Solid, Lit }
            namespace Math {
                T square<T>(T value) { return value * value; }
            }
            float shade(float x) { return x; }
            float shade(int x) { return float(x); }
            [shader("fragment")] float4 main() : SV_Target { return shade(1); }
        """.trimIndent()
        runInEdtAndWait {
            val file = fixture.configureByText("shapes.slangh", text)
            withModel(file) { model ->
                val nodes = model.root.children
                assertEquals(
                    listOf(
                        "Scalar", "Index", "IShape", "Circle", "Scene", "Mode", "Math",
                        "shade(float x)", "shade(int x)", "main [fragment]",
                    ),
                    nodes.labels(),
                )
                assertTrue(Sorter.ALPHA_SORTER in model.sorters)
                val expansion = model as StructureViewModel.ElementInfoProvider
                assertFalse(expansion.isAlwaysLeaf(nodes[3] as StructureViewTreeElement))
                assertTrue(expansion.isAlwaysLeaf(nodes.last() as StructureViewTreeElement))
                assertSame(AllIcons.Nodes.Interface, nodes[2].presentation.getIcon(false))
                assertSame(NodeIcons.struct, nodes[3].presentation.getIcon(false))
                assertSame(NodeIcons.stage(listOf("fragment")), nodes.last().presentation.getIcon(false))
                assertEquals(listOf("area()"), nodes[2].children.labels())
                assertEquals(listOf("area()"), nodes[3].children.labels())
                assertEquals(listOf("square<T>(T value)"), nodes[6].children.labels())
                fixture.editor.caretModel.moveToOffset(text.indexOf("radius *"))
                val method = nodes[3].children.single() as StructureViewTreeElement
                assertEquals(method.value, model.currentEditorElement)
                method.navigate(true)
                assertEquals(text.lastIndexOf("area("), fixture.editor.caretModel.offset)
                (nodes[8] as StructureViewTreeElement).navigate(true)
                assertEquals(text.indexOf("shade(int"), fixture.editor.caretModel.offset)
                fixture.editor.caretModel.moveToOffset(text.indexOf("shade(1)"))
                assertEquals((nodes.last() as StructureViewTreeElement).value, model.currentEditorElement)
            }
        }
    }

    @Test
    fun resourceDeclarationsIgnoreFunctionBodiesCommentsAndMacros() {
        val text = """
            #define DECLARE() Texture2D bogus;
            /* RWBuffer<uint> hidden; */
            [[vk::binding(0, 2)]] Texture2D<float4> albedo[4];
            SamplerState nearest : register(s0);
            RWStructuredBuffer<vector<float, 4>> outputData;
            cbuffer Camera : register(b0) { float4x4 view; }
            tbuffer Values { uint count; }
            ParameterBlock<Settings> settings;
            var scene: RaytracingAccelerationStructure;
            [[vk::push_constant]] Params params;
            float global = sin(1.0);
            #if 1
            void use(Texture2D<float4> input) { Texture2D local; calculate(); }
            #else
            void unreachable() {}
            #endif
        """.trimIndent()
        runInEdtAndWait {
            val file = fixture.configureByText("bindings.slang", text)
            withModel(file) { model ->
                val nodes = model.root.children
                assertEquals(
                    listOf(
                        "albedo", "nearest", "outputData", "Camera", "Values", "settings", "scene", "params",
                        "use(Texture2D<float4> input)",
                    ),
                    nodes.labels(),
                )
                assertEquals("RWStructuredBuffer<vector<float, 4>>", nodes[2].presentation.locationString)
                assertEquals("cbuffer", nodes[3].presentation.locationString)
                assertEquals("ParameterBlock<Settings>", nodes[5].presentation.locationString)
                (nodes[2] as StructureViewTreeElement).navigate(true)
                assertEquals(text.indexOf("outputData"), fixture.editor.caretModel.offset)
            }
        }
    }

    @Test
    fun stageAndOutlineAgreeAcrossConditionalAttributes() {
        val text = """
            #if (1)
            [shader("compute")]
            #else
            [shader("vertex")]
            #endif
            void run() {}
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { file = fixture.configureByText("conditional.slang", text) }
        runReadActionBlocking {
            assertEquals("run [compute]", projectChildren(file).single().presentation.presentableText)
            val item = sourceOutline(file).single()
            assertEquals("run [compute]", item.label)
            assertEquals(text.indexOf("run()"), item.name.start)
            assertTrue(item.range.containsOffset(text.indexOf("[shader")))
        }
    }

    @Test
    fun cachedOutlineRefreshesAndBothViewsTrackOffsetsAcrossEditsInDumbMode() {
        val text = """[shader("compute")] [numthreads(1, 1, 1)] void run() {}"""
        lateinit var file: PsiFile
        runInEdtAndWait { file = fixture.configureByText("kernel.slang", text) }
        DumbModeTestUtils.runInDumbModeSynchronously(fixture.project) {
            val entry = runReadActionBlocking { projectChildren(file).single() }
            runInEdtAndWait {
                withModel(file) { model ->
                    val original = sourceOutline(file)
                    val child = model.root.children.single() as StructureViewTreeElement
                    assertSame(original, sourceOutline(file))
                    assertEquals("run [compute]", child.presentation.presentableText)
                    val prefix = "// 🔆\nstruct Input {};\n"
                    val document = fixture.editor.document
                    WriteCommandAction.runWriteCommandAction(fixture.project) { document.insertString(0, prefix) }
                    entry.navigate(true)
                    assertEquals(prefix.length + text.indexOf("run("), fixture.editor.caretModel.offset)
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
                    fixture.editor.caretModel.moveToOffset(0)
                    child.navigate(true)
                    assertEquals(prefix.length + text.indexOf("run("), fixture.editor.caretModel.offset)
                    assertNotSame(original, sourceOutline(file))
                    assertEquals(listOf("Input", "run [compute]"), model.root.children.labels())
                    replaceSource("""[shader("task")] void emit() {}""")
                    assertFalse(child.canNavigate())
                    assertFalse(entry.canNavigateToSource())
                    assertEquals(listOf("emit [amplification]"), model.root.children.labels())
                }
            }
            runReadActionBlocking {
                assertEquals("emit [amplification]", projectChildren(file).single().presentation.presentableText)
            }
        }
    }

    private fun projectChildren(file: PsiFile, settings: ViewSettings = withMembers): List<ProjectViewNode<*>> {
        val structure = object : AbstractProjectTreeStructure(fixture.project) {
            override fun isShowMembers() = settings.isShowMembers
        }
        val parent = PsiFileNode(fixture.project, file, settings)
        return structure.getChildElements(parent).map {
            val child = it as ProjectViewNode<*>
            child.update()
            child
        }
    }

    private fun withModel(file: PsiFile, test: (StructureViewModel) -> Unit) {
        val language = LanguageStructureViewBuilder.getInstance()
        assertTrue(language.forLanguage(file.language) is SourceStructureViewFactory)
        val builder = language.getStructureViewBuilder(file) as TreeBasedStructureViewBuilder
        assertFalse(builder.isRootNodeShown)
        val model = builder.createStructureViewModel(fixture.editor)
        try {
            test(model)
        } finally {
            Disposer.dispose(model)
        }
    }

    private fun replaceSource(text: String) {
        val document = fixture.editor.document
        WriteCommandAction.runWriteCommandAction(fixture.project) { document.replaceAllText(text) }
        PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
    }

    private fun Array<out TreeElement>.labels(): List<String?> = map { it.presentation.presentableText }
}
