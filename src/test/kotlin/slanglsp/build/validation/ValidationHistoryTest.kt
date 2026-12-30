package slanglsp.build.validation

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.LightVirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.ValidationMode
import slanglsp.build.engine.DiagnosticLocation
import slanglsp.build.engine.shaderDiagnostics
import slanglsp.language.PreprocessorDirectives

internal class ValidationHistoryTest {
    private val main = LightVirtualFile("main.slang")
    private val header = LightVirtualFile("common.slangh")
    private val target = ShaderTarget(main, "shade", "fragment", 10)
    private val variant = ShaderVariant()
    private val passed = ShaderResult(true, emptyList())
    private val failed = ShaderResult(false, listOf(ShaderDiagnostic(header, 2, 5, "bad value", true)))
    private val history = ValidationHistory()

    @Test
    fun replacingOneStageKeepsSiblingMainFilesAndVariants() {
        val other = variant.copy(name = "Debug")
        val sibling = target.copy(stage = "vertex")
        val second = target.copy(file = LightVirtualFile("second.slang"))
        for (entry in listOf(target, sibling, second)) {
            history.finish(history.begin(entry, variant), failed)
        }
        history.finish(history.begin(target, other), passed)
        history.finish(history.begin(target.copy(offset = 20), variant), null)
        assertEquals(ValidationCoverage(failed = 2, unavailable = 1), history.coverage(null, variant))
        assertEquals(ValidationCoverage(passed = 1), history.coverage(main, other))
        assertEquals(setOf(sibling, second), history.diagnostics().map { it.target }.toSet())
        assertTrue(history.invalidate(header))
        assertFalse(history.invalidate(header))
        assertEquals(ValidationCoverage(stale = 2), history.coverage(header, variant))
        assertEquals(ValidationCoverage(passed = 1), history.coverage(main, other))
        history.retain(listOf(variant), automatic = true)
        assertEquals(0, history.coverage(main, other).total)
    }

    @Test
    fun supersededAndLateDepfileResultsCannotPublishSuccess() {
        val older = history.begin(target, variant)
        val newer = history.begin(target, variant)
        assertFalse(history.finish(older, passed))
        assertEquals(ValidationCoverage(running = 1), history.coverage(main, variant))
        history.invalidate(header)
        history.finish(newer, passed.copy(inputs = setOf(main, header), completeInputs = true))
        assertEquals(ValidationCoverage(stale = 1), history.coverage(header, variant))
        assertNull(history.results().single().result)
        val cancelled = history.begin(target, variant)
        history.finish(cancelled, passed, cancelled = true)
        assertFalse(history.finish(cancelled, passed))
        assertEquals(ValidationCoverage(cancelled = 1), history.coverage(main, variant))
        val backend = ShaderResult(false, listOf(ShaderDiagnostic(null, 1, 1, "DXC missing", true)))
        history.finish(history.begin(target, variant), backend)
        assertEquals(ValidationCoverage(unavailable = 1), history.coverage(main, variant))
    }

    @Test
    fun limitsLargeSharedHeaderBatchesAndAccountsForUncertainTargets() {
        val active = List(1200) { target.copy(entry = "entry$it") }
        val unknown = target.copy(entry = "unknown")
        val selection = TargetSelection(active + active.first().copy(offset = 50), listOf(unknown))
        for ((mode, limit) in listOf(ValidationMode.SAVE to 8, ValidationMode.TYPING to 2, ValidationMode.OFF to 0)) {
            val plan = AutomaticChecks(selection, mode)
            assertEquals(active.take(limit), plan.checks)
            assertEquals(1201 - limit, plan.skipped.size)
            assertTrue(unknown in plan.skipped)
            for (entry in plan.skipped) history.begin(entry, variant, header, skipped = true)
            for (entry in plan.checks) history.finish(history.begin(entry, variant, header), passed)
            assertEquals(ValidationCoverage(passed = limit, skipped = 1201 - limit), history.coverage(header, variant))
        }
        repeat(100) { history.begin(unknown, variant, LightVirtualFile("input$it.slangh"), skipped = true) }
        assertEquals(2, history.results().single { it.target == unknown }.sources.size)
        assertEquals(1200, history.coverage(header, variant).total)
    }

    @Test
    fun keepsRangesCodesRelatedNotesAndDistinctColumns() {
        val records = listOf(
            "42\terror\tmain\t1\t3\t1\t4\terror",
            "42\tspan\tmain\t1\t3\t2\t6\tunknown identifier",
            "88\tnote\theader\t2\t1\t2\t4\tdeclared here",
            "42\terror\tmain\t1\t8\t1\t9\tunknown identifier",
            "9\twarning\tmain\t2\t2\t0\t0\twarning",
        )
        val diagnostics = shaderDiagnostics(records) { name, _, column, _, end ->
            DiagnosticLocation(if (name == "main") main else header, column, end)
        }
        assertEquals(3, diagnostics.size)
        val first = diagnostics.first()
        assertEquals("42", first.code)
        assertEquals("unknown identifier", first.message)
        assertEquals(2, first.endLine)
        assertEquals(6, first.endColumn)
        assertEquals(header, first.notes.single().file)
        assertEquals("88", first.notes.single().code)
        assertEquals(listOf(3, 8), diagnostics.filter { it.error }.map { it.column })
        assertEquals(HighlightSeverity.WARNING, diagnostics.last().severity)
        assertNull(diagnostics.last().endLine)
    }

    @Test
    fun requiresCompilerConfirmedInactiveBodyAndFindsItsDirective() {
        val text = "#if A\nok\n#else\n#if B\nbad\n#endif\nalsoBad\n#endif\n"
        val directives = checkNotNull(PreprocessorDirectives.scan(text).completeDirectives)
        val bad = text.indexOf("bad")
        val other = text.indexOf("alsoBad")
        val inactive = listOf(TextRange.from(bad, 3), TextRange.from(other, 7))
        assertNull(inactiveDirective(bad, emptyList(), directives))
        assertNull(inactiveDirective(bad + 3, inactive, directives))
        assertNull(inactiveDirective(text.indexOf("ok"), inactive, directives))
        assertEquals(text.indexOf("#if B"), inactiveDirective(bad, inactive, directives))
        assertEquals(text.indexOf("#else"), inactiveDirective(other, inactive, directives))
    }
}
