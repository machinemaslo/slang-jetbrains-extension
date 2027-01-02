package slanglsp.build.validation

import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Job
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.ValidationMode
import slanglsp.build.ValidationOutcome
import slanglsp.build.estimatedBytes
import slanglsp.gpu.validation.StageSelection

internal enum class ValidationState { PASSED, FAILED, UNAVAILABLE, SKIPPED, STALE, CANCELLED, RUNNING }

internal data class ValidationCoverage(
    val passed: Int = 0,
    val failed: Int = 0,
    val unavailable: Int = 0,
    val skipped: Int = 0,
    val stale: Int = 0,
    val cancelled: Int = 0,
    val running: Int = 0,
    val frontendOnly: Int = 0,
    val compiledOnly: Int = 0,
) {
    val verified: Int get() = passed - frontendOnly - compiledOnly
    val total: Int get() = passed + failed + unavailable + skipped + stale + cancelled + running
}

internal data class ValidationReport(
    val target: ShaderTarget,
    val variant: ShaderVariant,
    val state: ValidationState,
    val result: ShaderResult?,
    val sources: Set<VirtualFile>,
    val explicit: Boolean,
)

/** Offsets are navigation hints. Moving the declaration does not create a new compiler target. */
internal class ValidationRequest(val target: ShaderTarget, val variant: ShaderVariant, val trigger: VirtualFile?) {
    val changed = mutableSetOf<VirtualFile>()
    var automaticJob: Job? = null
}

private const val MAX_HISTORY = 4096
private const val HISTORY_BUDGET = 12L * 1024 * 1024
private const val MAX_AUTOMATIC_REQUESTS = 32

/** One budget across variants, in priority order. Bound pending skip records by history capacity. */
internal class AutomaticChecks(mode: ValidationMode) {
    class Check(val target: ShaderTarget, val variant: ShaderVariant, val trigger: VirtualFile)

    private val limit = when (mode) {
        ValidationMode.OFF -> 0
        ValidationMode.TYPING -> 2
        ValidationMode.SAVE, ValidationMode.SAVE_ALL -> 8
    }
    val checks = mutableListOf<Check>()
    val skipped = mutableListOf<Check>()
    val full: Boolean get() = checks.size == limit && skipped.size == MAX_HISTORY

    fun add(variant: ShaderVariant, selection: TargetSelection, affected: Map<ShaderTarget, VirtualFile>) {
        fun record(target: ShaderTarget) = Check(target, variant, affected.getValue(target))

        val count = minOf(limit - checks.size, selection.builds.size)
        selection.builds.take(count).mapTo(checks, ::record)
        (selection.builds.asSequence().drop(count) + selection.unresolved.asSequence())
            .take(MAX_HISTORY - skipped.size).mapTo(skipped, ::record)
    }
}

/** Owned by ShaderValidation's pending-set lock. Only the latest request for a key can commit. */
internal class ValidationHistory {
    private data class Key(val file: VirtualFile, val entry: String, val stage: String, val variant: String)
    private class Slot(val request: ValidationRequest, var report: ValidationReport, var previous: ValidationReport?) {
        val completed get() = previous ?: report
        val bytes = 1024L + report.sources.size * 160L +
            (report.result ?: previous?.result)?.diagnostics.orEmpty().sumOf { it.estimatedBytes() }
    }

    private val slots = linkedMapOf<Key, Slot>()
    private val bySource = mutableMapOf<VirtualFile, MutableSet<Key>>()
    private val invalidated = mutableSetOf<VirtualFile>()
    private val running = mutableSetOf<ValidationRequest>()
    private val issues = mutableMapOf<Key, ValidationReport>()
    private var retained = 0L

    private fun ShaderTarget.key(variant: ShaderVariant) = Key(file, entry, stage, variant.name)

    fun tracks(file: VirtualFile) = file in bySource

    fun diagnostics(selection: StageSelection, active: ShaderVariant): List<ValidationReport> = buildList {
        addAll(issues.values)
        val vertex = selection.vertex ?: return@buildList
        val fragment = selection.fragment ?: return@buildList
        for (target in listOf(vertex, fragment)) {
            val key = target.key(active)
            val report = slots[key]?.completed ?: continue
            if (key !in issues && report.result != null && report.result.evidenceId != 0L) add(report)
        }
    }

    private fun remove(key: Key) {
        val slot = slots.remove(key) ?: return
        retained -= slot.bytes
        slot.request.automaticJob?.cancel()
        running.remove(slot.request)
        issues.remove(key)
        for (file in slot.report.sources) {
            val keys = bySource.getValue(file)
            keys.remove(key)
            if (keys.isEmpty()) {
                bySource.remove(file)
                invalidated.remove(file)
            }
        }
    }

    private fun store(key: Key, request: ValidationRequest, report: ValidationReport) {
        val previous = if (report.state == ValidationState.RUNNING) {
            slots[key]?.completed?.takeIf {
                it.variant == request.variant && it.state == ValidationState.PASSED && it.result != null && it.result.evidenceId != 0L
            }
        } else null
        remove(key)
        val slot = Slot(request, report, previous)
        slots[key] = slot
        retained += slot.bytes
        for (file in report.sources) {
            bySource.getOrPut(file) { linkedSetOf() }.add(key)
            invalidated.remove(file)
        }
        if (report.state == ValidationState.RUNNING) running.add(request)
        if (!report.result?.diagnostics.isNullOrEmpty()) issues[key] = report
        while (slots.size > MAX_HISTORY || retained > HISTORY_BUDGET) {
            val victim = slots.entries.firstOrNull { it.value.report.state != ValidationState.RUNNING } ?: break
            remove(victim.key)
        }
    }

    fun results(file: VirtualFile? = null) = if (file == null) slots.values.map { it.report }
    else bySource[file].orEmpty().map { slots.getValue(it).report }

    /** A redundant request still counts as running, but its previous artifact may remain current. */
    fun evidenceReports(file: VirtualFile) = bySource[file].orEmpty().map { slots.getValue(it).completed }

    fun coverage(file: VirtualFile?, variant: ShaderVariant): ValidationCoverage {
        val reports = results(file).filter { it.variant == variant }
        val counts = reports.groupingBy { it.state }.eachCount()
        return ValidationCoverage(
            counts[ValidationState.PASSED] ?: 0, counts[ValidationState.FAILED] ?: 0,
            counts[ValidationState.UNAVAILABLE] ?: 0, counts[ValidationState.SKIPPED] ?: 0,
            counts[ValidationState.STALE] ?: 0, counts[ValidationState.CANCELLED] ?: 0,
            counts[ValidationState.RUNNING] ?: 0,
            frontendOnly = reports.count { it.result?.outcome == ValidationOutcome.FRONTEND },
            compiledOnly = reports.count { it.result?.outcome == ValidationOutcome.COMPILED },
        )
    }

    fun begin(target: ShaderTarget, variant: ShaderVariant): ValidationRequest =
        checkNotNull(begin(target, variant, null))

    fun begin(
        target: ShaderTarget,
        variant: ShaderVariant,
        trigger: VirtualFile?,
        skipped: Boolean = false,
    ): ValidationRequest? {
        val key = target.key(variant)
        val previous = slots[key]?.report
        val explicit = trigger == null
        if (!explicit && previous?.state == ValidationState.RUNNING &&
            (previous.explicit || skipped || previous.variant == variant && trigger in previous.sources)
        ) return null
        if (!explicit && skipped && previous?.state == ValidationState.FAILED && previous.variant == variant) return null
        val request = ValidationRequest(target, variant.snapshot(), trigger)
        val skip = skipped || !explicit && running.count { it.trigger != null } >= MAX_AUTOMATIC_REQUESTS
        val state = if (skip) ValidationState.SKIPPED else ValidationState.RUNNING
        val sources = buildSet {
            add(target.file)
            if (trigger?.isValid == true) add(trigger)
            // Keep watching known inputs until a new depfile replaces them.
            if (!skip && previous?.variant == variant) previous.sources.filterTo(this) { it.isValid }
        }
        store(key, request, ValidationReport(target, request.variant, state, null, sources, explicit))
        return request.takeUnless { skip }
    }

    fun attach(request: ValidationRequest, job: Job): Boolean {
        if (request !in running) return false
        request.automaticJob = job
        return true
    }

    fun finish(request: ValidationRequest, result: ShaderResult?, cancelled: Boolean = false): Boolean {
        val key = request.target.key(request.variant)
        val slot = slots[key] ?: return false
        if (slot.request !== request || slot.report.state != ValidationState.RUNNING) return false
        val sources = buildSet {
            add(request.target.file)
            if (result?.completeInputs != true) request.trigger?.takeIf { it.isValid }?.let(::add)
            if (result != null) {
                addAll(result.inputs)
                for (issue in result.diagnostics) {
                    issue.file?.let(::add)
                    issue.notes.mapNotNullTo(this) { it.file }
                }
            }
        }
        val state = when {
            cancelled -> ValidationState.CANCELLED
            sources.any { !it.isValid || it in request.changed } -> ValidationState.STALE
            result == null || result.unavailable -> ValidationState.UNAVAILABLE
            !result.success -> ValidationState.FAILED
            else -> ValidationState.PASSED
        }
        request.changed.clear()
        request.automaticJob = null
        val previous = slot.previous
        val report = if (cancelled && previous != null) previous else slot.report.copy(
            state = state, sources = sources,
            result = result?.takeUnless { state == ValidationState.STALE || state == ValidationState.CANCELLED }?.copy(
                output = null, log = "", shaderInterface = null, downstream = null, checkSummary = "", outputDigest = null,
                lookupMisses = emptySet(),
            ),
        )
        store(key, request, report)
        return true
    }

    /** Depfiles may identify additional inputs only after the process exits. */
    fun noteChange(file: VirtualFile) {
        for (request in running) request.changed.add(file)
    }

    fun invalidate(file: VirtualFile): Boolean {
        var updated = false
        noteChange(file)
        val keys = bySource[file] ?: return false
        if (!invalidated.add(file) && file.isValid) return false
        for (key in keys.toList()) {
            val slot = slots.getValue(key)
            val report = slot.report
            if (!key.file.isValid) {
                remove(key)
                updated = true
            } else if (report.state != ValidationState.STALE) {
                slot.request.automaticJob?.cancel()
                slot.request.automaticJob = null
                slot.request.changed.clear()
                running.remove(slot.request)
                issues.remove(key)
                slot.previous = null
                slot.report = report.copy(state = ValidationState.STALE, result = null)
                updated = true
            }
        }
        return updated
    }

    fun retain(options: BuildOptions, previous: ValidationMode) {
        val configured = options.variants.toSet()
        val scheduled = options.automaticVariants().toSet()
        val automatic = when {
            options.validation == ValidationMode.OFF -> emptySet()
            previous == ValidationMode.SAVE_ALL -> scheduled
            else -> configured
        }
        slots.filterValues {
            val report = it.report
            !report.target.file.isValid || report.variant !in (if (report.explicit) configured else automatic) ||
                !report.explicit && report.state == ValidationState.RUNNING && report.variant !in scheduled
        }.keys.forEach(::remove)
    }

    fun clear() {
        for (request in running) request.automaticJob?.cancel()
        slots.clear()
        retained = 0
        bySource.clear()
        invalidated.clear()
        running.clear()
        issues.clear()
    }
}
