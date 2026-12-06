package slanglsp.analysis

import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.CapturingProcessRunner
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.util.Key

/** Drain stdout without retaining it; the normal capture still records stderr and exit status. */
internal fun OSProcessHandler.captureWithStreamingStdout(consume: (String) -> Unit = {}): CapturingProcessRunner =
    CapturingProcessRunner(this) { output ->
        object : CapturingProcessAdapter(output) {
            override fun addToOutput(text: String, outputType: Key<*>) {
                if (ProcessOutputType.isStdout(outputType)) {
                    consume(text)
                } else {
                    super.addToOutput(text, outputType)
                }
            }
        }
    }
