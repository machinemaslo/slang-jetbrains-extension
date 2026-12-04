package slanglsp.server.nativeclient

import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspIntegrationProvider.LspClientStarter
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.server.BuiltinFiles
import slanglsp.server.ServerSettings

internal class SlangLspProviderTest {
    @Test
    fun stopCallbackDoesNotCreateAMissingBuiltinFilesService() {
        val fixture = NativeServerSupport.isolatedFixture("SlangLspShutdown")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            lateinit var capturedDescriptor: LspClientDescriptor
            runInEdtAndWait {
                val file = fixture.addFileToProject("shutdown.slang", "float value;\n")
                SlangLspProvider().fileOpened(project, file.virtualFile, object : LspClientStarter {
                    override fun ensureClientStarted(descriptor: LspClientDescriptor) {
                        capturedDescriptor = descriptor
                    }
                })
            }

            val generation = ServerSettings.analysisGeneration(project)
            assertNull(project.getServiceIfCreated(BuiltinFiles::class.java))

            checkNotNull(capturedDescriptor.lspServerListener).serverStopped(shutdownNormally = true)

            assertNull(project.getServiceIfCreated(BuiltinFiles::class.java))
            assertEquals(generation + 1, ServerSettings.analysisGeneration(project))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
