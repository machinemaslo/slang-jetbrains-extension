package slanglsp.analysis

import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

internal class SharedAnalysisTest {
    @Test
    fun cancelingAnOlderProducerDoesNotDiscardTheCurrentRevision() {
        val work = SharedAnalysis<Int, String>(keepCompleted = true, singleRevision = true)

        Assertions.assertThrows(ProcessCanceledException::class.java) {
            work.compute(1) {
                work.compute(2) { "current" }
                throw ProcessCanceledException()
            }
        }

        Assertions.assertEquals("current", work.compute(2) { error("The current result should be reused") })
        Assertions.assertEquals("retry", work.compute(1) { "retry" })
    }
}
