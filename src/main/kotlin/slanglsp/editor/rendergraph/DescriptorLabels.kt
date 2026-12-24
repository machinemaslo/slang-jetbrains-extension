package slanglsp.editor.rendergraph

import slanglsp.SlangBundle.message
import slanglsp.gpu.model.Confidence
import slanglsp.renderdoc.DescriptorSlot

internal fun DescriptorSlot.stateLabel() = when (status) {
    "accessed" -> message("graph.accessed")
    "setBound" -> message("graph.setBound")
    "tableBound" -> message("graph.tableBound")
    "boundDescriptor" -> message("graph.descriptorBound")
    "declared" -> message("graph.declared")
    "unbound" -> message("graph.unbound")
    else -> message("graph.unknownBinding")
}

internal fun DescriptorSlot.typeLabel() = when {
    sampler.isNotBlank() -> "$kind · $sampler"
    kind.startsWith("INLINE_UNIFORM_BLOCK") -> "${message("graph.inlineUniform")} · $count B"
    address.isNotEmpty() -> kind + when {
        count < 0 -> "[∞]"
        count > 1 -> "[$count]"
        else -> ""
    }
    else -> kind.lowercase().replace('_', ' ') + if (count > 1) "[$count]" else ""
}

internal fun confidenceLabel(level: Confidence?) = when (level) {
    Confidence.VERIFIED -> message("gpu.captured")
    Confidence.PROBABLE -> message("gpu.probable")
    else -> message("graph.recorded")
}
