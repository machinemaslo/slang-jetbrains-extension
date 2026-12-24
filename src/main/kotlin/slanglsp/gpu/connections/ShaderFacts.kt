package slanglsp.gpu.connections

import slanglsp.analysis.sourceDigest
import slanglsp.gpu.model.Access
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.ShaderFact
import slanglsp.gpu.model.Use
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isAsciiIdentifier

/** Only explicit, single-entry fragment interfaces. A binding without a read isn't a consumer. */
internal fun shaderFacts(text: CharSequence): List<ShaderFact> {
    if ("fragment" !in text || "shader" !in text) return emptyList()
    if ("binding" !in text && !text.contains("SV_Target", ignoreCase = true)) return emptyList()
    val tokens = directiveAwareTokens(text).toList()
    return shaderFacts(text, tokens, ShaderDeclarations(tokens))
}

internal fun shaderFacts(text: CharSequence, tokens: List<CodeToken>, declarations: ShaderDeclarations): List<ShaderFact> {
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
    val facts = mutableListOf<ShaderFact>()
    val inputs = mutableMapOf<String, ShaderFact>()
    val bindings = hashSetOf<Address.Vulkan>()
    for (resource in declarations.resources) {
        val address = resource.address as? Address.Vulkan ?: continue
        if (!bindings.add(address)) return emptyList()
        if (resource.type != "Texture2D") continue
        if (declarations.unique(resource.name) == null) return emptyList()
        inputs[resource.name] = resource.fact(entry, "fragment", address, digest)
    }
    val reads = mutableMapOf<String, MutableList<Use>>()
    val occurrences = hashMapOf<String, Int>()
    var depth = 0
    var outputRecord = false
    var inEntry = false
    for (i in tokens.indices) {
        when (val name = word(i)) {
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
            else -> {
                if (depth == 1 && outputRecord && word(i - 1) == ":" &&
                    name.startsWith("SV_Target", ignoreCase = true) && word(i + 1) == ";"
                ) {
                    val slot = name.drop(9).ifEmpty { "0" }.toIntOrNull() ?: continue
                    if (word(i - 2).isAsciiIdentifier()) {
                        val symbol = word(i - 2)
                        val offset = tokens[i - 2].start
                        val occurrence = occurrences.getOrDefault(symbol, 0)
                        occurrences[symbol] = occurrence + 1
                        facts.add(ShaderFact(symbol, entry, "fragment", result, Address.Color(slot, 0), offset, digest,
                            listOf(Use(offset, Access.WRITE)), occurrence))
                    }
                }
                if (name !in inputs || word(i - 1) == ".") continue
                if (i in args until body) return emptyList()
                if (depth > 0 && inEntry) {
                    if (word(i - 1) == ">" && word(i + 1) != ".") return emptyList()
                    if (word(i - 1).isAsciiIdentifier() && word(i - 1) != "return") return emptyList()
                    if (word(i + 1) == "[" || word(i + 1) == "." && word(i + 2) in sampling && word(i + 3) == "(") {
                        reads.getOrPut(name) { mutableListOf() }.add(Use(tokens[i].start, Access.READ))
                    }
                }
            }
        }
    }
    if (depth != 0) return emptyList()
    facts.addAll(reads.map { (name, uses) -> inputs.getValue(name).copy(uses = uses) })
    return facts
}

private val sampling = setOf("Load", "Sample", "SampleLevel", "SampleGrad", "SampleBias", "Gather")
