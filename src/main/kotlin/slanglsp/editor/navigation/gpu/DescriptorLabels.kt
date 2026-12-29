package slanglsp.editor.navigation.gpu

import slanglsp.SlangBundle.message
import slanglsp.renderdoc.DescriptorSlot
import slanglsp.renderdoc.ResourceAccess

internal fun DescriptorSlot.stateLabel() = when (status) {
    "accessed" -> message("vision.accessed")
    "setBound" -> message("vision.setBound")
    "tableBound" -> message("vision.tableBound")
    "boundDescriptor" -> message("vision.descriptorBound")
    "declared" -> message("vision.declared")
    "unbound" -> message("vision.unbound")
    else -> message("vision.unknownBinding")
}

internal fun DescriptorSlot.typeLabel() = when {
    sampler.isNotBlank() -> "$kind · $sampler"
    kind.startsWith("INLINE_UNIFORM_BLOCK") -> "${message("vision.inlineUniform")} · $count B"
    address.isNotEmpty() -> kind + when {
        count < 0 -> "[∞]"
        count > 1 -> "[$count]"
        else -> ""
    }
    else -> kind.lowercase().replace('_', ' ') + if (count > 1) "[$count]" else ""
}

private val stageSuffix = Regex(
    """\.(vert|frag|comp|geom|mesh|task|vs|ps|cs|rgen|rmiss|rchit)$""", RegexOption.IGNORE_CASE,
)

internal fun shaderPassName(path: String?, entry: String?): String? {
    val name = path?.substringAfterLast('/')?.substringAfterLast('\\')?.removeSuffix(".slang")?.replace(stageSuffix, "")
    return (name?.takeUnless { it.isBlank() || it == "main" } ?: entry?.takeUnless { it.isBlank() || it == "main" })
        ?.replaceFirstChar { it.titlecase() }
}

internal fun ResourceAccess.bindingLabel(): String = when {
    address.isNotBlank() -> address
    space >= 0 && slot >= 0 -> message("gpu.binding", space, slot)
    evidence == "ColorTarget" && slot >= 0 -> "SV_Target$slot"
    else -> ""
}
