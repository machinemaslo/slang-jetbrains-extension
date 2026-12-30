package slanglsp.gpu.validation.buffers

import com.intellij.codeInspection.ProblemsHolder
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.validation.PipelineInspection
import slanglsp.gpu.validation.currentText
import slanglsp.gpu.validation.reportAt

internal class BufferCompatibilityInspection : PipelineInspection() {
    override fun getShortName() = "SlangBufferCompatibility"
    override fun getStaticDescription() = message("gpu.bufferPair.description")
    override fun inspect(holder: ProblemsHolder, snapshot: RuntimeSnapshot) = inspectBufferPairs(snapshot, holder)
}

internal fun inspectBufferPairs(snapshot: RuntimeSnapshot, holder: ProblemsHolder) {
    val file = holder.file
    val path = file.virtualFile?.path ?: return
    val reported = hashSetOf<Int>()
    snapshot.bufferPairs(path, file.currentText()) { pair ->
        val fact = pair.consumer.fact
        if (reported.add(fact.offset)) holder.reportAt(fact.offset, fact.name, pair.problem())
    }
}

internal fun BufferPair.problem() = message(
    "gpu.bufferPair.problem", capture.substringAfterLast('/').substringAfterLast('\\'), read.access.resource,
    range.offset.toString(), (range.offset + range.size - 1).toString(),
    producer.fact.entry, producer.fact.name, write.event.toString(), consumer.fact.entry, consumer.fact.name,
    read.event.toString(), difference.description(),
)
