import org.gradle.api.GradleException
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundFailuresTest {
    @Test
    fun reportsUncaughtThreadsAndUnhandledCoroutinesWithContext() {
        val failures = BackgroundFailures()
        failures.record("editor", "previous line\r\nException in thread \"AWT-EventQueue-0\" java.lang.RuntimeException: dialog")
        failures.record("index", "  ERROR: Unhandled exception in [CoroutineName(ResourceLinks)]\n")
        val error = assertThrows(GradleException::class.java) { failures.verify() }
        val message = error.message.orEmpty()
        assertTrue(message.contains("editor: Exception in thread \"AWT-EventQueue-0\""))
        assertTrue(message.contains("index: ERROR: Unhandled exception"))
    }

    @Test
    fun allowsWarningsAndHandledStackTraces() {
        val failures = BackgroundFailures()
        failures.record("formatting", "WARN - Cannot read Slang .clang-format settings\nwhile parsing a flow node")
        failures.record("recovery", "com.intellij.execution.ExecutionException: slangd was not found\n\tat example")
        failures.verify()
    }
}
