package slanglsp.editor.inspections.packing

import com.intellij.analysis.AnalysisScope
import com.intellij.codeInsight.daemon.impl.tooltips.TooltipActionProvider
import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.ex.GlobalInspectionContextEx
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderVariant
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.server.ServerSettings

internal class StructPackingTest {
    @Test
    @Timeout(60)
    fun repacksOpenBatchResultsAndLeavesNewlyPositionalRowsUnresolved() {
        val fixture = NativeServerSupport.isolatedFixture("BatchRepack")
        val inspection = StructPackingInspection().apply { target = PackingTarget.VULKAN }
        val source = """
            struct First { float x; float3 v; };
            struct Second { float y; float3 w; };
            struct Third { float z; float3 u; };
            StructuredBuffer<First> a;
            StructuredBuffer<Second> b;
            StructuredBuffer<Third> c;
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            NativeServerSupport.disable(project)
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.enableInspections(inspection)
                file = fixture.addFileToProject("data.slang", source)
            }
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext() as GlobalInspectionContextEx
            runReadActionBlocking {
                context.currentScope = AnalysisScope(file)
                context.initializeTools(mutableListOf(), mutableListOf(), mutableListOf())
            }
            val problems = inspection.checkFile(file, context, manager)
            assertEquals(3, problems.size)
            val presentation = runReadActionBlocking {
                problems.sortBy { it.psiElement.textOffset }
                val wrapper = context.tools.getValue(inspection.shortName).getEnabledTool(file)!!
                context.getPresentation(wrapper).also {
                    it.addProblemElement(checkNotNull(context.refManager.getReference(file)), *problems)
                }
            }
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val document = fixture.editor.document
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(document.textLength, "\nThird value = {1, float3(2)};")
                }
                val fix = problems.first().fixes!!.filterIsInstance<BatchQuickFix>().single()
                fix.applyFix(project, problems, mutableListOf()) { error("Unsafe row must remain unresolved") }
                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching("Batch repack completed", { views.selectedUsageView != null }, 30)
                assertEquals(1, views.selectedUsageView!!.usagesCount)
                views.selectedUsageView!!.close()
                assertTrue(presentation.isProblemResolved(problems[0]))
                assertTrue(presentation.isProblemResolved(problems[1]))
                assertFalse(presentation.isProblemResolved(problems[2]))
                assertEquals(
                    source.replace("float x; float3 v;", "float3 v; float x;")
                        .replace("float y; float3 w;", "float3 w; float y;") + "\nThird value = {1, float3(2)};",
                    document.text,
                )
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun keepsWarningsButProtectsPositionalInitializationAcrossAliasesAndModules() {
        val source = "struct Item { float3 a; float3 b; float x; float y; }; StructuredBuffer<Item> items;"
        val data = PackingFile(source)
        for (use in listOf(
            "Item value = {a, b, x, y};",
            "let value : Item = {a, b, x, y};",
            "typealias Alias = Item; let value = Alias(a, b, x, y);",
            "struct Box { Item item; }; Box container = {{a, b, x, y}};",
            "Item build() { return {a, b, x, y}; }",
            "void f() { consume({a, b, x, y}); }",
            "Item values[1] = {{a, b, x, y}};",
        )) {
            val consumer = PackingFile("import data; $use")
            val files = mapOf("/src/data.slang" to data, "/src/consumer.slang" to consumer)
            val types = PackingTypes(files.values, PackingGraph(files)) {
                PackingDefaults(setOf(PackingTarget.VULKAN))
            }
            assertFalse(StructPacking.plans(source, emptySet(), data, types).single().canRepack, use)
        }
        val safe = PackingFile("Item value = {}; // Item(a, b, x, y)")
        val types = PackingTypes(listOf(data, safe))
        assertTrue(StructPacking.plans(source, emptySet(), data, types).single().canRepack)
    }

    @Test
    fun skipsConditionalDeclarationsAndNeverCrossesDirectives() {
        for (declaration in listOf(
            "struct S { float a;\n#ifdef MODE\nfloat b;\n#endif\nfloat3 c; };",
            "#if ENABLED\nstruct S { float a; float3 c; };\n#endif",
            "struct S { float a;\n#include \"fields.slangh\"\nfloat3 c; };",
        )) {
            val text = "$declaration\nStructuredBuffer<S> data;"
            val file = PackingFile(text)
            assertTrue(StructPacking.plans(text, emptySet(), file, PackingTypes(listOf(file))).isEmpty())
        }
    }

    @Test
    fun fillsDirectXRegistersForLargeStructs() {
        val fields = (1..7).joinToString(" ") { "float3 p$it;" } + " " +
            (1..7).joinToString(" ") { "float w$it;" }
        val source = "struct Data { $fields }; ConstantBuffer<Data> constants;"
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file), PackingTarget.DIRECTX)
        val plan = StructPacking.plans(source, emptySet(), file, types).single()
        assertEquals(listOf(StructPacking.Saving(BufferLayout.DX, 144, 112)), plan.savings)
        assertEquals((1..7).joinToString(" ") { "float3 p$it; float w$it;" }, plan.replacement)
    }

    @Test
    fun propagatesTargetsThroughModuleAndHeaderCycles() {
        val vk = PackingFile("import shared.bindings;")
        val dx = PackingFile("import shared.bindings;")
        val bindings = PackingFile("module bindings; __include \"resources\";")
        val resources = PackingFile("implementing bindings;\n#include \"types.slangh\"")
        val header = PackingFile("import shared.bindings;\nConstantBuffer<Data> params;")
        val graph = PackingGraph(mapOf(
            "/vk/main.slang" to vk, "/dx/main.slang" to dx,
            "/shared/bindings.slang" to bindings, "/shared/resources.slang" to resources,
            "/shared/types.slangh" to header,
        ))
        val result = graph.propagate(mapOf(
            vk to PackingDefaults(setOf(PackingTarget.VULKAN)),
            dx to PackingDefaults(setOf(PackingTarget.DIRECTX)),
        ))
        assertEquals(setOf(PackingTarget.VULKAN, PackingTarget.DIRECTX), result.getValue(header).targets)
    }

    @Test
    fun resolvesSimpleBuildVariables() {
        val commands = PackingCommands()
        commands.scan(
            $$"""
            set(SHADER_TARGET spirv)
            set(SHADER_FLAGS -fvk-use-scalar-layout)
            set(SLANG_COMPILER slangc)
            add_custom_command(COMMAND ${SLANG_COMPILER} -target ${SHADER_TARGET} ${SHADER_FLAGS})
        """.trimIndent(), cmake = true)
        assertEquals(setOf(PackingTarget.SCALAR), commands.defaults().targets)
    }

    @Test
    fun usesResolvedCommandsForTheImportingShaderAndWithholdsUnsafeBatchFixes() {
        val fixture = NativeServerSupport.isolatedFixture("PackingDatabase")
        val inspection = StructPackingInspection()
        lateinit var file: PsiFile
        lateinit var database: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.enableInspections(inspection)
                file = fixture.addFileToProject(
                    "shared/material.slang",
                    "module material; struct Data { float a; float3 b; }; StructuredBuffer<Data> data;",
                )
                fixture.addFileToProject("app/main.slang", "import shared.material; Data value = {1, float3(2)};")
                fixture.addFileToProject("app/build.sh", "slangc -target dxil main.slang")
                fixture.addFileToProject("build.sh", "slangc -target spirv app/main.slang")
                database = fixture.addFileToProject("build/compile_commands.json", """
                    [
                      {"directory":"../app","file":"main.slang","arguments":["slangc","-target","spirv","main.slang"]},
                      {"directory":"../sample","file":"main.slang","command":"slangc -target dxil main.slang"}
                    ]
                """.trimIndent())
            }
            val manager = InspectionManager.getInstance(fixture.project)
            val context = manager.createNewGlobalContext()
            val warning = inspection.checkFile(file, context, manager).single()
            assertTrue(warning.descriptionTemplate.contains("32 to 16"))
            assertTrue(warning.descriptionTemplate.contains("positional"))
            assertTrue(warning.fixes.isNullOrEmpty())
            runInEdtAndWait {
                val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(database))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceTarget("spirv", "dxil")
                }
            }
            assertTrue(inspection.checkFile(file, context, manager).isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun detectsCompilerCommandsWithoutMixingFlagsAcrossTargets() {
        val commands = PackingCommands()
        commands.scan($$"""
            # COMMAND slangc -target spirv
            find_program(SLANGC NAMES slangc)
            add_custom_command(
                COMMAND "${SLANGC}"
                    -target spirv -fvk-use-scalar-layout -matrix-layout-row-major
                    -o output.spv shader.slang
                COMMAND slangc -target dxil -matrix-layout-row-major shader.slang
                DEPENDS shader.slang
            )
        """.trimIndent(), cmake = true)
        assertEquals(PackingDefaults(setOf(PackingTarget.SCALAR, PackingTarget.DIRECTX), true), commands.defaults())
        commands.scan("slangc shader.slang \\\n -target spirv -fvk-use-c-layout", cmake = false)
        assertEquals(setOf(PackingTarget.C, PackingTarget.DIRECTX, PackingTarget.SCALAR), commands.defaults().targets)
        assertEquals(null, commands.defaults().rowMajor)
    }

    @Test
    fun sourceOutputsDoNotInheritBinaryPackingDefaults() {
        val tile = "struct Tile { float scale; float4 tint; float weight; }; StructuredBuffer<Tile> tiles;"
        val file = PackingFile(tile)
        fun plans(defaults: PackingDefaults): List<StructPacking.Plan> {
            val types = PackingTypes(listOf(file)) { defaults }
            return StructPacking.plans(tile, emptySet(), file, types, hints = true)
        }
        fun ShaderVariant.defaults() = packingDefaults(PackingTarget.AUTO, rowMajor = false)

        val automatic = ShaderVariant().defaults()
        assertEquals(PackingDefaults(setOf(PackingTarget.AUTO)), automatic)
        assertTrue(plans(automatic).single().hint)
        val vulkan = ShaderVariant(inheritProjectSettings = false).defaults()
        assertEquals(listOf(StructPacking.Saving(BufferLayout.STD430, 48, 32)), plans(vulkan).single().savings)
        val directX = ShaderVariant(target = "dxil", profile = "sm_6_6").defaults()
        assertEquals(setOf(PackingTarget.DIRECTX), directX.targets)
        assertTrue(plans(directX).isEmpty())
        assertEquals(vulkan, ShaderVariant(target = "spirv-asm").defaults())
        assertEquals(directX, ShaderVariant(target = "dxil-asm", profile = "sm_6_6").defaults())
        assertEquals(directX, ShaderVariant(target = "dxbc-asm", profile = "sm_5_0").defaults())
        for (target in listOf("hlsl", "glsl", "metal", "wgsl", "metallib", "metallib-asm", "cuda", "ptx", "cpp", "llvm-shader-ir")) {
            val variant = ShaderVariant(target = target, profile = "")
            assertTrue(variant.defaults().unsupported, target)
            assertTrue(plans(variant.copy(matrixLayout = MatrixLayout.ROW_MAJOR).defaults()).isEmpty(), target)
            assertEquals(vulkan, variant.packingDefaults(PackingTarget.VULKAN, rowMajor = false))
            val commands = PackingCommands()
            commands.scan("slangc -target $target shader.slang", cmake = false)
            assertTrue(plans(vulkan.merge(commands.defaults())).isEmpty(), target)
            commands.scan("slangc -target spirv shader.slang", cmake = false)
            assertTrue(plans(commands.defaults()).isEmpty(), target)
        }
    }

    @Test
    fun treatsDynamicOrConflictingFlagsAsUnknown() {
        for (command in listOf(
            "slangc -target spirv @flags.rsp",
            $$"slangc -target spirv ${SHADER_OPTIONS}",
            $$"slangc -target ${OUTPUT_FORMAT}",
            "slangc -target spirv -fvk-use-c-layout -fvk-use-scalar-layout",
        )) {
            val commands = PackingCommands()
            commands.scan(command, cmake = false)
            assertTrue(commands.defaults().unsupported, command)
        }
        val commands = PackingCommands()
        commands.scan("echo slangc -target spirv\n# slangc -target spirv", cmake = false)
        commands.scanMsBuild("""
            <!-- <Command>slangc -target spirv</Command> -->
            <Exec Command="&quot;tools with spaces/slangc&quot; -target dxil shader.slang" />
        """.trimIndent())
        assertEquals(setOf(PackingTarget.DIRECTX), commands.defaults().targets)
    }

    @Test
    fun distinguishesUnknownTargetsFromKnownMultiTargetBuildsAndExplicitLayouts() {
        val text = "struct S { float a; float3 b; };"
        val file = PackingFile(text)
        fun plans(targets: Set<PackingTarget>, layout: String = ""): List<StructPacking.Plan> {
            val bindings = PackingFile("struct Outer { S item; }; StructuredBuffer<Outer$layout> data;")
            val types = PackingTypes(listOf(file, bindings)) { PackingDefaults(targets) }
            return StructPacking.plans(text, emptySet(), file, types)
        }
        assertTrue(plans(emptySet()).isEmpty())
        assertTrue(plans(setOf(PackingTarget.DIRECTX)).isEmpty())
        assertTrue(plans(setOf(PackingTarget.VULKAN, PackingTarget.AUTO)).isEmpty())
        val both = plans(setOf(PackingTarget.VULKAN, PackingTarget.DIRECTX)).single()
        assertEquals(listOf(StructPacking.Saving(BufferLayout.STD430, 32, 16)), both.savings)
        assertEquals(both, plans(emptySet(), ", Std430DataLayout").single())
        assertTrue(plans(setOf(PackingTarget.VULKAN), ", ScalarDataLayout").isEmpty())
    }

    @Test
    fun mergesBindingsAcrossBuildsButSkipsAmbiguousMatrixOrders() {
        val source = PackingFile("struct S { float2x3 a; }; struct Fixed { row_major float2x3 b; };")
        val vk = PackingFile("StructuredBuffer<S> a; StructuredBuffer<Fixed> b;")
        val dx = PackingFile("ConstantBuffer<S> c; ConstantBuffer<Fixed> d;")
        val types = PackingTypes(listOf(source, vk, dx)) {
            if (it === vk) PackingDefaults(setOf(PackingTarget.VULKAN), true)
            else PackingDefaults(setOf(PackingTarget.DIRECTX), false)
        }
        assertEquals(listOf(BufferLayout.STD430, BufferLayout.DX), types.layouts("S"))
        assertEquals(null, types.fields(source.records.first(), BufferLayout.DX))
        val orders = mutableSetOf<Boolean>()
        assertEquals(28L, types.fields(source.records.last(), BufferLayout.DX, orders)?.single()?.size)
        assertEquals(setOf(true), orders)
    }

    @Test
    fun sharedHeaderMatrixOrderFollowsBothImportersThroughAliases() {
        val header = PackingFile("""
            typedef float2x3 Basis;
            struct Record { Basis transform; float tail; };
            StructuredBuffer<Record> records;
        """.trimIndent())
        val first = PackingFile("#include \"shared.slangh\"")
        val second = PackingFile("#include \"shared.slangh\"")
        val files = mapOf("/shared.slangh" to header, "/a.slang" to first, "/b.slang" to second)
        val graph = PackingGraph(files)
        val rows = PackingDefaults(setOf(PackingTarget.VULKAN), rowMajor = true)
        fun resolve(other: PackingDefaults): List<Extent>? {
            val propagated = graph.propagate(mapOf(first to rows, second to other))
            val types = PackingTypes(files.values, graph, propagated::getValue)
            return types.fields(header.records.single(), BufferLayout.STD430)
        }
        assertEquals(32L, resolve(rows)?.first()?.size)
        assertEquals(null, resolve(rows.copy(rowMajor = false)))
    }

    @Test
    fun invalidatesWarningsAndFixesOnUnsavedBuildChanges() {
        val fixture = NativeServerSupport.isolatedFixture("PackingBuild")
        val inspection = StructPackingInspection()
        val source = "struct S { float a; float3 b; }; StructuredBuffer<S> data;"
        lateinit var file: PsiFile
        lateinit var build: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.enableInspections(inspection)
                file = fixture.addFileToProject("game/src/shader.slang", source)
                build = fixture.addFileToProject(
                    "game/CMakeLists.txt", "add_custom_command(COMMAND slangc -target spirv src/shader.slang)",
                )
                fixture.addFileToProject("sample/compile.sh", "slangc -target spirv sample.slang")
            }
            val manager = InspectionManager.getInstance(fixture.project)
            val context = manager.createNewGlobalContext()
            val problem = inspection.checkFile(file, context, manager).single()
            assertTrue(problem.descriptionTemplate.contains("32 to 16"))
            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val command = checkNotNull(documents.getDocument(build))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    command.replaceTarget("spirv", "dxil")
                    problem.fixes!!.single().applyFix(fixture.project, problem)
                }
                assertEquals(source, documents.getDocument(file)!!.text)
            }
            assertTrue(inspection.checkFile(file, context, manager).isEmpty())
            runInEdtAndWait {
                val command = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(build))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    command.replaceTarget("dxil", "spirv")
                }
            }
            assertTrue(inspection.checkFile(file, context, manager).single().descriptionTemplate.contains("32 to 16"))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun Document.replaceTarget(previous: String, target: String) {
        val start = text.indexOf(previous)
        check(start >= 0)
        replaceString(start, start + previous.length, target)
    }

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
    fun findsACompromiseWhenTheFirstCompactOrderIncreasesAnotherBuffersStride() {
        val text = "struct Data { float3 a; float2 b; half c; half3 d; };"
        val file = PackingFile(text)
        val storage = PackingFile("StructuredBuffer<Data> data;")
        val scalar = PackingFile("typealias Layout = ScalarDataLayout; ConstantBuffer<Data, Layout> more;")
        val single = PackingTypes(listOf(file, storage))
        val mixed = PackingTypes(listOf(file, storage, scalar))
        fun strides(types: PackingTypes): Pair<Long, Long> {
            val plan = StructPacking.plans(text, emptySet(), file, types).single()
            val updated = PackingFile(text.replaceRange(plan.members.startOffset, plan.members.endOffset, plan.replacement))
            val layouts = PackingTypes(listOf(updated, storage, scalar))
            fun stride(layout: BufferLayout) =
                layout.record(checkNotNull(layouts.fields(updated.records.single(), layout))).stride
            return stride(BufferLayout.STD430) to stride(BufferLayout.SCALAR)
        }
        assertEquals(32L to 32L, strides(single))
        assertEquals(32L to 28L, strides(mixed))
    }

    @Test
    fun preservesTailSpaceUsedByAnEnclosingConstantBufferThroughAnAlias() {
        val source = """
            struct Data { float a; float2 b; float c; half3 d; };
            typealias Entry = Data;
            struct Outer { Entry e; half x; half y; half z; half u; half v; };
            StructuredBuffer<Data, Std430DataLayout> values;
            ConstantBuffer<Outer> params;
        """.trimIndent()
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file), PackingTarget.DIRECTX)
        val plan = StructPacking.plans(source, emptySet(), file, types).single { it.name.startOffset == source.indexOf("Data") }
        val updated = PackingFile(source.replaceRange(plan.members.startOffset, plan.members.endOffset, plan.replacement))
        val after = PackingTypes(listOf(updated), PackingTarget.DIRECTX)
        fun stride(types: PackingTypes, record: Record, layout: BufferLayout) =
            layout.record(checkNotNull(types.fields(record, layout))).stride
        assertEquals(32L, stride(types, file.records.last(), BufferLayout.DX))
        assertEquals(32L, stride(after, updated.records.last(), BufferLayout.DX))
        assertEquals(24L, stride(after, updated.records.first(), BufferLayout.STD430))
    }

    @Test
    fun resolvesNestedNamespacesAndAliasesWithoutMergingUnrelatedTypes() {
        val source = """
            namespace Lighting {
                struct Params { float x; float3 v; };
                namespace Tables { typealias Entry = Params; }
            }
            namespace Geometry {
                struct Params { float x; float3 v; };
                StructuredBuffer<Params, ScalarDataLayout> data;
            }
            StructuredBuffer<Lighting::Tables::Entry> lights;
        """.trimIndent()
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file))
        assertEquals(listOf(BufferLayout.STD430), types.layouts("Lighting::Params"))
        assertEquals(listOf(BufferLayout.SCALAR), types.layouts("Geometry::Params"))
        assertEquals(source.indexOf("Params"), StructPacking.plans(source, emptySet(), file, types).single().name.startOffset)
    }

    @Test
    fun distinguishesSameNamedTypesByImportAndDeclinesAnAmbiguousUse() {
        val source = "public struct Params { public float x; public float3 v; };"
        val a = PackingFile("module a; $source")
        val b = PackingFile("module b; $source")
        for (both in listOf(false, true)) {
            val imports = if (both) "import a; import b;" else "import a;"
            val main = PackingFile("$imports StructuredBuffer<Params> values;")
            val files = mapOf("/src/a.slang" to a, "/src/b.slang" to b, "/src/main.slang" to main)
            val types = PackingTypes(files.values, PackingGraph(files)) { PackingDefaults(setOf(PackingTarget.VULKAN)) }
            assertEquals(both, types.layouts(types.key(a.records.single())).isEmpty())
            assertTrue(types.layouts(types.key(b.records.single())).isEmpty())
        }
    }

    @Test
    fun optionalLayoutHintsNeverEnableSpeculativeRepacking() {
        val source = "struct Data { float a; float3 b; }; StructuredBuffer<Data> data;"
        val file = PackingFile(source)
        val types = PackingTypes(listOf(file), PackingTarget.AUTO)
        assertTrue(StructPacking.plans(source, emptySet(), file, types).isEmpty())
        val hint = StructPacking.plans(source, emptySet(), file, types, hints = true).single()
        assertTrue(hint.hint)
        assertFalse(hint.canRepack)
        assertEquals(listOf(StructPacking.Saving(BufferLayout.STD430, 32, 16)), hint.savings)
    }

    @Test
    fun keepsIndependentPlansAndInvalidatesNestedAliasesWhenTheirSourceChanges() {
        val source = "struct Outer { float x; Entry y; }; StructuredBuffer<Outer> data;"
        val other = "struct Independent { float a; float3 b; }; StructuredBuffer<Independent> other;"
        val outer = PackingFile(source)
        val independent = PackingFile(other)
        val orders = StructPacking.Orders()
        val first = LightVirtualFile("outer.slang")
        val second = LightVirtualFile("other.slang")
        val third = LightVirtualFile("alias.slang")
        fun snapshot(type: String): PackingSources.Snapshot {
            val aliases = PackingFile("typealias Entry = Inner; typealias Inner = $type;")
            val sources = mapOf<VirtualFile, PackingFile>(first to outer, second to independent, third to aliases)
            return PackingSources.Snapshot(sources, PackingTypes(sources.values), orders)
        }
        val initial = snapshot("float3")
        val cached = initial.plans(other, independent, emptySet())
        assertEquals(1, initial.plans(source, outer, emptySet()).size)
        val changed = snapshot("float")
        changed.retainUnchanged(initial)
        assertSame(cached, changed.plans(other, independent, emptySet()))
        assertTrue(changed.plans(source, outer, emptySet()).isEmpty())
    }

    @Test
    fun unknownTargetHintsAreEditorOnlyAndHaveNoRepackIntention() {
        val fixture = NativeServerSupport.isolatedFixture("PackingHint")
        val inspection = StructPackingInspection().apply { layoutHints = true }
        val source = "struct Sample { float a; float3 b; }; StructuredBuffer<Sample> data;"
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            NativeServerSupport.disable(fixture.project)
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.enableInspections(inspection)
                file = fixture.addFileToProject("data.slang", source)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                fixture.editor.caretModel.moveToOffset(source.indexOf("Sample"))
                val info = fixture.doHighlighting().single { it.description?.contains("Possible savings") == true }
                assertEquals(HighlightSeverity.INFORMATION, info.severity)
                assertTrue(fixture.filterAvailableIntentions("Repack Slang struct").isEmpty())
            }
            val manager = InspectionManager.getInstance(fixture.project)
            assertTrue(inspection.checkFile(file, manager.createNewGlobalContext(), manager).isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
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
    fun vulkanPushAttributePreservesDirectXConstantBufferPacking() {
        val file = PackingFile("""
            struct Data { float a; float3 b; float c; };
            [[vk::push_constant]] ConstantBuffer<Data> value;
        """.trimIndent())
        fun record(target: PackingTarget): RecordLayout {
            val types = PackingTypes(listOf(file), target)
            val layout = types.layouts("Data").single()
            return layout.record(checkNotNull(types.fields(file.records.single(), layout)))
        }
        // Slang 2026.22, checked with spirv-dis (1.5) and dxc -dumpbin (sm_6_6).
        assertEquals(listOf(0L, 16L, 28L), record(PackingTarget.VULKAN).offsets)
        val directX = record(PackingTarget.DIRECTX)
        assertEquals(listOf(0L, 4L, 16L), directX.offsets)
        assertEquals(20L, directX.extent.size)
        assertEquals(16, directX.extent.alignment)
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
        val inspection = StructPackingInspection().apply { target = PackingTarget.VULKAN }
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
                    binding.insertString(binding.text.indexOf('>'), ", ScalarDataLayout")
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
        val packing = StructPackingInspection().apply { target = PackingTarget.VULKAN }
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
            val context = manager.createNewGlobalContext() as GlobalInspectionContextEx
            runReadActionBlocking {
                context.currentScope = AnalysisScope(file)
                context.initializeTools(mutableListOf(), mutableListOf(), mutableListOf())
            }
            val problems = unused.checkFile(file, context, manager)
            assertFalse(problems.any { it.descriptionTemplate.contains("pad") })
            val warning = packing.checkFile(file, context, manager).single()
            assertTrue(warning.descriptionTemplate.contains("96 to 80"), warning.descriptionTemplate)
            val presentation = runReadActionBlocking {
                val wrapper = context.tools.getValue(packing.shortName).getEnabledTool(file)!!
                context.getPresentation(wrapper).also {
                    it.addProblemElement(checkNotNull(context.refManager.getReference(file)), warning)
                }
            }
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
                assertTrue(presentation.isProblemResolved(warning))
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
