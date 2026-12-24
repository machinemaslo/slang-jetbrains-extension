package slanglsp.gpu.connections

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Attachment
import slanglsp.gpu.model.BoundSet
import slanglsp.gpu.model.DescriptorWrite
import slanglsp.gpu.model.HostFact
import slanglsp.gpu.model.Location
import slanglsp.gpu.model.Pipeline
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens

/** Normalize only candidate Vulkan translation units. Never match comments or string contents. */
internal fun hostFacts(text: CharSequence): List<HostFact> {
    if (hostKeys.none { it in text }) return emptyList()
    val code = buildString {
        for ((word, _, type) in directiveAwareTokens(text)) {
            if (type === SlangLexer.STRING || type === SlangLexer.DIRECTIVE) {
                append(';')
            } else {
                if (lastOrNull()?.isWord() == true && word.first().isWord()) append(' ')
                append(word)
            }
        }
    }
    val pipelines = pipeline.findAll(code).associate { match ->
        val (shader, count) = match.destructured
        match.range.first to Pipeline(shader, count.toIntOrNull() ?: 1)
    }
    return buildList {
        addAll(pipelines.values)
        if ("WriteDescriptorSet" in code) directWrites(code)
        for (match in arrayInit.findAll(code)) {
            ProgressManager.checkCanceled()
            val (array, data) = match.destructured
            val tail = code.substring(match.range.last + 1, minOf(code.length, match.range.last + 4097))
            when {
                ".pColorAttachments=$array.data()" in tail -> {
                    for ((location, ref) in attachmentRef.findAll(data).withIndex()) {
                        val index = ref.groupValues[1].toIntOrNull() ?: continue
                        add(Location(location, index))
                    }
                }
                ".pAttachments=$array.data()" in tail && "FramebufferCreateInfo" in tail -> {
                    for ((index, item) in data.split(',').withIndex()) {
                        val view = viewName(item) ?: continue
                        add(Attachment(view, index))
                    }
                }
                ",0,$array," in tail && "bindDescriptorSets(" in tail -> {
                    val shader = pipelines.entries.singleOrNull { it.key < match.range.first }?.value?.name ?: continue
                    for ((index, item) in data.split(',').withIndex()) {
                        val set = setName(item) ?: continue
                        add(BoundSet(set, index, shader))
                    }
                }
                ".imageView=$array[" in tail -> descriptorWrites(array, data, tail)
            }
        }
    }
}

private fun Char.isWord() = isLetterOrDigit() || this == '_'

private fun viewName(item: String): String? =
    view.matchEntire(item.substringAfter('?').substringBefore(':'))?.groupValues?.get(1)

private fun setName(item: String): String? {
    if (!view.matches(item)) return null
    val name = item.removePrefix("*")
    return if (name.endsWith(']')) name.substringBeforeLast('[') else name
}

private fun fields(body: String): Map<String, String> = body.split(',').associate {
    it.substringBefore('=') to it.substringAfter('=')
}

private fun MutableList<HostFact>.directWrites(code: String) {
    val images = imageInfo.findAll(code).groupBy { it.groupValues[1] }
    if (images.isEmpty()) return
    for (match in descriptor.findAll(code)) {
        val values = fields(match.groupValues[1])
        if (values[".descriptorType"] !in sampledTypes) continue
        val name = values[".pImageInfo"]?.removePrefix("&") ?: continue
        val info = images[name]?.singleOrNull() ?: continue
        val image = fields(info.groupValues[2])[".imageView"] ?: continue
        val set = setName(values[".dstSet"] ?: continue) ?: continue
        val binding = values[".dstBinding"]?.removeSuffix("u")?.toIntOrNull() ?: continue
        add(DescriptorWrite(viewName(image) ?: continue, binding, set))
    }
}

// Evaluate a bounded subset of descriptor-array loops. Unknown expressions produce no edge.
private fun MutableList<HostFact>.descriptorWrites(array: String, data: String, tail: String) {
    val loop = writeLoop.find(tail) ?: return
    val (index, size, infos, image, writes) = loop.groupValues.subList(1, 6)
    if (size != array || fields(image)[".imageView"] != "$array[$index]") return
    if ("updateDescriptorSets($writes," !in tail) return
    val values = fields(loop.groupValues[6])
    if (values[".pImageInfo"] != "&$infos[$index]" || values[".descriptorType"] !in sampledTypes) return
    val destination = values[".dstSet"] ?: return
    val binding = values[".dstBinding"] ?: return
    fun branch(expression: String, i: Int): String? {
        if ('?' !in expression) return expression
        val condition = expression.substringBefore('?')
        if (!condition.startsWith("$index<")) return null
        val limit = condition.substringAfter('<').removeSuffix("u").toIntOrNull() ?: return null
        val arms = expression.substringAfter('?')
        if (arms.count { it == ':' } != 1) return null
        return if (i < limit) arms.substringBefore(':') else arms.substringAfter(':')
    }
    for ((i, item) in data.split(',').withIndex()) {
        val view = viewName(item) ?: continue
        val set = setName(branch(destination, i) ?: continue) ?: continue
        val expression = branch(binding, i)?.removeSuffix("u") ?: continue
        val slot = when {
            expression == index -> i
            expression.startsWith("$index-") -> i - (expression.substringAfter('-').toIntOrNull() ?: continue)
            expression.startsWith("$index+") -> i + (expression.substringAfter('+').toIntOrNull() ?: continue)
            else -> expression.toIntOrNull() ?: continue
        }
        if (slot >= 0) add(DescriptorWrite(view, slot, set))
    }
}

private val hostKeys = listOf(
    "pColorAttachments", "FramebufferCreateInfo", "bindDescriptorSets", "WriteDescriptorSet", "::create(",
)
private val sampledTypes = setOf(
    "vk::DescriptorType::eSampledImage", "vk::DescriptorType::eCombinedImageSampler",
    "VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE", "VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER",
)
private val imageInfo = Regex("""\b(\w++)=(?:(?:vk::|Vk)DescriptorImageInfo)?\{([^;{}]{1,512})};""")
private val descriptor = Regex("""(?:vk::|Vk)WriteDescriptorSet\{([^;{}]{1,1024})}""")
private val arrayInit = Regex("""\b(\w++)=(?:[\w:]+(?:<[^;{}]{1,128}>)?)?\{([^;]{1,2048})};""")
private val attachmentRef = Regex("""\.attachment=(\d+)u?[,}]""")
private val view = Regex("""\*?(?:\w++(?:\[\w++])?(?:\.|->))?(\w++)(?:\[\w++])?""")
private val pipeline = Regex(
    """(?:\bcreate(?:Graphics)?Pipeline|::create)\([^;()]{1,256}?,(\w++::[\w:]++)(?:,(\d+)u?)?\);""",
)
private val writeLoop = Regex(
    """for\(\w+ (\w+)=0u?;\1<(\w+)\.size\(\);(?:\+\+\1|\1\+\+)\)\{""" +
        """(\w+)\[\1]=vk::DescriptorImageInfo\{([^;{}]{1,512})};""" +
        """(\w+)\[\1]=vk::WriteDescriptorSet\{([^;{}]{1,1024})}""",
)
