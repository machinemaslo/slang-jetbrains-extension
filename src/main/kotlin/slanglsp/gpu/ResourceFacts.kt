package slanglsp.gpu

import com.intellij.openapi.progress.ProgressManager
import java.security.MessageDigest
import java.util.HexFormat
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isAsciiIdentifier

internal enum class Kind {
    OUTPUT, INPUT, LOCATION, ATTACHMENT, WRITE, SET, PIPELINE, STORE, SAMPLE,
}

internal data class Fact(
    val kind: Kind,
    val name: String,
    val slot: Int,
    val set: Int = -1,
    val owner: String = "",
    val offset: Int = -1,
    val digest: String = "",
)

internal fun sourceDigest(text: CharSequence): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray()))

/** Only explicit, single-entry fragment interfaces. A binding without a read isn't a consumer. */
internal fun shaderFacts(text: CharSequence): List<Fact> {
    if ("fragment" !in text || "shader" !in text) return emptyList()
    if ("binding" !in text && !text.contains("SV_Target", ignoreCase = true)) return emptyList()
    val tokens = directiveAwareTokens(text).toList()
    if (tokens.any { it.type === SlangLexer.DIRECTIVE }) return emptyList()
    fun word(i: Int) = tokens.getOrNull(i)?.text.orEmpty()

    val stage = tokens.indices.singleOrNull { word(it) == "shader" && word(it + 1) == "(" } ?: return emptyList()
    if (word(stage - 1) != "[" || word(stage + 2) != "\"fragment\"" || word(stage + 3) != ")") return emptyList()
    val args = (stage + 4..stage + 20).firstOrNull { word(it) == "(" } ?: return emptyList()
    val entry = word(args - 1)
    if (!entry.isAsciiIdentifier()) return emptyList()
    val body = (args until tokens.size).firstOrNull { word(it) == "{" || word(it) == ";" } ?: return emptyList()
    if (word(body) != "{") return emptyList()
    val result = if (word(args - 2) == "func") word(body - 1) else word(args - 2)
    val digest by lazy { sourceDigest(text) }
    val facts = mutableListOf<Fact>()
    val inputs = mutableMapOf<String, Fact>()
    val bindings = hashSetOf<Pair<Int, Int>>()
    val reads = hashSetOf<String>()
    var depth = 0
    var outputRecord = false
    var inEntry = false
    for (i in tokens.indices) {
        val name = word(i)
        when (name) {
            "{" -> {
                if (depth++ == 0) {
                    outputRecord = word(i - 2) == "struct" && word(i - 1) == result
                    inEntry = i == body
                }
            }
            "}" -> if (--depth < 0) return emptyList()
            "location", "index" -> if (word(i - 3) == "vk" && word(i - 2) == ":" && word(i - 1) == ":") {
                // Explicit Vulkan location/dual-source attributes can override the semantic.
                return emptyList()
            }
            "binding" -> {
                if (depth != 0 || word(i - 5) != "[" || word(i - 4) != "[" ||
                    word(i - 3) != "vk" || word(i - 2) != ":" || word(i - 1) != ":" ||
                    word(i + 1) != "(" || word(i + 3) != "," || word(i + 5) != ")" ||
                    word(i + 6) != "]" || word(i + 7) != "]"
                ) continue
                val slot = word(i + 2).toIntOrNull() ?: continue
                val set = word(i + 4).toIntOrNull() ?: continue
                if (!bindings.add(set to slot)) return emptyList()
                val type = if (word(i + 8) == "public") i + 9 else i + 8
                if (word(type) != "Texture2D") continue
                val id = if (word(type + 1) == "<" && word(type + 3) == ">") type + 4 else type + 1
                if (!word(id).isAsciiIdentifier() || word(id + 1) != ";") continue
                if (word(id) in inputs) return emptyList()
                inputs[word(id)] = Fact(Kind.INPUT, word(id), slot, set, entry, tokens[id].start, digest)
            }
            else -> {
                if (depth == 1 && outputRecord && word(i - 1) == ":" &&
                    name.startsWith("SV_Target", ignoreCase = true) && word(i + 1) == ";"
                ) {
                    val slot = name.drop(9).ifEmpty { "0" }.toIntOrNull() ?: continue
                    if (word(i - 2).isAsciiIdentifier()) {
                        facts.add(Fact(Kind.OUTPUT, word(i - 2), slot, -1, entry, tokens[i - 2].start, digest))
                    }
                }
                if (name !in inputs || word(i - 1) == ".") continue
                if (i in args until body) return emptyList()
                if (depth > 0 && inEntry) {
                    if (word(i - 1) == ">" && word(i + 1) != ".") return emptyList()
                    if (word(i - 1).isAsciiIdentifier() && word(i - 1) != "return") return emptyList()
                    if (word(i + 1) == "[" || word(i + 1) == "." && word(i + 2) in sampling && word(i + 3) == "(") {
                        reads.add(name)
                    }
                }
            }
        }
    }
    if (depth != 0) return emptyList()
    facts.addAll(reads.mapNotNull(inputs::get))
    return facts
}

private val sampling = setOf("Load", "Sample", "SampleLevel", "SampleGrad", "SampleBias", "Gather")

/** Normalize only candidate Vulkan translation units. Never match comments or string contents. */
internal fun hostFacts(text: CharSequence): List<Fact> {
    if (hostKeys.none { it in text }) return emptyList()
    val code = buildString {
        for (token in directiveAwareTokens(text)) {
            if (token.type === SlangLexer.STRING || token.type === SlangLexer.DIRECTIVE) {
                append(';')
            } else {
                if (lastOrNull()?.isWord() == true && token.text.first().isWord()) append(' ')
                append(token.text)
            }
        }
    }
    val pipelines = pipeline.findAll(code).map { match ->
        val (shader, count) = match.destructured
        Fact(Kind.PIPELINE, shader, count.toIntOrNull() ?: 1)
    }.toList()
    return buildList {
        addAll(pipelines)
        if ("WriteDescriptorSet" in code) directWrites(code)
        for (match in arrayInit.findAll(code)) {
            ProgressManager.checkCanceled()
            val (array, data) = match.destructured
            val tail = code.substring(match.range.last + 1, minOf(code.length, match.range.last + 4097))
            when {
                ".pColorAttachments=$array.data()" in tail -> {
                    for ((location, ref) in attachmentRef.findAll(data).withIndex()) {
                        val index = ref.groupValues[1].toIntOrNull() ?: continue
                        add(Fact(Kind.LOCATION, "", location, index))
                    }
                }
                ".pAttachments=$array.data()" in tail && "FramebufferCreateInfo" in tail -> {
                    for ((index, item) in data.split(',').withIndex()) {
                        val view = viewName(item) ?: continue
                        add(Fact(Kind.ATTACHMENT, view, index))
                    }
                }
                ",0,$array," in tail && "bindDescriptorSets(" in tail -> {
                    val shader = pipelines.singleOrNull()?.name ?: continue
                    for ((index, item) in data.split(',').withIndex()) {
                        val set = viewName(item) ?: continue
                        add(Fact(Kind.SET, set, index, owner = shader))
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

private fun fields(body: String): Map<String, String> = body.split(',').associate {
    it.substringBefore('=') to it.substringAfter('=')
}

private fun MutableList<Fact>.directWrites(code: String) {
    val images = imageInfo.findAll(code).groupBy { it.groupValues[1] }
    if (images.isEmpty()) return
    for (match in descriptor.findAll(code)) {
        val values = fields(match.groupValues[1])
        if (values[".descriptorType"] !in sampledTypes) continue
        val name = values[".pImageInfo"]?.removePrefix("&") ?: continue
        val info = images[name]?.singleOrNull() ?: continue
        val image = fields(info.groupValues[2])[".imageView"] ?: continue
        val set = viewName(values[".dstSet"] ?: continue) ?: continue
        val binding = values[".dstBinding"]?.removeSuffix("u")?.toIntOrNull() ?: continue
        add(Fact(Kind.WRITE, viewName(image) ?: continue, binding, owner = set))
    }
}

// Evaluate a bounded subset of descriptor-array loops. Unknown expressions produce no edge.
private fun MutableList<Fact>.descriptorWrites(array: String, data: String, tail: String) {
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
        val set = viewName(branch(destination, i) ?: continue) ?: continue
        val expression = branch(binding, i)?.removeSuffix("u") ?: continue
        val slot = when {
            expression == index -> i
            expression.startsWith("$index-") -> i - (expression.substringAfter('-').toIntOrNull() ?: continue)
            expression.startsWith("$index+") -> i + (expression.substringAfter('+').toIntOrNull() ?: continue)
            else -> expression.toIntOrNull() ?: continue
        }
        if (slot >= 0) add(Fact(Kind.WRITE, view, slot, owner = set))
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
