package slanglsp.gpu.validation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.validation.ValidationReport
import slanglsp.editor.NativeServerSupport
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

@Tag("platform")
@Timeout(60)
internal class PipelineValidationTest {
    @Test
    fun publishesOnlyCurrentSameVariantPairs(@TempDir temporary: Path) {
        val fixture = IdeaTestFixtureFactory.getFixtureFactory()
            .createFixtureBuilder("PipelineValidation", temporary.toRealPath(), false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val base = Path.of(checkNotNull(project.basePath))
            val settings = ProjectSettings.getInstance(project)
            val variant = ShaderVariant()
            val other = ShaderVariant(name = "Other")
            runInEdtAndWait {
                NativeServerSupport.enable(project)
                val state = settings.state
                settings.setState(state.copy(
                    explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString(),
                    enableSearchingSubDirectoriesOfWorkspace = false,
                    shaderBuilds = state.shaderBuilds.copy(variants = listOf(variant, other), validation = ValidationMode.OFF),
                ))
            }
            fun add(name: String, text: String) = checkNotNull(
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Files.writeString(base.resolve(name), text)),
            )
            val relationship = """
                [{"name":"Tiles","writer":{"file":"a.slang","entry":"produce","buffer":"tiles"},
                  "reader":{"file":"b.slang","entry":"consume","buffer":"tiles"}}]
            """.trimIndent()
            val config = add(PIPELINE_FILE, relationship)
            val documents = FileDocumentManager.getInstance()
            fun configure(text: String) = runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    checkNotNull(documents.getDocument(config)).replaceAllText(text)
                }
            }
            val writer = """
                struct Tile { float scale; float weight; };
                RWStructuredBuffer<Tile> tiles;
                [shader("compute")] [numthreads(1,1,1)] void produce() { tiles[0].weight = 1; }
            """.trimIndent()
            val reader = """
                struct Tile { float weight; float scale; };
                StructuredBuffer<Tile> tiles;
                [shader("fragment")] float consume() : SV_Target { return tiles[0].weight; }
            """.trimIndent()
            val first = ShaderTarget(add("a.slang", writer), "produce", "compute", writer.indexOf("produce"))
            val second = ShaderTarget(add("b.slang", reader), "consume", "fragment", reader.indexOf("consume"))
            val validation = project.service<ShaderValidation>()
            val compiler = project.service<ShaderCompiler>()
            fun validate(target: ShaderTarget, options: ShaderVariant) {
                val request = validation.beginExplicit(target, options)
                val result = runBlocking(Dispatchers.IO) { compiler.compile(target, options, validation = true) }
                assertTrue(result.success, result.toString())
                assertNotNull(result.shaderInterface)
                validation.finishExplicit(request, result)
            }
            validate(first, other)
            validate(second, variant)
            val reports = validation.results()
            assertEquals(reports, runReadActionBlocking { pipelineDiagnostics(project, reports) })
            validate(first, variant)
            fun warning() = NativeServerSupport.awaitResult { validation.diagnostics(second.file).singleOrNull() }
            val issue = checkNotNull(warning()).first
            assertEquals(2, issue.line)
            assertTrue("Tiles" in issue.message && "weight" in issue.message, issue.message)
            val current = validation.results().filter { it.variant == variant }
            val output = checkNotNull(current.single { it.target == first }.result)
            val input = checkNotNull(current.single { it.target == second }.result)
            assertNotNull(compiler.currentEvidence(first, variant, output))
            assertNull(compiler.currentEvidence(first, variant, input))
            assertNull(compiler.currentEvidence(first.copy(stage = "fragment"), variant, output))
            assertNull(compiler.currentEvidence(first, variant.copy(profile = "spirv_1_4"), output))
            assertNull(compiler.currentEvidence(first, variant, output.copy(completeInputs = false)))
            assertNull(compiler.currentEvidence(first, other, output))
            fun derived(builds: List<ValidationReport> = current) =
                runReadActionBlocking { pipelineDiagnostics(project, builds).drop(builds.size) }
            assertEquals(1, derived().size)
            fun cleared() = assertNotNull(NativeServerSupport.awaitResult {
                true.takeIf { validation.diagnostics(second.file).isEmpty() }
            })
            configure(relationship.removeSuffix("}]") + ""","host":{"stride":8,"offsets":{"weight":0}}}]""")
            // Only the writer disagrees with the host. The original pair warning still belongs to the reader.
            assertEquals(listOf(first, second), derived().map { it.target })
            val writers = current.filter { it.target == first }
            val hostIssue = checkNotNull(derived(writers).single().result).diagnostics.single()
            assertEquals(2, hostIssue.line)
            assertTrue("weight" in hostIssue.message && "tiles" in hostIssue.message, hostIssue.message)
            assertTrue(derived(writers + writers).isEmpty())
            runInEdtAndWait {
                val document = checkNotNull(documents.getDocument(first.file))
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(0, "\n")
                }
                // Finish the PSI revision before recompiling the still-unsaved document.
                PsiDocumentManager.getInstance(project).commitDocument(document)
            }
            cleared()
            // Retained copies still say PASSED. The compiler invalidation must independently reject them.
            assertNull(compiler.currentEvidence(first, variant, output))
            assertTrue(derived().isEmpty())
            configure(relationship)
            validate(first.copy(offset = first.offset + 1), variant)
            val refreshed = validation.results().filter { it.variant == variant }
            for ((target, _, _, result) in refreshed) {
                assertNotNull(compiler.currentEvidence(target, variant, checkNotNull(result)), target.entry)
            }
            assertEquals(1, derived(refreshed).size)
            assertNotNull(warning())
            assertTrue(derived().isEmpty())
            configure("[]")
            cleared()
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
