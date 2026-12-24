package slanglsp.editor.inspections.naming

import com.intellij.analysis.AnalysisScope
import com.intellij.application.options.CodeStyle
import com.intellij.codeInspection.BatchQuickFix
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.ex.GlobalInspectionContextEx
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import java.nio.file.Path
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.editor.AnnotationRecorder
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.editor.inspections.naming.NamingParameters.collect
import slanglsp.editor.inspections.packing.PackingTarget
import slanglsp.editor.inspections.packing.StructPackingInspection
import slanglsp.editor.inspections.unused.UnusedSymbolsAnnotator
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.language.DeclarationParameters
import slanglsp.settings.codestyle.NamingRule
import slanglsp.settings.codestyle.NamingRule.Companion.defaults
import slanglsp.settings.codestyle.SlangCodeStyleSettings
import slanglsp.settings.project.ProjectSettings

internal class NamingInspectionTest {
    @Test
    @Timeout(60)
    fun batchRenameFollowsAFieldMovedByRepackingAnOpenStruct() {
        val fixture = NativeServerSupport.isolatedFixture("RepackAndRename")
        val naming = InconsistentNamingInspection()
        val packing = StructPackingInspection().apply { target = PackingTarget.VULKAN }
        val source = """
            struct Data { float scalar; float3 large_value; };
            StructuredBuffer<Data> data;
            float readValue() { return data[0].large_value.x; }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            runInEdtAndWait {
                fixture.enableInspections(naming, packing)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("data.slang", source)
                CodeStyle.getSettings(file).getCustomSettings(SlangCodeStyleSettings::class.java).setNamingRules(listOf(
                    NamingRule("Fields", NamingRule.Category.FIELDS, NamingRule.Style.LOWER_CAMEL_CASE, "", ""),
                ))
            }
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext()
            val rename = naming.checkFile(file, context, manager).single()
            val repack = packing.checkFile(file, context, manager).single()
            runInEdtAndWait { fixture.configureFromExistingVirtualFile(file.virtualFile) }
            NativeServerSupport.awaitLiveSymbols(file)
            runInEdtAndWait {
                val views = UsageViewManager.getInstance(project)
                for (problem in listOf(repack, rename)) {
                    val fix = problem.fixes!!.filterIsInstance<BatchQuickFix>().single()
                    var refreshed = false
                    fix.applyFix(project, arrayOf(problem), mutableListOf()) { refreshed = true }
                    PlatformTestUtil.waitWithEventsDispatching(
                        "Batch fix completed", { refreshed || views.selectedUsageView != null }, 20,
                    )
                    Assertions.assertTrue(refreshed, problem.descriptionTemplate)
                }
                Assertions.assertEquals(
                    source.replace("float scalar; float3 large_value;", "float3 large_value; float scalar;")
                        .replace("large_value", "largeValue"),
                    fixture.editor.document.text,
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

    @Test
    @Timeout(60)
    fun editorRenameResolvesOnlyItsRowAndRemainingBatchRenameUsesUpdatedOffsets() {
        val fixture = NativeServerSupport.isolatedFixture("OpenNamingResults")
        val inspection = InconsistentNamingInspection()
        val source = "float firstValue() { return 1; }\nfloat otherValue() { return firstValue(); }"
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            runInEdtAndWait {
                fixture.enableInspections(inspection)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("names.slang", source)
                CodeStyle.getSettings(file).getCustomSettings(SlangCodeStyleSettings::class.java).setNamingRules(defaults(false))
            }
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext() as GlobalInspectionContextEx
            runReadActionBlocking {
                context.currentScope = AnalysisScope(file)
                context.initializeTools(mutableListOf(), mutableListOf(), mutableListOf())
            }
            val problems = inspection.checkFile(file, context, manager)
            Assertions.assertEquals(2, problems.size)
            val presentation = runReadActionBlocking {
                problems.sortBy { it.psiElement.textOffset }
                val wrapper = context.tools.getValue(inspection.shortName).getEnabledTool(file)!!
                context.getPresentation(wrapper).also {
                    it.addProblemElement(checkNotNull(context.refManager.getReference(file)), *problems)
                }
            }
            runInEdtAndWait { fixture.configureFromExistingVirtualFile(file.virtualFile) }
            NativeServerSupport.awaitLiveSymbols(file)
            runInEdtAndWait {
                fixture.editor.caretModel.moveToOffset(source.indexOf("firstValue"))
                val fix = fixture.availableIntentions.single { it.text.contains("first_value") }
                fix.invoke(project, fixture.editor, file)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Editor rename resolved its batch row", { presentation.isProblemResolved(problems.first()) }, 20,
                )
                Assertions.assertFalse(presentation.isProblemResolved(problems.last()))
                Assertions.assertEquals(source.replace("firstValue", "first_value"), file.text)
            }
            // The inspection row resolves on the EDT before slangd receives the new offsets.
            NativeServerSupport.awaitLiveSymbols(file)
            runInEdtAndWait {
                val remaining = problems.last()
                val batch = remaining.fixes!!.filterIsInstance<BatchQuickFix>().single()
                var refreshed = false
                batch.applyFix(project, arrayOf(remaining), mutableListOf()) { refreshed = true }
                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Remaining rename completed", { refreshed || views.selectedUsageView != null }, 20,
                )
                Assertions.assertTrue(refreshed, views.selectedUsageView?.usages?.map { it.presentation.plainText }.toString())
                Assertions.assertEquals(source.replace("firstValue", "first_value").replace("otherValue", "other_value"), file.text)
                Assertions.assertTrue(presentation.isProblemResolved(remaining))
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
    fun tracksRepeatedParametersAndMergedNamespacesAcrossBatchEdits() {
        val fixture = NativeServerSupport.isolatedFixture("RelatedNaming")
        val first = """
            namespace lighting {
                public func first(page_grid: float, chunk_slot: float) -> float { return page_grid + chunk_slot; }
                public func next(page_grid: float) -> float { return page_grid; }
            }
        """.trimIndent()
        val second = "namespace lighting { public func other(page_grid: float) -> float { return page_grid; } }"
        val calls = "import first; import second; float f() { return lighting::first(1, 2) + lighting::other(3); }"
        lateinit var files: List<PsiFile>
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(InconsistentNamingInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                files = listOf(
                    fixture.addFileToProject("first.slang", first),
                    fixture.addFileToProject("second.slang", second),
                    fixture.addFileToProject("calls.slang", calls),
                )
                CodeStyle.getSettings(files.first()).getCustomSettings(SlangCodeStyleSettings::class.java)
                    .setNamingRules(listOf(
                        NamingRule("Parameters", NamingRule.Category.PARAMETERS, NamingRule.Style.LOWER_CAMEL_CASE, "", ""),
                        NamingRule("Namespaces", NamingRule.Category.NAMESPACES, NamingRule.Style.UPPER_CAMEL_CASE, "", ""),
                    ))
            }
            val project = fixture.project
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext()
            val problems = files.take(2).flatMap { InconsistentNamingInspection().checkFile(it, context, manager).asList() }
            Assertions.assertEquals(6, problems.size, problems.joinToString { it.descriptionTemplate })
            runInEdtAndWait {
                val views = UsageViewManager.getInstance(project)
                val fix = problems.first().fixes!!.filterIsInstance<BatchQuickFix>().single()
                var refreshed = false
                fix.applyFix(project, problems.toTypedArray(), mutableListOf()) { refreshed = true }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Related fixes completed", { refreshed || views.selectedUsageView != null }, 30,
                )
                Assertions.assertTrue(refreshed, views.selectedUsageView?.usages?.map { it.presentation.plainText }.toString())
                Assertions.assertEquals(
                    listOf(first, second, calls).map {
                        it.replace("lighting", "Lighting").replace("page_grid", "pageGrid").replace("chunk_slot", "chunkSlot")
                    },
                    files.map { it.text },
                )
            }
        } finally {
            NativeServerSupport.stop(fixture.project)
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @Timeout(60)
    fun showsOneNativeSummaryForStaleNamingFixes() {
        val fixture = NativeServerSupport.isolatedFixture("PartialBatchNaming")
        val source = "float goodName() { return 1; }\nfloat staleName() { return 2; }\n"
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                fixture.enableInspections(InconsistentNamingInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("naming.slang", source)
                CodeStyle.getSettings(file).getCustomSettings(SlangCodeStyleSettings::class.java).setNamingRules(defaults(false))
            }
            val project = fixture.project
            val manager = InspectionManager.getInstance(project)
            val problems = InconsistentNamingInspection().checkFile(file, manager.createNewGlobalContext(), manager)
                .sortedBy { it.descriptionTemplate }
            Assertions.assertEquals(2, problems.size)

            runInEdtAndWait {
                TestDialogManager.setTestDialog({ error("Unexpected error dialog: $it") }, fixture.testRootDisposable)
                val documents = PsiDocumentManager.getInstance(project)
                val document = checkNotNull(documents.getDocument(file))
                val offset = source.indexOf("staleName")
                WriteCommandAction.runWriteCommandAction(project) {
                    document.replaceString(offset, offset + "staleName".length, "changedName")
                    documents.commitDocument(document)
                }

                val fix = problems.first().fixes!!.filterIsInstance<BatchQuickFix>().single()
                fix.applyFix(project, problems.toTypedArray(), mutableListOf()) {
                    error("Only the applied descriptor may be resolved")
                }
                val views = UsageViewManager.getInstance(project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Unapplied naming fix opens the native summary", { views.selectedUsageView != null }, 30,
                )
                val summary = checkNotNull(views.selectedUsageView)
                Assertions.assertEquals("Unresolved Slang Symbols", summary.presentation.tabText)
                Assertions.assertTrue(summary.usages.single().presentation.plainText.contains("staleName"))
                Assertions.assertEquals(source.replace("goodName", "good_name").replace("staleName", "changedName"), document.text)
                summary.close()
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
    fun liveNamingWaitsForTheDeclarationRatherThanARecoveredSymbol() {
        val fixture = NativeServerSupport.isolatedFixture("TypingNaming")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val file = fixture.configureByText("typing.slang", "")
                val name = "testFunction"
                val start = "float ".length
                val end = start + name.length
                fun collect(
                    text: String,
                    kind: SymbolKind,
                    onTheFly: Boolean,
                    symbolEnd: Int = text.length,
                ): List<NamingAnnotator.Candidate> {
                    val document = EditorFactory.getInstance().createDocument(text)
                    val input = UnusedSymbolsAnnotator.Input(file, document, text)
                    val selection = Range(Position(0, start), Position(0, end))
                    val symbol = DocumentSymbol(name, kind, Range(Position(0, 0), Position(0, symbolEnd)), selection)
                    val candidates = linkedMapOf<Int?, NamingAnnotator.Candidate?>()
                    val facts = checkNotNull(DeclarationFacts.collect(input, symbol))
                    NamingAnnotator.Analysis.collect(
                        text, facts, null, candidates, onTheFly, shareUnusedInputs = onTheFly,
                    )
                    return candidates.values.filterNotNull()
                }

                for (kind in listOf(SymbolKind.Function, SymbolKind.Variable)) {
                    for (suffix in listOf("", " ", " /* comment */")) {
                        Assertions.assertTrue(collect("float $name$suffix", kind, onTheFly = true).isEmpty())
                    }
                }
                Assertions.assertTrue(collect("float $name(float InputValue", SymbolKind.Function, onTheFly = true).isEmpty())
                val complete = "float $name(float InputValue)"
                Assertions.assertEquals(
                    listOf(name, "InputValue"),
                    collect(complete, SymbolKind.Function, onTheFly = true).map { it.name },
                )
                val truncated = "float $name<T>(float First, float Last"
                Assertions.assertTrue(collect(truncated, SymbolKind.Function, onTheFly = true).isEmpty())
                Assertions.assertEquals(
                    listOf(name, "T", "First"),
                    collect(truncated, SymbolKind.Function, onTheFly = false).map { it.name },
                )
                Assertions.assertEquals(
                    listOf(name, "T", "First"),
                    collect("$truncated)", SymbolKind.Function, onTheFly = true, symbolEnd = truncated.length).map { it.name },
                )
                Assertions.assertEquals(
                    listOf(name),
                    collect("float $name;", SymbolKind.Variable, onTheFly = true).map { it.name },
                )
                Assertions.assertEquals(
                    listOf(name),
                    collect("float $name", SymbolKind.Function, onTheFly = false).map { it.name },
                )
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun parameterDiscoverySkipsUnnamedTypesAndHandlesGenerics() {
        val text = "<element_type, let Count : int>(const MyType, MyType namedValue, float scalarValue : TEXCOORD0)"
        val candidates = LinkedHashMap<Int?, NamingAnnotator.Candidate?>()
        collect(DeclarationParameters.syntax(text, 0, text.length).parameters, candidates)
        Assertions.assertEquals(
            mutableListOf<String?>("element_type", "Count", "namedValue", "scalarValue"),
            candidates.values.filterNotNull().map { it.name })
        Assertions.assertEquals(NamingRule.Category.GENERIC_PARAMETERS, candidates.values.first()?.category)
    }

    @Test
    @Timeout(90)
    fun appliesIndependentBatchNamingFixesInOneUndoableEdit() {
        val fixture = NativeServerSupport.isolatedFixture("BatchNaming")
        runInEdtAndWait { fixture.setUp() }

        try {
            val source = """
                float firstFunction(float inputValue) {
                    float localValue = inputValue;
                    return localValue;
                }
                float secondFunction() { return firstFunction(1); }
            """.trimIndent()
            val otherSource = """
                float otherFunction() { return 2; }
            """.trimIndent()
            val project = fixture.project
            lateinit var files: List<PsiFile>
            runInEdtAndWait {
                fixture.enableInspections(InconsistentNamingInspection())
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                files = listOf(
                    fixture.addFileToProject("first.slang", source),
                    fixture.addFileToProject("second.slang", otherSource),
                ).onEach { file ->
                    CodeStyle.getSettings(file)
                        .getCustomSettings(SlangCodeStyleSettings::class.java)
                        .setNamingRules(defaults(false))
                }
            }
            val manager = InspectionManager.getInstance(project)
            val context = manager.createNewGlobalContext()
            val problems = files.flatMap { InconsistentNamingInspection().checkFile(it, context, manager).asList() }
            Assertions.assertEquals(5, problems.size, problems.joinToString { it.descriptionTemplate })

            runInEdtAndWait {
                val errors = mutableListOf<String>()
                TestDialogManager.setTestDialog({ message ->
                    errors.add(message)
                    0
                }, fixture.testRootDisposable)

                val documents = files.map { checkNotNull(PsiDocumentManager.getInstance(project).getDocument(it)) }
                val expected = listOf(
                    source
                        .replace("firstFunction", "first_function")
                        .replace("secondFunction", "second_function")
                        .replace("inputValue", "input_value")
                        .replace("localValue", "local_value"),
                    otherSource.replace("otherFunction", "other_function"),
                )

                // Use the same cumulative fix entry point as the inspection results tree.
                val quickFix = problems.first().fixes!!.single()
                Assertions.assertEquals("Rename Selected", quickFix.familyName)
                val batch = quickFix as BatchQuickFix
                var refreshed = false
                batch.applyFix(project, problems.toTypedArray(), mutableListOf()) { refreshed = true }
                PlatformTestUtil.waitWithEventsDispatching(
                    "All naming fixes applied",
                    { errors.isNotEmpty() || refreshed },
                    30,
                )
                Assertions.assertTrue(errors.isEmpty(), errors.toString())
                Assertions.assertEquals(expected, documents.map { it.text })
                UndoManager.getInstance(project).undo(null)
                Assertions.assertEquals(listOf(source, otherSource), documents.map { it.text })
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
    @Timeout(90)
    @Throws(Exception::class)
    fun serverDeclarationsHighlightsProfileAndRenameAction() {
        val executable = TestDependencies.slangd()
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture =
            factory.createCodeInsightFixture(
                factory.createLightFixtureBuilder("NamingInspection").getFixture(), TempDirTestFixtureImpl())
        runInEdtAndWait { fixture.setUp() }
        try {
            val source =
                """
                    struct TestStruct { float fieldValue; };
                    float testFunction(float inputValue) {
                        float localValue = inputValue;
                        return localValue;
                    }
                    float useValue() { return testFunction(1); }
                    [shader("compute")]
                    [numthreads(1, 1, 1)]
                    void computeMain() {}
                    
                    """
                    .trimIndent()
            val files = arrayOfNulls<PsiFile>(1)
            val annotator = NamingAnnotator()
            val input = arrayOfNulls<NamingAnnotator.Input>(1)
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val state = ProjectSettings.getInstance(fixture.project).getState()
                state.explicitSlangdLocation = Path.of(executable).parent.toString()
                state.useLocalVcpkgSlangd = false
                ProjectSettings.getInstance(fixture.project).loadState(state)
                files[0] = fixture.addFileToProject("naming.slang", source)
                NativeServerSupport.enable(fixture.project)
                fixture.enableInspections(InconsistentNamingInspection(), UnusedSymbolsInspection())
                CodeStyle.getSettings(files[0]!!)
                    .getCustomSettings<SlangCodeStyleSettings?>(SlangCodeStyleSettings::class.java)
                    .setNamingRules(defaults(false))
                input[0] = annotator.collectInformation(files[0]!!)
                Assertions.assertNotNull(input[0])
            }
            ProgressManager.getInstance()
                .runProcess(
                    {
                        val batch = annotator.doAnnotate(checkNotNull(input[0]))
                        Assertions.assertNotNull(batch, "An unopened file must not require an editor cache")
                        Assertions.assertNull(batch!!.failure)
                        Assertions.assertTrue(
                            batch.violations.any { it.candidate.name == "testFunction" })
                    },
                    EmptyProgressIndicator())
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(files[0]!!.virtualFile)
            }
            NativeServerSupport.awaitLiveSymbols(files[0]!!)
            runInEdtAndWait {
                input[0] = annotator.collectInformation(files[0]!!, fixture.editor, false)
            }
            val compliant = ProgressManager.getInstance().runProcess<NamingAnnotator.Result?>(
                { annotator.doAnnotate(checkNotNull(input[0]).copy(rules = defaults(true))) }, EmptyProgressIndicator(),
            )
            Assertions.assertTrue(checkNotNull(compliant).violations.isEmpty())
            Assertions.assertTrue(compliant.unusedOffsets.isEmpty())

            val result = arrayOfNulls<NamingAnnotator.Result>(1)
            ProgressManager.getInstance()
                .runProcess({ result[0] = annotator.doAnnotate(checkNotNull(input[0])) }, EmptyProgressIndicator())
            Assertions.assertNotNull(result[0])
            val expectedCategories =
                mapOf(
                    "TestStruct" to NamingRule.Category.TYPES,
                    "fieldValue" to NamingRule.Category.FIELDS,
                    "testFunction" to NamingRule.Category.FUNCTIONS,
                    "inputValue" to NamingRule.Category.PARAMETERS,
                    "localValue" to NamingRule.Category.LOCALS,
                )

            val candidates = result[0]!!.violations.map { it.candidate }
            for (expected in expectedCategories.entries) {
                Assertions.assertTrue(
                    candidates.any { it.name == expected.key && it.category == expected.value },
                    "$expected: $candidates")
            }
            Assertions.assertFalse(candidates.any { it.name == "computeMain" })
            runInEdtAndWait {
                val holder = AnnotationRecorder()
                annotator.apply(files[0]!!, result[0], holder.holder())
                Assertions.assertTrue(source.indexOf("TestStruct") in result[0]!!.unusedOffsets)
                val unusedNaming =
                    holder
                        .stream()
                        .filter { a -> a.startOffset == source.indexOf("TestStruct") }
                        .findFirst()
                        .orElseThrow()
                Assertions.assertNull(unusedNaming.message, "Unused takes precedence only in hover text")
                Assertions.assertNull(unusedNaming.tooltip, "Naming must not own the unused hover")
                Assertions.assertEquals(HighlightSeverity.INFORMATION, unusedNaming.severity)
                Assertions.assertEquals(2, unusedNaming.endOffset - unusedNaming.startOffset)
                val unusedRename = unusedNaming.quickFixes.first()
                Assertions.assertEquals("Rename to 'test_struct'", unusedRename.quickFix.text)
                Assertions.assertEquals("TestStruct".length, unusedRename.textRange?.length)
                Assertions.assertTrue(unusedRename.quickFix.isAvailable(fixture.project, fixture.editor, files[0]))
                val warning =
                    holder
                        .stream()
                        .filter { a -> a.startOffset == source.indexOf("testFunction") }
                        .findFirst()
                        .orElseThrow()
                Assertions.assertEquals(2, warning.endOffset - warning.startOffset)
                Assertions.assertEquals(
                    "Name 'testFunction' does not match rule 'Global functions'. Suggested name is 'test_function'.",
                    warning.message)
                val fix = warning.quickFixes.first()
                Assertions.assertEquals("Rename to 'test_function'", fix.quickFix.text)
                Assertions.assertEquals("testFunction".length, fix.textRange?.length)
                Assertions.assertTrue(fix.quickFix.isAvailable(fixture.project, fixture.editor, files[0]))
                fix.quickFix.invoke(fixture.project, fixture.editor, files[0])
                val views = UsageViewManager.getInstance(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Naming rename applied", { fixture.editor.document.text.contains("test_function") }, 30)
                Assertions.assertNull(views.selectedUsageView, "Ordinary naming fixes must not open a preview")
                Assertions.assertEquals(source.replace("testFunction", "test_function"), fixture.editor.document.text)
                UndoManager.getInstance(fixture.project).undo(null)
                Assertions.assertEquals(source, fixture.editor.document.text)

                val profile = InspectionProfileManager.getInstance(fixture.project).currentProfile
                profile.setToolEnabled(InconsistentNamingInspection.ID, false, fixture.project)
                Assertions.assertNull(annotator.collectInformation(files[0]!!))
                profile.setToolEnabled(InconsistentNamingInspection.ID, true, fixture.project)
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
