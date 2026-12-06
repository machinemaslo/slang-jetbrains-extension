package slanglsp.analysis

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.TestApplicationManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Isolated

@Isolated
internal class AnalysisDeadlineTest {
    @Test
    @Timeout(15)
    fun releasesTheReadActionForAWaitingWriteWithoutCancelingTheSharedRequest() {
        TestApplicationManager.getInstance()
        val application = ApplicationManager.getApplication()
        val request = CompletableFuture<String?>()
        val write = CompletableFuture<Unit>()

        runReadActionBlocking {
            application.invokeLater({
                runWriteAction {
                    write.complete(Unit)
                }
            }, ModalityState.any())

            AnalysisDeadline.open(3.seconds).use {
                assertThrows(ProcessCanceledException::class.java) {
                    AnalysisDeadline.await(request)
                }
            }
            assertFalse(request.isDone)
            assertFalse(write.isDone)
        }

        write.get(5, TimeUnit.SECONDS)
    }
}
