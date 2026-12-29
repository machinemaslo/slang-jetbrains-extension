package slanglsp.gpu.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.random.Random

@Tag("fast")
@Tag("gpu")
@Tag("gpuStressTest")
internal class CaptureReducerTest {
    private var state = CaptureState()

    private fun send(event: CaptureEvent, effect: CaptureEffect = CaptureEffect.NONE) {
        val transition = state.reduce(event)
        assertEquals(effect, transition.effect, "$event applied to $state")
        state = transition.state
    }

    @Test
    fun exhaustedSignalsRejectLateWorkAndReleaseSourceSaves() {
        send(CaptureEvent.Change(CaptureReason.SIGNAL), CaptureEffect.WAIT)
        repeat(3) {
            send(CaptureEvent.Submitted(1), CaptureEffect.TRIGGER)
            send(CaptureEvent.Timeout(1, it + 1), if (it == 2) CaptureEffect.FAILED else CaptureEffect.RETRY)
        }
        val terminal = state
        send(CaptureEvent.Frame(1, 1))
        send(CaptureEvent.Result(1, 1, true))
        send(CaptureEvent.Delivered(1))
        assertEquals(terminal, state)
        send(CaptureEvent.Change(CaptureReason.SOURCE), CaptureEffect.WAIT)
        send(CaptureEvent.Submitted(2), CaptureEffect.TRIGGER)
    }

    @Test
    fun lateCompletionsCannotReplaceNewBuild() {
        val random = Random(571)
        repeat(1000) {
            send(CaptureEvent.Change(CaptureReason.BUILD), CaptureEffect.WAIT)
            val old = state.request
            send(CaptureEvent.Submitted(old), CaptureEffect.TRIGGER)
            send(CaptureEvent.Frame(old, 1), CaptureEffect.IMPORT)
            send(CaptureEvent.Change(CaptureReason.BUILD), CaptureEffect.WAIT)
            val current = state.request
            val obsolete = mutableListOf(
                CaptureEvent.Result(old, 1, true), CaptureEvent.Timeout(old, 1),
                CaptureEvent.Delivered(old), CaptureEvent.Frame(old, 2), CaptureEvent.Submitted(old),
                CaptureEvent.Result(old, 1, false),
            ).apply { shuffle(random) }
            fun interleave() {
                val before = state
                repeat(random.nextInt(obsolete.size + 1)) { send(obsolete.removeLast()) }
                assertEquals(before, state)
            }
            interleave()
            send(CaptureEvent.Submitted(current), CaptureEffect.TRIGGER)
            interleave()
            send(CaptureEvent.Frame(current, 3), CaptureEffect.IMPORT)
            interleave()
            send(CaptureEvent.Timeout(current, 1))
            send(CaptureEvent.Result(current, 2, true))
            send(CaptureEvent.Result(current, 3, true), CaptureEffect.ACCEPT)
            for (event in obsolete) send(event)
            send(CaptureEvent.Result(old, 1, true))
        }
    }

    @Test
    fun preTriggerFramesAndDuplicateTimeoutsCannotSpendRetryBudget() {
        send(CaptureEvent.Change(CaptureReason.BUILD), CaptureEffect.WAIT)
        send(CaptureEvent.Frame(1, 1))
        repeat(3) { attempt ->
            send(CaptureEvent.Submitted(1), CaptureEffect.TRIGGER)
            send(CaptureEvent.Submitted(1))
            val timeout = CaptureEvent.Timeout(1, attempt + 1)
            send(timeout, if (attempt == 2) CaptureEffect.FAILED else CaptureEffect.RETRY)
            send(timeout)
        }
        send(CaptureEvent.Submitted(1))
        assertEquals(3, state.attempts)
        send(CaptureEvent.Change(CaptureReason.BUILD), CaptureEffect.WAIT)
        send(CaptureEvent.Frame(1, 2))
        send(CaptureEvent.Submitted(2), CaptureEffect.TRIGGER)
    }

    @Test
    fun explicitSignalSurvivesBuildAndSaveUntilSuperseded() {
        send(CaptureEvent.Change(CaptureReason.SIGNAL), CaptureEffect.WAIT)
        send(CaptureEvent.Submitted(1), CaptureEffect.TRIGGER)
        send(CaptureEvent.Change(CaptureReason.BUILD))
        send(CaptureEvent.Change(CaptureReason.SOURCE))
        send(CaptureEvent.Frame(1, 1), CaptureEffect.IMPORT)
        send(CaptureEvent.Result(1, 1, false), CaptureEffect.RETRY)
        send(CaptureEvent.Change(CaptureReason.SIGNAL), CaptureEffect.WAIT)
        send(CaptureEvent.Submitted(1))
        send(CaptureEvent.Submitted(2), CaptureEffect.TRIGGER)
        send(CaptureEvent.Frame(2, 2), CaptureEffect.IMPORT)
        send(CaptureEvent.Result(2, 2, true), CaptureEffect.ACCEPT)
    }

    @Test
    fun sourceRetriesShareOneBudgetAndStopIsTerminal() {
        send(CaptureEvent.Change(CaptureReason.SOURCE), CaptureEffect.WAIT)
        send(CaptureEvent.Submitted(1), CaptureEffect.TRIGGER)
        send(CaptureEvent.Timeout(1, 1), CaptureEffect.RETRY)
        send(CaptureEvent.Submitted(1), CaptureEffect.TRIGGER)
        send(CaptureEvent.Timeout(1, 2), CaptureEffect.FAILED)
        send(CaptureEvent.Change(CaptureReason.SOURCE))
        send(CaptureEvent.Submitted(2))
        send(CaptureEvent.Change(CaptureReason.MANUAL), CaptureEffect.WAIT)
        send(CaptureEvent.Submitted(3), CaptureEffect.TRIGGER)
        send(CaptureEvent.Frame(3, 5), CaptureEffect.IMPORT)
        send(CaptureEvent.Stop)
        send(CaptureEvent.Result(3, 5, true))
        send(CaptureEvent.Change(CaptureReason.BUILD))
    }
}
