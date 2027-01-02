package slanglsp.build.validation

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.LightVirtualFile
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.ValidationMode
import slanglsp.build.ValidationOutcome
import slanglsp.build.engine.DiagnosticLocation
import slanglsp.build.engine.shaderDiagnostics
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.StageSelection
import slanglsp.gpu.validation.spirv.CompiledInterface
import slanglsp.language.PreprocessorDirectives
import slanglsp.renderdoc.ShaderModule

internal class ValidationHistoryTest {
    private val main = LightVirtualFile("main.slang")
    private val header = LightVirtualFile("common.slangh")
    private val target = ShaderTarget(main, "shade", "fragment", 10)
    private val variant = ShaderVariant()
    private val passed = ShaderResult(ValidationOutcome.VERIFIED, emptyList())
    private val failed = ShaderResult(ValidationOutcome.SOURCE_ERROR, listOf(ShaderDiagnostic(header, 2, 5, "bad value", true)))
    private val history = ValidationHistory()

    @Test
    fun historyReleasesArtifactsAndCompilerTranscripts() {
        repeat(512) { index ->
            val request = history.begin(target.copy(entry = "main$index"), variant)
            val result = passed.copy(
                log = "compiler output $index",
                shaderInterface = PipelineArtifact.Spirv(CompiledInterface(ShaderModule())),
            )
            assertTrue(history.finish(request, result))
        }
        val reports = history.results()
        val chars = reports.sumOf { it.result?.log.orEmpty().length }
        val artifacts = reports.count { it.result?.shaderInterface != null }
        assertEquals(0, chars)
        assertEquals(0, artifacts)
        assertEquals(512, history.coverage(main, variant).passed)
    }

    @Test
    fun diagnosticNotesCountTowardsTheHistoryBudget() {
        val issue = failed.diagnostics.single()
        repeat(64) { index ->
            val request = history.begin(target.copy(entry = "main$index"), variant)
            val note = issue.copy(message = "a".repeat(131072) + index)
            assertTrue(history.finish(request, failed.copy(diagnostics = listOf(issue.copy(notes = listOf(note))))))
        }
        val retained = history.results()
        assertTrue(retained.size in 1..48)
        assertEquals("main63", retained.last().target.entry)
        assertEquals(retained.size, history.coverage(header, variant).failed)
    }

    @Test
    fun automaticChecksCannotStartWithoutOwnership() {
        val manual = history.begin(target, variant)
        assertNull(history.begin(target, variant, main))
        assertTrue(history.finish(manual, passed))
    }

    @Test
    fun boundedQueueProtectsRunningChecksAndAcceptsMoreWorkAfterCompletion() {
        val entries = List(33) { target.copy(entry = "entry$it") }
        val scheduled = entries.mapNotNull { history.begin(it, variant, main) }
        assertEquals(32, scheduled.size)
        assertNull(history.begin(entries.first(), variant, main, skipped = true))
        assertEquals(ValidationCoverage(running = 32, skipped = 1), history.coverage(main, variant))
        assertTrue(history.finish(scheduled.first(), passed))
        val next = checkNotNull(history.begin(entries.last(), variant, main))
        assertTrue(history.finish(next, passed))
        assertEquals(ValidationCoverage(running = 31, passed = 2), history.coverage(main, variant))
    }

    @Test
    fun editsCancelOnlyAffectedJobsAndRejectQueuedAndLateCompletions() {
        val otherFile = LightVirtualFile("other.slang")
        val other = target.copy(file = otherFile)
        history.finish(history.begin(target, variant), passed.copy(inputs = setOf(main, header), completeInputs = true))
        val affected = checkNotNull(history.begin(target, variant, main))
        val unaffected = checkNotNull(history.begin(other, variant, otherFile))
        val first = Job()
        val second = Job()
        assertTrue(history.attach(affected, first))
        assertTrue(history.attach(unaffected, second))
        assertTrue(history.invalidate(header))
        assertTrue(first.isCancelled)
        assertTrue(second.isActive)
        assertFalse(history.finish(affected, passed))
        assertTrue(history.finish(unaffected, passed))
        second.complete()
        val queued = checkNotNull(history.begin(target, variant, main))
        history.invalidate(main)
        assertFalse(history.attach(queued, first))
        val running = checkNotNull(history.begin(other, variant, otherFile))
        val job = Job()
        assertTrue(history.attach(running, job))
        history.clear()
        assertTrue(job.isCancelled)
        assertFalse(history.finish(running, passed))
    }

    @Test
    fun partialChecksAreCountedOnceAndNeverReportedAsVerified() {
        val partial = passed.copy(outcome = ValidationOutcome.COMPILED)
        history.finish(history.begin(target, variant), passed)
        history.finish(history.begin(target.copy(entry = "second"), variant), partial)
        history.finish(history.begin(target.copy(entry = "third"), variant), partial.copy(outcome = ValidationOutcome.FRONTEND))
        val coverage = history.coverage(main, variant)
        assertEquals(3, coverage.total)
        assertEquals(1, coverage.verified)
        assertEquals(1, coverage.frontendOnly)
        assertEquals(1, coverage.compiledOnly)
    }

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
        assertEquals(setOf(sibling, second), history.diagnostics(StageSelection(), variant).map { it.target }.toSet())
        assertTrue(history.invalidate(header))
        assertFalse(history.invalidate(header))
        assertEquals(ValidationCoverage(stale = 2), history.coverage(header, variant))
        assertEquals(ValidationCoverage(passed = 1), history.coverage(main, other))
        history.retain(BuildOptions(), ValidationMode.SAVE)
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
        val backend = ShaderResult(ValidationOutcome.UNAVAILABLE, listOf(ShaderDiagnostic(null, 1, 1, "DXC missing", true)))
        history.finish(history.begin(target, variant), backend)
        assertEquals(ValidationCoverage(unavailable = 1), history.coverage(main, variant))
    }

    @Test
    fun limitsLargeSharedHeaderBatchesAndAccountsForUncertainTargets() {
        val active = List(1200) { target.copy(entry = "entry$it") }
        val unknown = target.copy(entry = "unknown")
        val selection = TargetSelection(active + active.first().copy(offset = 50), listOf(unknown))
        for ((mode, limit) in listOf(ValidationMode.SAVE to 8, ValidationMode.TYPING to 2, ValidationMode.OFF to 0)) {
            val plan = AutomaticChecks(mode)
            plan.add(variant, selection, (active + unknown).associateWith { header })
            assertEquals(active.take(limit), plan.checks.map { it.target })
            assertEquals(1201 - limit, plan.skipped.size)
            assertTrue(plan.skipped.any { it.target == unknown })
            for (check in plan.skipped) history.begin(check.target, check.variant, check.trigger, skipped = true)
            for (check in plan.checks) history.finish(checkNotNull(history.begin(check.target, check.variant, check.trigger)), passed)
            assertEquals(ValidationCoverage(passed = limit, skipped = 1201 - limit), history.coverage(header, variant))
        }
        repeat(100) { history.begin(unknown, variant, LightVirtualFile("input$it.slangh"), skipped = true) }
        assertEquals(2, history.results().single { it.target == unknown }.sources.size)
        assertEquals(1200, history.coverage(header, variant).total)
    }

    @Test
    fun allVariantsShareOneSaveBudgetWithActiveFirstAndIndependentUnknowns() {
        val variants = listOf(ShaderVariant("First"), variant, ShaderVariant("Last"))
        val options = BuildOptions(variants)
        assertEquals(listOf(variant), options.automaticVariants())
        assertEquals(listOf(variant), options.copy(validation = ValidationMode.TYPING).automaticVariants())
        assertTrue(options.copy(validation = ValidationMode.OFF).automaticVariants().isEmpty())

        val all = options.copy(validation = ValidationMode.SAVE_ALL)
        val plan = AutomaticChecks(all.validation)
        val entries = List(5) { target.copy(entry = "entry$it") }
        val selection = TargetSelection(entries, listOf(target))
        val affected = (entries + target).associateWith { header }
        for (recipe in all.automaticVariants()) plan.add(recipe, selection, affected)
        assertEquals(List(5) { variant } + List(3) { variants.first() }, plan.checks.map { it.variant })
        assertEquals(entries + entries.take(3), plan.checks.map { it.target })
        assertEquals(10, plan.skipped.size)
        assertEquals(all.automaticVariants(), plan.skipped.filter { it.target == target }.map { it.variant })
    }

    @Test
    fun skippedHistoryCannotExhaustCompilerBudget() {
        val unknown = List(5000) { target.copy(entry = "unknown$it") }
        val plan = AutomaticChecks(ValidationMode.SAVE_ALL)
        val affected = unknown.associateWith { main }
        plan.add(variant, TargetSelection(emptyList(), unknown), affected)
        assertEquals(4096, plan.skipped.size)
        assertFalse(plan.full)
        plan.add(ShaderVariant("Other"), TargetSelection(unknown, emptyList()), affected)
        assertEquals(8, plan.checks.size)
        assertEquals(4096, plan.skipped.size)
        assertTrue(plan.full)
    }

    @Test
    fun narrowingSaveScopeDropsInactiveAutomaticResultsAndRejectsLateCompletions() {
        val other = ShaderVariant("Other")
        val options = BuildOptions(listOf(variant, other))
        val pending = checkNotNull(history.begin(target, other, header))
        history.finish(checkNotNull(history.begin(target, variant, header)), passed)
        history.finish(history.begin(target.copy(entry = "manual"), other), failed)
        history.retain(options.copy(validation = ValidationMode.SAVE_ALL), ValidationMode.SAVE_ALL)
        assertEquals(3, history.results().size)
        history.retain(options, ValidationMode.SAVE_ALL)
        assertFalse(history.finish(pending, failed))
        assertEquals(ValidationCoverage(passed = 1), history.coverage(null, variant))
        assertEquals(ValidationCoverage(failed = 1), history.coverage(null, other))
        history.retain(options.copy(validation = ValidationMode.OFF), ValidationMode.SAVE)
        assertTrue(history.results().single().explicit)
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
