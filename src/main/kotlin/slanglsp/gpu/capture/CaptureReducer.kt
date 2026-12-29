package slanglsp.gpu.capture

/** Each run has its own sequence. Candidate IDs distinguish imports within one request. */
internal enum class CaptureReason { SIGNAL, BUILD, SOURCE, MANUAL }

internal sealed interface CaptureEvent {
    data class Change(val reason: CaptureReason) : CaptureEvent
    data class Submitted(val request: Long) : CaptureEvent
    data class Timeout(val request: Long, val attempt: Int) : CaptureEvent
    data class Delivered(val request: Long) : CaptureEvent
    data class Frame(val request: Long, val candidate: Long) : CaptureEvent
    data class Result(val request: Long, val candidate: Long, val accepted: Boolean) : CaptureEvent
    data object Cancel : CaptureEvent
    data object Stop : CaptureEvent
}

internal enum class CaptureEffect { NONE, WAIT, TRIGGER, IMPORT, ACCEPT, RETRY, FAILED }

internal data class CaptureState(
    val request: Long = 0,
    val reason: CaptureReason? = null,
    val attempts: Int = 0,
    val probes: Int = 0,
    val importing: Long? = null,
    val stopped: Boolean = false,
    val exhausted: Boolean = false,
    val waiting: Boolean = false,
)

internal data class Transition(val state: CaptureState, val effect: CaptureEffect = CaptureEffect.NONE)

/** No clock, filesystem or IDE access. The owner executes effects and returns tagged completions. */
internal fun CaptureState.reduce(event: CaptureEvent): Transition {
    if (stopped || exhausted && event !is CaptureEvent.Change &&
        event != CaptureEvent.Cancel && event != CaptureEvent.Stop
    ) return Transition(this)
    fun next(reason: CaptureReason? = null) = CaptureState(request + 1, reason, probes = probes)
    fun retry(): Transition {
        val idle = copy(importing = null)
        if (reason == null) return Transition(idle)
        if (attempts >= 3 || reason == CaptureReason.MANUAL || reason == CaptureReason.SOURCE && probes >= 2) {
            return Transition(idle.copy(exhausted = true), CaptureEffect.FAILED)
        }
        return Transition(idle.copy(waiting = true), CaptureEffect.RETRY)
    }
    return when (event) {
        CaptureEvent.Stop -> Transition(next().copy(stopped = true))
        CaptureEvent.Cancel -> Transition(next())
        is CaptureEvent.Change -> {
            if (reason == CaptureReason.SIGNAL && !exhausted &&
                event.reason != CaptureReason.SIGNAL && event.reason != CaptureReason.MANUAL
            ) return Transition(this)
            val pending = next(event.reason)
            if (event.reason == CaptureReason.SOURCE && probes >= 2) Transition(pending.copy(exhausted = true))
            else Transition(pending.copy(waiting = true), CaptureEffect.WAIT)
        }
        is CaptureEvent.Submitted -> {
            if (event.request != request || importing != null || !waiting || exhausted) return Transition(this)
            Transition(copy(waiting = false, attempts = attempts + 1, probes = probes + if (reason == CaptureReason.SOURCE) 1 else 0),
                CaptureEffect.TRIGGER)
        }
        is CaptureEvent.Delivered -> if (event.request == request && importing == null) Transition(next()) else Transition(this)
        is CaptureEvent.Timeout -> {
            if (event.request != request || event.attempt != attempts || importing != null || waiting) Transition(this)
            else retry()
        }
        is CaptureEvent.Frame -> {
            if (event.request != request || importing != null || reason != null && attempts == 0) Transition(this)
            else Transition(copy(importing = event.candidate, waiting = false), CaptureEffect.IMPORT)
        }
        is CaptureEvent.Result -> {
            if (event.request != request || event.candidate != importing) Transition(this)
            else if (event.accepted) Transition(CaptureState(request + 1), CaptureEffect.ACCEPT)
            else retry()
        }
    }
}
