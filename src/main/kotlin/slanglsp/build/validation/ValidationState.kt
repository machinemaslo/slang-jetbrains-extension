package slanglsp.build.validation

import com.intellij.openapi.vfs.VirtualFile
import slanglsp.build.BuildOptions
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.TargetSelection
import slanglsp.build.ValidationMode

internal enum class ValidationState { PASSED, FAILED, UNAVAILABLE, SKIPPED, STALE, CANCELLED, RUNNING }

internal data class ValidationCoverage(
    val passed: Int = 0,
    val failed: Int = 0,
    val unavailable: Int = 0,
    val skipped: Int = 0,
    val stale: Int = 0,
    val cancelled: Int = 0,
    val running: Int = 0,
) {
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
internal class ValidationRequest(val target: ShaderTarget, val variant: ShaderVariant) {
    val changed = mutableSetOf<VirtualFile>()
}

private const val MAX_HISTORY = 4096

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
    private class Slot(val request: ValidationRequest, var report: ValidationReport)

    private val slots = linkedMapOf<Key, Slot>()
    private val bySource = mutableMapOf<VirtualFile, MutableSet<Key>>()
    private val invalidated = mutableSetOf<VirtualFile>()
    private val running = mutableSetOf<ValidationRequest>()
    private val issues = mutableMapOf<Key, ValidationReport>()

    private fun ShaderTarget.key(variant: ShaderVariant) = Key(file, entry, stage, variant.name)

    fun tracks(file: VirtualFile) = file in bySource

    fun diagnostics() = issues.values.toList()

    private fun remove(key: Key) {
        val slot = slots.remove(key) ?: return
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
        remove(key)
        slots[key] = Slot(request, report)
        for (file in report.sources) {
            bySource.getOrPut(file) { linkedSetOf() }.add(key)
            invalidated.remove(file)
        }
        if (report.state == ValidationState.RUNNING) running.add(request)
        if (!report.result?.diagnostics.isNullOrEmpty() || report.result?.shaderInterface != null) issues[key] = report
        if (slots.size > MAX_HISTORY) {
            slots.entries.firstOrNull { it.value.report.state != ValidationState.RUNNING }?.let { remove(it.key) }
        }
    }

    fun results(file: VirtualFile? = null) = if (file == null) slots.values.map { it.report }
    else bySource[file].orEmpty().map { slots.getValue(it).report }

    fun coverage(file: VirtualFile?, variant: ShaderVariant): ValidationCoverage {
        val counts = results(file).filter { it.variant == variant }.groupingBy { it.state }.eachCount()
        return ValidationCoverage(
            counts[ValidationState.PASSED] ?: 0, counts[ValidationState.FAILED] ?: 0,
            counts[ValidationState.UNAVAILABLE] ?: 0, counts[ValidationState.SKIPPED] ?: 0,
            counts[ValidationState.STALE] ?: 0, counts[ValidationState.CANCELLED] ?: 0,
            counts[ValidationState.RUNNING] ?: 0,
        )
    }

    fun begin(
        target: ShaderTarget,
        variant: ShaderVariant,
        trigger: VirtualFile? = null,
        skipped: Boolean = false,
    ): ValidationRequest {
        val request = ValidationRequest(target, variant.snapshot())
        val key = target.key(variant)
        val previous = slots[key]?.report
        val explicit = trigger == null
        if (!explicit && previous?.explicit == true && previous.state == ValidationState.RUNNING) return request
        if (!explicit && skipped && previous?.state == ValidationState.FAILED && previous.variant == variant) return request
        val state = if (skipped) ValidationState.SKIPPED else ValidationState.RUNNING
        val sources = if (trigger == null || !trigger.isValid || trigger == target.file) setOf(target.file)
        else setOf(target.file, trigger)
        store(key, request, ValidationReport(target, request.variant, state, null, sources, explicit))
        return request
    }

    fun finish(request: ValidationRequest, result: ShaderResult?, cancelled: Boolean = false): Boolean {
        val key = request.target.key(request.variant)
        val slot = slots[key] ?: return false
        if (slot.request !== request || slot.report.state != ValidationState.RUNNING) return false
        val sources = buildSet {
            add(request.target.file)
            if (result?.completeInputs != true) addAll(slot.report.sources)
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
            result.diagnostics.any { it.error && it.file != null } -> ValidationState.FAILED
            !result.success || result.diagnostics.any { it.error } -> ValidationState.UNAVAILABLE
            else -> ValidationState.PASSED
        }
        request.changed.clear()
        val report = slot.report.copy(
            state = state, sources = sources,
            result = result?.takeUnless { state == ValidationState.STALE || state == ValidationState.CANCELLED },
        )
        store(key, request, report)
        return true
    }

    fun invalidate(file: VirtualFile): Boolean {
        var updated = false
        // Depfiles may identify additional inputs only after the process exits.
        for (request in running) request.changed.add(file)
        val keys = bySource[file] ?: return false
        if (!invalidated.add(file) && file.isValid) return false
        for (key in keys.toList()) {
            val slot = slots.getValue(key)
            val report = slot.report
            if (!key.file.isValid) {
                remove(key)
                updated = true
            } else if (report.state != ValidationState.STALE) {
                running.remove(slot.request)
                issues.remove(key)
                slot.report = report.copy(state = ValidationState.STALE, result = null)
                updated = true
            }
        }
        return updated
    }

    fun retain(options: BuildOptions, previous: ValidationMode) {
        val configured = options.variants.toSet()
        val automatic = when {
            options.validation == ValidationMode.OFF -> emptySet()
            previous == ValidationMode.SAVE_ALL -> options.automaticVariants().toSet()
            else -> configured
        }
        slots.filterValues {
            val report = it.report
            !report.target.file.isValid || report.variant !in (if (report.explicit) configured else automatic)
        }.keys.forEach(::remove)
    }

    fun clear() {
        slots.clear()
        bySource.clear()
        invalidated.clear()
        running.clear()
        issues.clear()
    }
}
