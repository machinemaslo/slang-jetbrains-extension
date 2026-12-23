package slanglsp.gpu

import slanglsp.language.directiveAwareTokens
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.ShaderModule

internal enum class Confidence { UNKNOWN, PROBABLE, VERIFIED }

internal data class ShaderMatch(
    val source: String? = null,
    val binary: String? = null,
    val confidence: Confidence = Confidence.UNKNOWN,
    val current: Boolean = false,
    val revisions: Map<String, String> = emptyMap(),
    val configuration: String = "",
    // Keep the path match for comparison even if edits removed the entry or changed its interface.
    val comparisonPath: String? = null,
)

private val dependency = Regex("""(?m)^\s*(?:#\s*include\b|(?:public\s+)?import\b|__include\b)""")
private val stages = mapOf(
    "Pixel" to "fragment", "Vertex" to "vertex", "Compute" to "compute", "Hull" to "hull",
    "Domain" to "domain", "Geometry" to "geometry", "Mesh" to "mesh", "Task" to "amplification",
)

internal class ShaderSource(val path: String, val text: String) {
    val digest = sourceDigest(text.removePrefix("\uFEFF").replace("\r\n", "\n"))
    val code by lazy { directiveAwareTokens(text).toList() }
    private val tokens by lazy { code.map { it.text } }

    fun entryIndex(module: ShaderModule): Int? {
        val name = module.entryName
        return tokens.indices.singleOrNull { tokens[it] == name && tokens.getOrNull(it + 1) == "(" }
    }

    fun declares(module: ShaderModule): Boolean {
        val entry = entryIndex(module) ?: return false
        val start = (entry - 1 downTo 0).firstOrNull { tokens[it] in setOf(";", "}", "{") } ?: -1
        val attribute = (start + 1 until entry).lastOrNull { tokens[it] == "shader" }
        return attribute == null || tokens.getOrNull(attribute + 2) == "\"${stages[module.stage]}\""
    }

    val interfaceFacts by lazy { shaderFacts(text) }

    fun reflects(module: ShaderModule): Boolean {
        if (module.encoding in setOf("DXIL", "DXBC")) {
            return module.bindings.any { binding ->
                val prefix = when (binding.kind) {
                    "read" -> "t"
                    "storage" -> "u"
                    "constant" -> "b"
                    "sampler" -> "s"
                    else -> return@any false
                }
                tokens.indices.any { i ->
                    tokens[i] == binding.name && tokens.getOrNull(i + 1) == ":" &&
                        tokens.getOrNull(i + 2) == "register" && tokens.getOrNull(i + 3) == "(" &&
                        tokens.getOrNull(i + 4) == "$prefix${binding.slot}" &&
                        (binding.space == 0L && tokens.getOrNull(i + 5) == ")" ||
                            tokens.getOrNull(i + 5) == "," && tokens.getOrNull(i + 6) == "space${binding.space}" &&
                            tokens.getOrNull(i + 7) == ")")
                }
            }
        }
        for ((kind, name, slot, set) in interfaceFacts) {
            val matches = when (kind) {
                Kind.OUTPUT -> module.outputs.any {
                    it.slot == slot.toLong() && it.name.endsWith(".$name")
                }
                Kind.INPUT -> module.bindings.any {
                    it.slot == slot.toLong() && it.space == set.toLong() && it.name == name
                }
                else -> false
            }
            if (matches) return true
        }
        return module.bindings.any { binding ->
            tokens.indices.any { i ->
                i + 6 < tokens.size && tokens[i] == "binding" && tokens.getOrNull(i + 2) == binding.slot.toString() &&
                    tokens.getOrNull(i + 4) == binding.space.toString() &&
                    tokens.subList(i + 6, minOf(i + 22, tokens.size)).takeWhile { it != ";" }.any { it == binding.name }
            }
        }
    }
}

/** Project-local evidence. Never open a path supplied by a capture or infer source from a binary's name. */
internal class ShaderWorkspace(
    sources: Map<String, String>,
    private val configuration: String,
    binaries: Map<String, String> = emptyMap(),
    prepared: Collection<ShaderSource>? = null,
) {
    private val files = prepared ?: sources.map { (path, text) -> ShaderSource(path.replace('\\', '/'), text) }
    private val byDigest = files.groupBy { it.digest }
    private val byPath = files.associateBy { it.path }
    private val byName = files.groupBy { it.path.substringAfterLast('/') }
    private val byBinary = binaries.entries.groupBy({ it.value }, { it.key })

    private val matched = hashMapOf<Pair<String, String>, ShaderMatch>()

    fun match(id: String, module: ShaderModule, recordedConfiguration: String): ShaderMatch =
        matched.getOrPut(id to recordedConfiguration) { match(module, recordedConfiguration) }

    private fun resolve(debug: DebugSource): ShaderSource? {
        val exact = byDigest[debug.digest].orEmpty()
        val recorded = debug.path.replace('\\', '/')
        // A stale local source cannot be replaced by an unrelated copy of its previous contents.
        byPath[recorded]?.let { return it }
        val candidates = exact.ifEmpty { byName[recorded.substringAfterLast('/')].orEmpty() }
        if (candidates.size <= 1) return candidates.singleOrNull()
        val suffix = recorded.split('/').asReversed()
        val scores = candidates.groupBy { source ->
            source.path.split('/').asReversed().zip(suffix).takeWhile { it.first == it.second }.size
        }
        return scores.maxByOrNull { it.key }?.value?.singleOrNull()
    }

    fun match(module: ShaderModule, recordedConfiguration: String): ShaderMatch {
        val artifact = byBinary[module.binary]?.singleOrNull()?.takeIf { module.binary.isNotBlank() }
        val mapped = module.sources.map { resolve(it) }
        val base = module.sources.getOrNull(module.sourceIndex)
        val primary = if (base != null) resolve(base) else mapped.filterNotNull().singleOrNull { it.declares(module) }
        val exact = primary != null && primary.declares(module) &&
            (base?.digest ?: module.sources.singleOrNull { it.digest == primary.digest }?.digest) == primary.digest
        val source = when {
            exact -> primary
            primary != null && primary.declares(module) && primary.reflects(module) -> primary
            else -> files.singleOrNull { it.declares(module) && it.reflects(module) }
        }
        val confidence = when {
            exact -> Confidence.VERIFIED
            source != null -> Confidence.PROBABLE
            artifact != null -> Confidence.VERIFIED
            else -> Confidence.UNKNOWN
        }
        val inputs = (mapped.filterNotNull() + listOfNotNull(source)).associate { it.path to it.digest }
        val complete = module.sources.indices.all { module.sources[it].digest == mapped[it]?.digest } &&
            mapped.filterNotNull().all { file ->
                dependency.findAll(file.text).all { match ->
                    val directive = file.text.substring(match.range.last + 1).substringBefore('\n').trim()
                    val name = directive.trimStart('"', '<').substringBefore('"').substringBefore('>')
                        .substringBefore(';').trim().substringAfterLast('/')
                    module.sources.any {
                        val leaf = it.path.replace('\\', '/').substringAfterLast('/')
                        leaf == name || leaf == "${name.substringAfterLast('.')}.slang"
                    }
                }
            }
        val current = recordedConfiguration == configuration && when {
            exact -> complete
            source != null -> module.sources.isEmpty() || complete
            else -> artifact != null && (module.sources.isEmpty() || complete)
        }
        return ShaderMatch(source?.path, artifact, confidence, current, inputs, configuration, primary?.path)
    }
}
