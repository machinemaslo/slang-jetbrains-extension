import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestOutputListener

/** Uncaught worker failures can reach stderr after the corresponding JUnit test passed. */
class BackgroundFailures : TestOutputListener {
    private val failures = linkedSetOf<String>()

    override fun onOutput(testDescriptor: TestDescriptor, outputEvent: TestOutputEvent) {
        if (outputEvent.destination == TestOutputEvent.Destination.StdErr) {
            record(testDescriptor.toString(), outputEvent.message)
        }
    }

    @Synchronized
    internal fun record(context: String, message: String) {
        for (line in message.lineSequence()) {
            val text = line.trimStart()
            if (text.startsWith("Exception in thread \"") ||
                text.startsWith("ERROR: Unhandled exception in ") ||
                text.startsWith("ERROR: Uncaught exception in ")
            ) {
                failures.add("$context: ${text.take(400)}")
            }
        }
    }

    @Synchronized
    fun verify() {
        if (failures.isNotEmpty()) {
            throw GradleException("Uncaught background exceptions in test output:\n${failures.joinToString("\n")}")
        }
    }
}
