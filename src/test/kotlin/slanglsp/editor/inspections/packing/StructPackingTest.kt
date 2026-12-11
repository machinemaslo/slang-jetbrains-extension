package slanglsp.editor.inspections.packing

import com.intellij.codeInsight.daemon.impl.tooltips.TooltipActionProvider
import com.intellij.codeInspection.InspectionManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.server.ServerSettings

internal class StructPackingTest {
    @Test
    fun followsAliasesAndNestedArraysAcrossFilesAndAccountsForBothConsumers() {
        val text = """
            enum Mode : uint16_t { A, B }
            typealias Real = float;
            typedef vector<Real, 3> Point;
            struct Item { Point a; Point b; float x; float y; }
            typealias Entry = Item;
            struct Table { /* instances */ Entry entries[2][3]; Mode mode; matrix<float, 2, 3> m; }
        """.trimIndent()
        val file = PackingFile(text)
        val bindings = PackingFile("StructuredBuffer<Table> a; ConstantBuffer<Entry, DefaultDataLayout> b;")
        val types = PackingTypes(listOf(file, bindings))
        val plan = StructPacking.plans(text, emptySet(), file, types).single()
        assertEquals("Point a; float x; Point b; float y;", plan.replacement)
        assertEquals(listOf(BufferLayout.STD430, BufferLayout.STD140), plan.savings.map { it.layout })
        assertTrue(plan.savings.all { it.before == 48L && it.after == 32L })
        val table = checkNotNull(types.fields(file.records.last(), BufferLayout.STD430))
        assertEquals(listOf(288L, 2L, 24L), table.map { it.size })
        assertEquals(6L, BufferLayout.STD430.record(table).implicitPadding)
    }

    @Test
    fun rejectsAnOrderThatWouldIncreaseAnotherBuffersStride() {
        val text = "struct Data { float3 a; float2 b; half c; half3 d; };"
        val file = PackingFile(text)
        val storage = PackingFile("StructuredBuffer<Data> data;")
        val scalar = PackingFile("typealias Layout = ScalarDataLayout; ConstantBuffer<Data, Layout> more;")
        val single = PackingTypes(listOf(file, storage))
        val mixed = PackingTypes(listOf(file, storage, scalar))
        assertEquals(32L, StructPacking.plans(text, emptySet(), file, single).single().savings.single().after)
        assertTrue(StructPacking.plans(text, emptySet(), file, mixed).isEmpty())
    }

    @Test
    fun respectsPushConstantsAndExplicitMatrixOrder() {
        val file = PackingFile("""
            struct Data { float2x3 a; column_major float2x3 b; };
            [[vk::push_constant]] ConstantBuffer<Data> data;
        """.trimIndent())
        val types = PackingTypes(listOf(file), rowMajor = true)
        val layout = types.layouts("Data").single()
        assertEquals(BufferLayout.STD430, layout)
        assertEquals(listOf(32L, 24L), types.fields(file.records.single(), layout)?.map { it.size })
    }

    @Test
    fun skipsUnboundAmbiguousAndUnknownLayouts() {
        val text = "struct Data { float3 a; float3 b; float x; float y; };"
        val file = PackingFile(text)
        for (binding in listOf(
            "", "StructuredBuffer<Data, CustomLayout> a; StructuredBuffer<Data> b;",
            "struct Data { float x; }; StructuredBuffer<Data> b;", "StructuredBuffer<Data, ScalarDataLayout> a;",
        )) {
            val types = PackingTypes(listOf(file, PackingFile(binding)))
            assertTrue(StructPacking.plans(text, emptySet(), file, types).isEmpty(), binding)
        }
    }

    @Test
    fun keepsNecessaryAlignmentAndDoesNotDiscardReferencedFieldsOrComments() {
        for (members in listOf(
            "float3 minValue; float pad; float3 maxValue;",
            "column_major float4x4 transform; uint id; uint pad;",
            "float4 data; uint pad; uint live;",
            "float4 data; /* ABI */ uint pad;",
            "Custom data; uint pad;",
        )) {
            val text = "struct Data { $members }; StructuredBuffer<Data> data;"
            val file = PackingFile(text)
            val types = PackingTypes(listOf(file))
            assertTrue(StructPacking.plans(text, setOf(text.indexOf("pad")), file, types).isEmpty(), members)
        }
    }

    @Test
    fun updatesImplicitPackingWhenAnUnopenedConsumerChangesLayout() {
        val fixture = NativeServerSupport.isolatedFixture("PackingOverlay")
        val inspection = StructPackingInspection()
        lateinit var file: PsiFile
        lateinit var consumer: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.enableInspections(inspection)
                file = fixture.addFileToProject("data.slang", "struct Item { float3 a; float3 b; float x; float y; };")
                consumer = fixture.addFileToProject("buffers.slang", "StructuredBuffer<Item> items;")
            }
            val manager = InspectionManager.getInstance(fixture.project)
            val context = manager.createNewGlobalContext()
            val problem = inspection.checkFile(file, context, manager).single()
            assertTrue(problem.descriptionTemplate.contains("48 to 32"))
            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val binding = checkNotNull(documents.getDocument(consumer))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    binding.setText("StructuredBuffer<Item, ScalarDataLayout> items;")
                }
                documents.commitDocument(binding)
                val original = file.text
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    problem.fixes!!.single().applyFix(fixture.project, problem)
                }
                assertEquals(original, documents.getDocument(file)!!.text)
            }
            assertTrue(inspection.checkFile(file, context, manager).isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @Timeout(60)
    fun reportsPackingSeparatelyAndRepacksTheGridWithoutDeletingOtherFields() {
        val source = """
            public struct PageGridGPU
            {
                public int3 chunkDim;
                public uint chunkLookupWordCount;
                public float3 boundsMin;
                public uint chunkSlotCount;
                public float3 cellSize;
                public uint chunkPageIndexCapacity;
                public uint indexCount;
                public uint pad0;
                public uint pad1;
                public uint pad2;
                public float3 sceneMin;
                public float pad3;
                public float3 sceneMax;
                public float pad4;
            };
            struct Other { float4 value; uint pad0; }
            uint read(Other data) { return data.pad0; }
        """.trimIndent()
        val fixture = NativeServerSupport.isolatedFixture("StructPacking")
        val packing = StructPackingInspection()
        val unused = UnusedSymbolsInspection()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(packing, unused)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("scene.slang", source)
                fixture.addFileToProject("bindings.slang", "import scene; StructuredBuffer<PageGridGPU> grid;")
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val manager = InspectionManager.getInstance(fixture.project)
            val context = manager.createNewGlobalContext()
            val problems = unused.checkFile(file, context, manager)
            assertFalse(problems.any { it.descriptionTemplate.contains("pad") })
            val warning = packing.checkFile(file, context, manager).single()
            assertTrue(warning.descriptionTemplate.contains("96 to 80"), warning.descriptionTemplate)
            runInEdtAndWait {
                val offset = source.indexOf("PageGridGPU")
                fixture.editor.caretModel.moveToOffset(offset + 2)
                val highlights = fixture.doHighlighting()
                val tooltip = highlights.single { it.startOffset == offset && it.description?.contains("96 to 80") == true }
                val fix = checkNotNull(tooltip.findRegisteredQuickFix { descriptor, _ ->
                    descriptor.action.takeIf { it.text == "Repack Slang struct" }
                })
                assertEquals(1, fixture.filterAvailableIntentions("Repack Slang struct").size)
                fixture.editor.caretModel.moveToOffset(source.indexOf("struct") + 1)
                assertEquals(1, fixture.filterAvailableIntentions("Repack Slang struct").size)
                ServerSettings.invalidateAnalysis(fixture.project)
                assertTrue(fix.isAvailable(fixture.project, fixture.editor, file))
                val action = TooltipActionProvider.calcTooltipAction(tooltip, fixture.project, fixture.editor)
                assertEquals("Repack Slang struct", action?.text)
                for (i in 0..4) {
                    val pad = highlights.single {
                        it.startOffset == source.indexOf("pad$i") &&
                            it.forcedTextAttributesKey == CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES
                    }
                    assertEquals(null, pad.description)
                }
                assertEquals("Repack Slang struct", warning.fixes!!.single().name)
                fix.invoke(fixture.project, fixture.editor, file)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Editor repack applied", { fixture.editor.document.text != source }, 30,
                )
                val result = fixture.editor.document.text
                assertEquals(
                    source.lines().filterNot { it.contains("public uint pad") || it.contains("public float pad") }
                        .joinToString("\n").replace(
                            "    public uint indexCount;\n    public float3 sceneMin;",
                            "    public float3 sceneMin;\n    public uint indexCount;",
                        ),
                    result,
                )
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }
}
