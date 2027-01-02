package slanglsp.build

import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.build.engine.outputChecks
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.SourceDiagnostics
import slanglsp.build.validation.ValidationCoverage
import slanglsp.build.engine.compilerRequests
import slanglsp.editor.NativeServerSupport
import slanglsp.language.dependencies.ShaderDependencies
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Timeout(60)
internal class ShaderValidationTest {
    @Test
    fun liveFrontendDebouncesEditsAndClearsAfterRepairWithVariantChecksOff() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("SourceDiagnostics")
        fixture.setUp()
        try {
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) { fixture.tempDirPath }
            val project = fixture.project
            project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
            val file = fixture.addFileToProject("live.slang", "int f() { return 0; }").virtualFile
            fixture.configureFromExistingVirtualFile(file)
            val live = project.service<SourceDiagnostics>()
            val worker = project.service<ShaderCompiler>().worker
            val starts = worker.requests
            fun edit(value: String) {
                WriteCommandAction.runWriteCommandAction(project) {
                    fixture.editor.document.replaceAllText("int f() { return $value; }")
                }
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
            edit("obsolete")
            edit("missingValue")
            PlatformTestUtil.waitWithEventsDispatching("frontend error", {
                live.issues(file)?.singleOrNull()?.message?.contains("missingValue") == true
            }, 5)
            assertEquals(starts + 1, worker.requests)
            assertEquals(1, fixture.doHighlighting().count { it.description?.contains("missingValue") == true })
            val started = System.nanoTime()
            edit("1")
            assertEquals(null, live.issues(file))
            PlatformTestUtil.waitWithEventsDispatching("frontend repair", { live.issues(file)?.isEmpty() == true }, 5)
            println("Warm frontend repair including debounce: ${(System.nanoTime() - started) / 1_000_000} ms")
            assertEquals(starts + 2, worker.requests)
            assertFalse(fixture.doHighlighting().any { it.description?.contains("missingValue") == true })

            val header = fixture.addFileToProject("local.slangh", "int headerValue() { return 1; }\n")
            val documents = PsiDocumentManager.getInstance(project)
            val buffer = checkNotNull(documents.getDocument(header))
            WriteCommandAction.runWriteCommandAction(project) {
                fixture.editor.document.replaceAllText("#include \"local.slangh\"\nint f() { return headerValue(); }")
            }
            documents.commitAllDocuments()
            PlatformTestUtil.waitWithEventsDispatching("header resolved", { live.issues(file)?.isEmpty() == true }, 5)
            WriteCommandAction.runWriteCommandAction(project) { buffer.replaceAllText("int other() { return 2; }\n") }
            documents.commitAllDocuments()
            PlatformTestUtil.waitWithEventsDispatching("unsaved dependency", {
                live.issues(file)?.any { "headerValue" in it.message } == true
            }, 5)
            WriteCommandAction.runWriteCommandAction(project) { buffer.replaceAllText("int headerValue() { return 2; }\n") }
            documents.commitAllDocuments()
            PlatformTestUtil.waitWithEventsDispatching("header repaired", { live.issues(file)?.isEmpty() == true }, 5)
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun concurrentValidationsShareCompilerAndReuseUnchangedDependencies() = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("SharedValidation")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var shader: PsiFile
            val includes = (0 until 32).joinToString("\n") { "#include \"input$it.slangh\"" }
            val padding = "// " + " ".repeat(32768)
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    repeat(32) {
                        fixture.addFileToProject("input$it.slangh", "#define VALUE$it $it\n$padding\n")
                    }
                    shader = fixture.addFileToProject("shader.slang", """
                        $includes
                        [shader("fragment")] float shade() : SV_Target { return VALUE1; }
                    """.trimIndent())
                    fixture.tempDirPath
                }
                project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val compiler = project.service<ShaderCompiler>()
            compiler.awaitDependencies()
            val target = readAction { ShaderTargets.declared(shader).single() }
            val starts = compiler.worker.requests
            suspend fun validate() = compiler.compile(target, ShaderVariant(), validation = true)
            val alias = ShaderVariant(name = "Same flags", recordedFrom = "other label")
            val results = List(8) { index ->
                async {
                    if (index % 2 == 0) validate()
                    else compiler.compile(target.copy(offset = target.offset + 1), alias, validation = true)
                }
            }.awaitAll()
            assertTrue(results.all { it.success && it.inputs.size == 33 }) { results.first().log }
            assertNotNull(compiler.currentEvidence(target, alias, results.last()))
            assertNotNull(compiler.currentEvidence(target, ShaderVariant(), results.first()))
            val samples = List(110) {
                val start = System.nanoTime()
                assertTrue(validate().success)
                System.nanoTime() - start
            }.drop(10).sorted()
            println("Validation cache ns: median=${samples[49]}, p95=${samples[94]}, p99=${samples[98]}")
            assertEquals(1, compiler.worker.requests - starts)
            val changed = ShaderVariant(defines = listOf("QUALITY=2"))
            assertTrue(compiler.compile(target, changed, validation = true).success)
            assertEquals(2, compiler.worker.requests - starts)
            val dependency = results.first().inputs.single { it.name == "input1.slangh" }
            runInEdtAndWait {
                val document = checkNotNull(FileDocumentManager.getInstance().getDocument(dependency))
                WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText("#define VALUE1 broken\n") }
            }
            assertFalse(validate().success)
            assertEquals(3, compiler.worker.requests - starts)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun automaticChecksRejectOverlappingOutputAndClearAfterRepair() {
        val fixture = NativeServerSupport.isolatedFixture("ValidateOutput")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var shader: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    shader = fixture.addFileToProject("pass.slang", "// shader\n")
                    fixture.tempDirPath
                }
            }
            val validatorAvailable = "spirv-val" in outputChecks(project, ShaderOutput.SPIRV, false).tools
            if (System.getenv("SLANG_VERIFY_OUTPUT_TOOLS") == "1") {
                assertTrue(validatorAvailable, "Strict output verification requires spirv-val outside ${project.basePath}")
            } else {
                assumeTrue(validatorAvailable)
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val validation = project.service<ShaderValidation>()
            fun update(offset: Int) = runInEdtAndWait {
                val document = shader.fileDocument
                WriteCommandAction.runWriteCommandAction(project) {
                    document.replaceAllText("""
                        struct Tile { float scale; [[vk::offset($offset)]] float4 tint; float weight; };
                        StructuredBuffer<Tile> tiles;
                        [shader("fragment")] float shade() : SV_Target { return tiles[0].weight; }
                    """.trimIndent())
                }
                PsiDocumentManager.getInstance(project).commitDocument(document)
            }
            runInEdtAndWait {
                project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.TYPING, delayMillis = 200)
            }
            val file = shader.virtualFile
            update(0)
            assertNotNull(NativeServerSupport.awaitResult {
                validation.diagnostics(file).singleOrNull { "overlap" in it.second && "spirv-val" in it.second }
            })
            assertEquals(ValidationCoverage(failed = 1), validation.coverage(file))
            update(64)
            assertNotNull(NativeServerSupport.awaitResult {
                true.takeIf { validation.coverage(file).passed == 1 && validation.diagnostics(file).isEmpty() }
            })
            val compiler = project.service<ShaderCompiler>()
            val report = validation.results(file).single()
            fun evidence() = compiler.currentEvidence(report.target, report.variant, checkNotNull(report.result))
            assertNotNull(evidence())
            val starts = compilerRequests
            runInEdtAndWait { FileDocumentManager.getInstance().saveDocument(shader.fileDocument) }
            assertNotNull(evidence())
            assertEquals(starts, compilerRequests)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun explicitValidationSurvivesSwitchingAndTracksEditsWithAutomaticChecksOff() {
        val fixture = NativeServerSupport.isolatedFixture("ExplicitValidation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val first = ShaderVariant()
            val second = ShaderVariant("Other", defines = listOf("OTHER=1"))
            val options = BuildOptions(listOf(first, second), first.name, ValidationMode.OFF)
            val settings = project.service<ShaderBuildSettings>()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("explicit.slang", "void main() {}\n")
                    fixture.tempDirPath
                }
                settings.options = options
            }
            val validation = project.service<ShaderValidation>()
            val source = file.virtualFile
            val target = ShaderTarget(source, "main", "compute", 5)
            validation.skipExplicit(target, first)
            val issue = ShaderDiagnostic(source, 1, 6, "bad value", true)
            validation.finishExplicit(validation.beginExplicit(target, second), ShaderResult(ValidationOutcome.SOURCE_ERROR, listOf(issue)))
            assertEquals(ValidationCoverage(skipped = 1), validation.coverage(source))
            assertNotNull(NativeServerSupport.awaitResult { validation.variantErrors(source).singleOrNull() })
            assertTrue(validation.diagnostics(source).isEmpty())
            runInEdtAndWait { settings.options = options.copy(selected = second.name) }
            assertEquals(ValidationCoverage(failed = 1), validation.coverage(source))
            assertNotNull(NativeServerSupport.awaitResult { validation.diagnostics(source).singleOrNull() })
            assertTrue(validation.variantErrors(source).isEmpty())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { file.fileDocument.insertString(0, "\n") }
            }
            assertEquals(ValidationCoverage(stale = 1), validation.coverage(source))
            assertEquals(2, validation.results(source).size)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun remembersCompilerOnlyDependenciesAndSupersedesEarlierEdits() {
        val fixture = NativeServerSupport.isolatedFixture("ValidateMacroHeader")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var header: PsiFile
            lateinit var shader: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    header = fixture.addFileToProject("data.slangh", "float shade() { return 1; }\n")
                    shader = fixture.addFileToProject("pass.slang", """
                        #define INPUT "data.slangh"
                        #include INPUT
                        [shader("fragment")] float4 illuminate() : SV_Target { return shade(); }
                    """.trimIndent())
                    fixture.tempDirPath
                }
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val validation = project.service<ShaderValidation>()
            val target = runReadActionBlocking {
                assertTrue(ShaderDependencies.affectedFiles(header).isEmpty())
                ShaderTargets.declared(shader).single()
            }
            val result = runBlocking(Dispatchers.IO) {
                project.service<ShaderCompiler>().compile(target, ShaderVariant(), validation = true)
            }
            assertTrue(result.success && result.completeInputs) { result.toString() }
            assertEquals(listOf(target), runReadActionBlocking { ShaderTargets.affected(header) })
            val worker = project.service<ShaderCompiler>().worker
            val starts = worker.requests
            runInEdtAndWait {
                project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.TYPING, delayMillis = 200)
                val document = header.fileDocument
                for (value in listOf("obsolete", "latest")) {
                    WriteCommandAction.runWriteCommandAction(project) {
                        document.replaceAllText("float shade() { return $value; }\n")
                    }
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
            }
            val issues = NativeServerSupport.awaitResult {
                validation.diagnostics(header.virtualFile).takeIf { list -> list.any { "latest" in it.second } }
            }
            assertNotNull(issues)
            assertTrue(issues.orEmpty().none { "obsolete" in it.second })
            assertEquals(starts + 1, worker.requests)
            runInEdtAndWait { TrustedProjects.setProjectTrusted(project, false) }
            assertNotNull(NativeServerSupport.awaitResult { true.takeIf { validation.diagnostics(header.virtualFile).isEmpty() } })
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun sharedHeaderRebuildsOnlyActiveStagesAndPublishesAndClearsNativeProblems() {
        val fixture = NativeServerSupport.isolatedFixture("ValidateShaderHeader")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var header: PsiFile
            val valid = "float shade() { return 1; }\n"
            val invalid = "float shade() { return missingColor; }\n"
            val source = """
                #include "shared.slangh"
                #if QUALITY == 2
                [shader("fragment")] float4 high() : SV_Target { return shade(); }
                #else
                [shader("fragment")] float4 low() : SV_Target { return shade(); }
                #endif
            """.trimIndent()
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                header = fixture.addFileToProject("shared.slangh", valid)
                fixture.addFileToProject("scene.slang", source)
                fixture.addFileToProject("other.slang", """[shader("compute")] void other() {}""")
                val settings = ProjectSettings.getInstance(project)
                settings.setState(settings.state.copy(
                    explicitSlangdLocation = Path.of(System.getProperty("slang.test.executable")).parent.toString(),
                    useLocalVcpkgSlangd = false,
                ))
                NativeServerSupport.disable(project)
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val validation = project.service<ShaderValidation>()
            val settings = project.service<ShaderBuildSettings>()
            val variant = ShaderVariant("High", defines = listOf("QUALITY=2"))
            val low = ShaderVariant("Low", defines = listOf("QUALITY=1"))
            val options = BuildOptions(listOf(low, variant), "High", ValidationMode.TYPING, 200)
            assertEquals(ValidationMode.SAVE, settings.options.validation)
            runInEdtAndWait { settings.options = options }
            val target = runReadActionBlocking {
                val targets = ShaderTargets.affected(header)
                assertEquals(listOf("high", "low"), targets.map { it.entry })
                ShaderTargets.active(project, targets).single()
            }
            assertEquals("high", target.entry)
            val compiler = project.service<ShaderCompiler>()
            assertThrows(IOException::class.java) {
                runBlocking(Dispatchers.IO) { compiler.compile(target, variant, validation = true) }
            }
            runInEdtAndWait { TrustedProjects.setProjectTrusted(project, true) }
            val type = ConfigurationTypeUtil.findConfigurationType(ShaderRunType::class.java)
            val run = type.configurationFactories.single().createTemplateConfiguration(project) as ShaderRunConfiguration
            run.settings.source = target.file.path
            run.settings.entry = "high"
            run.settings.variant = "Deleted"
            assertThrows(RuntimeConfigurationError::class.java) { run.checkConfiguration() }
            run.settings.variant = "High"
            run.checkConfiguration()
            fun execute(): Int? {
                val process = project.service<RunShaders>().start(target.file.toNioPath(), "high", variant)
                process.startNotify()
                assertTrue(process.waitFor(30.seconds.inWholeMilliseconds))
                return process.exitCode
            }
            assertEquals(0, execute())
            fun validate() = runBlocking(Dispatchers.IO) { compiler.compile(target, variant, validation = true) }
            val first = validate()
            assertTrue(first.success) { first.toString() }
            assertTrue(header.virtualFile in first.inputs)
            val starts = compilerRequests
            assertTrue(validate().success)
            assertEquals(starts, compilerRequests)
            val documents = FileDocumentManager.getInstance()
            val file = header.virtualFile
            val document = runReadActionBlocking { checkNotNull(documents.getDocument(file)) }
            fun edit(text: String) = runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText(text) }
                PsiDocumentManager.getInstance(project).commitDocument(document)
            }
            val collector = ProblemsCollector.getInstance(project)
            fun published() = validation.diagnostics(file).any { "missingColor" in it.second && "high" in it.second }
            fun await(expected: Boolean, recipe: ShaderVariant = variant) {
                assertNotNull(NativeServerSupport.awaitResult {
                    val visible = if (recipe == variant) published() else validation.variantErrors(file).any { it.variant == recipe }
                    true.takeIf {
                        visible == expected && collector.getFileProblems(file).any {
                            "missingColor" in it.text && recipe.name in it.text
                        } == expected
                    }
                }) { validation.results(file).toString() }
            }
            edit(invalid)
            await(true)
            assertFalse(validate().success)
            assertEquals(1, execute())
            assertTrue(documents.isDocumentUnsaved(document))
            assertFalse(validation.diagnostics(file).any { "low [" in it.second })
            edit(valid)
            await(false)
            runInEdtAndWait { settings.options = options.copy(validation = ValidationMode.SAVE) }
            edit(invalid)
            assertFalse(published())
            runInEdtAndWait { documents.saveDocument(document) }
            await(true)
            assertEquals(listOf(variant), validation.results(file).map { it.variant })

            val all = options.copy(validation = ValidationMode.SAVE_ALL)
            runInEdtAndWait { settings.options = all }
            edit("\n$invalid")
            await(false)
            runInEdtAndWait { documents.saveDocument(document) }
            await(true)
            await(true, low)
            assertEquals(all, settings.options)
            val entries = validation.results(file).map { it.target.entry to it.variant }.toSet()
            assertEquals(setOf("high" to variant, "low" to low), entries)
            assertTrue(validation.diagnostics(file).none { "Low" in it.second })
            runInEdtAndWait { settings.options = options.copy(validation = ValidationMode.SAVE) }
            await(false, low)
            await(true)
            runInEdtAndWait { settings.options = options.copy(validation = ValidationMode.OFF) }
            await(false)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
