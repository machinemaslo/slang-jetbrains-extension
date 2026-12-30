package slanglsp.server.nativeclient

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspIntegrationProvider.LspClientStarter
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.server.BuiltinFiles
import slanglsp.server.ServerSettings

internal class SlangLspProviderTest {
    @Test
    fun refreshesIterateUnderBackgroundReadAccessAndPropagateTheReply() {
        val fixture = NativeServerSupport.isolatedFixture("SlangRefresh")
        runInEdtAndWait { fixture.setUp() }
        try {
            val descriptor = captureDescriptor(fixture)
            val application = ApplicationManager.getApplication()
            val hints = CompletableFuture<Void?>()
            val tokens = CompletableFuture<Void?>()
            val started = CountDownLatch(2)
            val handler = LspServerNotificationsHandler::class.java
            val downstream = Proxy.newProxyInstance(handler.classLoader, arrayOf(handler)) { _, method, _ ->
                started.countDown()
                assertTrue(application.isReadAccessAllowed)
                assertFalse(application.isDispatchThread)
                when (method.name) {
                    "refreshInlayHints" -> hints
                    "refreshSemanticTokens" -> tokens
                    else -> error("Unexpected notification: $method")
                }
            } as LspServerNotificationsHandler
            val client = descriptor.createLsp4jClient(downstream)
            lateinit var inlayReply: CompletableFuture<Void>
            runInEdtAndWait {
                WriteAction.run<RuntimeException> {
                    inlayReply = client.refreshInlayHints()
                    assertEquals(2L, started.count, "Refresh must wait for the editor write to finish")
                }
            }
            val tokenReply = client.refreshSemanticTokens()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertFalse(inlayReply.isDone)
            assertFalse(tokenReply.isDone)

            hints.complete(null)
            assertNull(inlayReply.get(10, TimeUnit.SECONDS))
            val failure = IllegalStateException("Refresh failed")
            tokens.completeExceptionally(failure)
            val error = assertThrows(ExecutionException::class.java) { tokenReply.get(10, TimeUnit.SECONDS) }
            assertSame(failure, error.cause)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun stopCallbackDoesNotCreateAMissingBuiltinFilesService() {
        val fixture = NativeServerSupport.isolatedFixture("SlangLspShutdown")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val capturedDescriptor = captureDescriptor(fixture)

            val generation = ServerSettings.analysisGeneration(project)
            assertNull(project.getServiceIfCreated(BuiltinFiles::class.java))

            checkNotNull(capturedDescriptor.lspServerListener).serverStopped(shutdownNormally = true)

            assertNull(project.getServiceIfCreated(BuiltinFiles::class.java))
            assertEquals(generation + 1, ServerSettings.analysisGeneration(project))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun captureDescriptor(fixture: CodeInsightTestFixture): LspClientDescriptor {
        lateinit var captured: LspClientDescriptor
        runInEdtAndWait {
            val file = fixture.addFileToProject("shader.slang", "float value;\n")
            SlangLspProvider().fileOpened(fixture.project, file.virtualFile, object : LspClientStarter {
                override fun ensureClientStarted(descriptor: LspClientDescriptor) {
                    captured = descriptor
                }
            })
        }
        return captured
    }
}
