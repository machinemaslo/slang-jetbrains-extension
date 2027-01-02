package slanglsp.build.validation

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.ValidationOutcome
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.matches

@Tag("platform")
@Timeout(45)
internal class ValidationProblemsTest {
    @Test
    fun nativeDuplicatesRequireMatchingLocationSeverityCodeAndOperands() {
        val native = Diagnostic(Range(Position(1, 3), Position(1, 8)), "[E00042] unknown\n  identifier 'item'")
        native.setCode(42)
        native.severity = DiagnosticSeverity.Error
        val issue = ShaderDiagnostic(null, 2, 4, "unknown identifier 'item'", true, code = "E00042")
        assertTrue(native.matches(issue))
        assertFalse(native.matches(issue.copy(column = 5)))
        assertFalse(native.matches(issue.copy(code = "E00043")))
        assertFalse(native.matches(issue.copy(error = false)))
        assertFalse(native.matches(issue.copy(message = "unknown identifier 'other'")))
    }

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
            val result = ShaderResult(ValidationOutcome.SOURCE_ERROR, listOf(issue))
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
                assertEquals(2, collector.getFileProblems(file).count { it.provider === problems })
                var current = true
                problems.update(reports, options) { current }
                assertSame(highlights, problems.highlights(file))
                problems.update(emptyList(), options) { false }
                assertSame(highlights, problems.highlights(file))
                current = false
                assertNull(problems.highlights(file))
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

    @Test
    fun inactiveWarningsNavigateWithoutSwitchingAndDisappearWhenInvalidated() {
        val fixture = NativeServerSupport.isolatedFixture("InactiveWarnings")
        runInEdtAndWait { fixture.setUp() }
        val problems = ValidationProblems(fixture.project)
        try {
            lateinit var file: VirtualFile
            runInEdtAndWait {
                file = fixture.addFileToProject("reader.slang", "// reader\nfloat tiles;\n").virtualFile
            }
            val active = ShaderVariant()
            val other = ShaderVariant("Mobile")
            val options = BuildOptions(listOf(active, other), active.name, ValidationMode.OFF)
            val issue = ShaderDiagnostic(file, 2, 7, "layout mismatch", false)
            val report = ValidationReport(
                ShaderTarget(file, "read", "fragment", 0), other, ValidationState.PASSED,
                ShaderResult(ValidationOutcome.VERIFIED, listOf(issue, issue)), setOf(file), explicit = true,
            )
            val collector = ProblemsCollector.getInstance(fixture.project)
            fun rows() = collector.getFileProblems(file).filter { it.provider === problems }
            runBlocking(Dispatchers.Default) {
                problems.update(listOf(report, report), options) { true }
                val row = rows().single() as FileProblem
                assertTrue(other.name in row.text)
                assertEquals(1, row.line)
                assertEquals(6, row.column)
                val highlights = checkNotNull(problems.highlights(file))
                assertTrue(highlights.diagnostics.isEmpty())
                assertTrue(highlights.errors.isEmpty())
                val link = row as Navigatable
                runInEdtAndWait {
                    assertTrue(link.canNavigateToSource())
                    link.navigate(true)
                    val editor = checkNotNull(FileEditorManager.getInstance(fixture.project).selectedTextEditor)
                    assertEquals("tiles", editor.selectionModel.selectedText)
                }
                val automatic = report.copy(explicit = false)
                problems.update(listOf(automatic), options.copy(validation = ValidationMode.SAVE)) { true }
                assertTrue(rows().isEmpty())
                assertFalse(link.canNavigate())
                problems.update(listOf(automatic), options.copy(validation = ValidationMode.SAVE_ALL)) { true }
                assertEquals(1, rows().size)
                assertTrue(checkNotNull(problems.highlights(file)).diagnostics.isEmpty())
                problems.update(listOf(report), options.copy(selected = other.name)) { true }
                assertEquals(issue, checkNotNull(problems.highlights(file)).diagnostics.single().first)
                problems.update(listOf(report.copy(state = ValidationState.STALE)), options) { true }
                assertTrue(rows().isEmpty())
                assertNull(problems.highlights(file))
            }
        } finally {
            runInEdtAndWait {
                problems.dispose()
                fixture.tearDown()
            }
        }
    }
}
