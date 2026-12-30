package slanglsp.build.validation

import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport

@Timeout(45)
internal class ValidationProblemsTest {
    @Test
    fun publishesCurrentHighlightsAndProblemsTogetherAndReusesUnchangedFiles() {
        val fixture = NativeServerSupport.isolatedFixture("ValidationPublication")
        runInEdtAndWait { fixture.setUp() }
        val problems = ValidationProblems(fixture.project)
        try {
            lateinit var file: VirtualFile
            runInEdtAndWait {
                file = fixture.addFileToProject("report.slang", "void main() {}\n").virtualFile
            }
            val active = ShaderVariant()
            val other = ShaderVariant("Alternate", target = "wgsl", profile = "")
            val options = BuildOptions(listOf(active, other), active.name, ValidationMode.OFF)
            val issue = ShaderDiagnostic(file, 1, 6, "invalid operation", true)
            val result = ShaderResult(false, listOf(issue))
            fun report(variant: ShaderVariant, index: Int) = ValidationReport(
                ShaderTarget(file, "entry$index", "compute", 5), variant, ValidationState.FAILED, result, setOf(file), true,
            )
            val reports = List(512) { report(active, it) } + report(other, 0)
            val collector = ProblemsCollector.getInstance(fixture.project)
            val starts = Compiler.processStarts
            runBlocking(Dispatchers.Default) {
                problems.update(reports, options) {
                    ApplicationManager.getApplication().assertIsDispatchThread()
                    false
                }
                assertNull(problems.highlights(file))
                problems.update(reports, options) { true }
                val highlights = checkNotNull(problems.highlights(file))
                val diagnostic = highlights.diagnostics.single()
                assertEquals(issue, diagnostic.first)
                assertTrue("entry511" in diagnostic.second)
                assertEquals(other, highlights.errors.single().variant)
                assertEquals(1, collector.getFileProblems(file).count { it.provider === problems })
                problems.update(reports, options) { true }
                assertSame(highlights, problems.highlights(file))
                problems.update(emptyList(), options) { false }
                assertSame(highlights, problems.highlights(file))
                problems.update(reports, options.copy(selected = other.name)) { true }
                val switched = checkNotNull(problems.highlights(file))
                assertTrue(other.name in switched.diagnostics.single().second)
                assertEquals(active, switched.errors.single().variant)
                problems.update(emptyList(), options) { true }
                assertNull(problems.highlights(file))
                assertTrue(collector.getFileProblems(file).none { it.provider === problems })
            }
            assertEquals(starts, Compiler.processStarts)
        } finally {
            runInEdtAndWait {
                problems.dispose()
                fixture.tearDown()
            }
        }
    }
}
