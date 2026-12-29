package slanglsp.gpu.runtime

import java.lang.ref.WeakReference
import slanglsp.analysis.captureText
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.connections.ShaderDeclarations
import slanglsp.gpu.connections.shaderFacts
import slanglsp.gpu.model.Confidence
import slanglsp.language.directiveAwareTokens
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.ShaderModule

internal sealed interface SourceResolution {
    class Verified(
        val source: String,
        val revisions: Map<String, String>,
        val build: ShaderBuild?,
        val recordedPaths: Map<String, String> = emptyMap(),
    ) : SourceResolution {
        init {
            require(source in revisions && build?.reproduced != true)
        }
    }

    class Stale(val path: String) : SourceResolution
    data object Ambiguous : SourceResolution
    data object Missing : SourceResolution
}

internal sealed interface BinaryMatch {
    class Artifact(val path: String) : BinaryMatch
    data object Reproduced : BinaryMatch
}

internal class ShaderResolution(
    val resolution: SourceResolution,
    val artifact: BinaryMatch?,
    val revisions: Map<String, String>,
    val competitors: Set<String>,
) {
    val verified get() = resolution as? SourceResolution.Verified
    val source get() = verified?.source
    val binary get() = (artifact as? BinaryMatch.Artifact)?.path
    val build get() = verified?.build
    val current get() = verified != null
    val confidence get() = when {
        current || artifact is BinaryMatch.Artifact -> Confidence.VERIFIED
        artifact is BinaryMatch.Reproduced -> Confidence.PROBABLE
        else -> Confidence.UNKNOWN
    }
}

internal data class SourceRoots(val recorded: String = "", val local: String = "") {
    fun map(path: String): String? {
        if (recorded.isBlank() || local.isBlank() || !path.startsWith("$recorded/")) return null
        val relative = path.substring(recorded.length + 1)
        if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return "$local/$relative"
    }
}

private val dependency = Regex("""(?m)^\s*(?:#\s*include\b|(?:public\s+)?import\b|__include\b)""")

/** Lexical only: paths from captures must never be opened on the host. */
private fun resolveRelative(directory: String, name: String): String? {
    if (name.isBlank() || name.startsWith('/') || ':' in name) return null
    val parts = directory.split('/').filter { it.isNotEmpty() }.toMutableList()
    for (part in name.split('/')) {
        when (part) {
            "", "." -> continue
            ".." -> {
                if (parts.isEmpty() || parts.last().endsWith(':')) return null
                parts.removeLast()
            }
            else -> parts.add(part)
        }
    }
    return parts.joinToString("/", prefix = if (directory.startsWith('/')) "/" else "")
}

private class Dependency(val relative: String, val local: String?, val imported: Boolean)

private fun dependencies(path: String, text: String): List<Dependency>? {
    val directory = path.substringBeforeLast('/', "")
    val result = arrayListOf<Dependency>()
    for (match in dependency.findAll(text)) {
        val start = match.range.last + 1
        val end = text.indexOf('\n', start).takeIf { it >= 0 } ?: text.length
        val directive = text.substring(start, end).trim()
        val imported = "import" in match.value
        if (!imported && !directive.startsWith('"') && !directive.startsWith('<')) return null
        val name = directive.trimStart('"', '<').substringBefore('"').substringBefore('>')
            .substringBefore(';').trim().replace('\\', '/')
        val relative = if (imported) name.replace('.', '/') + ".slang" else name
        val local = if (directive.startsWith('<')) null else resolveRelative(directory, relative)
        result.add(Dependency(relative, local, imported))
    }
    return result
}

internal val shaderStages = mapOf(
    "Pixel" to "fragment", "Vertex" to "vertex", "Compute" to "compute", "Hull" to "hull",
    "Domain" to "domain", "Geometry" to "geometry", "Mesh" to "mesh", "Task" to "amplification",
)

internal class ShaderSource private constructor(val identity: Revision, val text: String) {
    constructor(path: String, text: String, root: String = "") : this(Revision(path, text, root), text)

    // A published fragment keeps its exact review text alive. Reuse it after syntax cache
    // eviction without retaining tokens, or transferring identity to a newly loaded file.
    class Revision(val path: String, text: String, val root: String) {
        val digest = sourceDigest(captureText(text))
        private val content = WeakReference(text)

        fun restore() = content.get()?.let { ShaderSource(this, it) }
    }

    val path get() = identity.path
    val root get() = identity.root
    val digest get() = identity.digest
    val code by lazy { directiveAwareTokens(text).toList() }
    private val dependencies by lazy { dependencies(path, text) }

    // Cache only syntax. Probe even missing paths on each new mapping to detect shadowing.
    fun dependenciesMatch(inputs: Map<String, String>, roots: List<String>, available: (String) -> Boolean): Boolean {
        for (item in dependencies ?: return false) {
            val resolved = item.local?.takeIf(available)
                ?: roots.firstNotNullOfOrNull { resolveRelative(it, item.relative)?.takeIf(available) }
                ?: if (item.imported) resolveRelative("", item.relative)?.takeIf(available) else null
            if (resolved == null || resolved == path || resolved !in inputs) return false
        }
        return true
    }
    private class Symbols {
        val calls = hashMapOf<String, Int?>()
        val records = hashMapOf<String, Int?>()
    }

    private val symbols by lazy {
        val result = Symbols()
        for (index in 0 until code.lastIndex) {
            val table = when (code[index + 1].text) {
                "(" -> result.calls
                "{" -> if (code.getOrNull(index - 1)?.text == "struct") result.records else continue
                else -> continue
            }
            val name = code[index].text
            table[name] = if (name in table) null else index
        }
        result
    }

    fun entryIndex(module: ShaderModule) = symbols.calls[module.entryName]

    fun recordIndex(name: String) = symbols.records[name]

    fun declares(module: ShaderModule): Boolean {
        val entry = entryIndex(module) ?: return false
        for (i in entry - 1 downTo 0) {
            when (code[i].text) {
                ";", "}", "{" -> break
                "shader" -> return code.getOrNull(i + 2)?.text == "\"${shaderStages[module.stage]}\""
            }
        }
        return true
    }

    val declarations by lazy { ShaderDeclarations(code) }
    val interfaceFacts by lazy { shaderFacts(text, code, declarations) }
}

/** Remember unsuccessful lookups too: a new include can shadow an unchanged dependency. */
internal class ShaderMapping(
    val resolution: ShaderResolution,
    val inputs: Map<String, ShaderSource.Revision?>,
    val candidates: List<List<String>>,
    val binaries: List<String>,
    val builds: Map<String, ShaderBuild>,
    val roots: SourceRoots,
    val renames: Map<String, String>,
    val configuration: String,
    val recorded: String,
)

/** Only lightweight revisions survive cache eviction. Both positive and negative probes subscribe. */
internal class WorkspaceRevision(
    private val configuration: String,
    private val roots: SourceRoots,
    private val renamed: Map<String, String>,
    private val sources: Map<String, ShaderSource.Revision>,
    private val candidates: Map<String, List<String>>,
    private val binaries: Map<String, List<String>>,
    private val builds: Map<String, List<Map.Entry<String, ShaderBuild>>>,
) {
    fun changes(old: WorkspaceRevision, changed: (String) -> Unit): Boolean {
        if (configuration != old.configuration || roots != old.roots || renamed != old.renamed) return false
        fun <T> compare(before: Map<String, T>, after: Map<String, T>, prefix: String) {
            for ((key, value) in before) if (value != after[key]) changed(prefix + key)
            for (key in after.keys) if (key !in before) changed(prefix + key)
        }
        compare(old.sources, sources, "path:")
        compare(old.candidates, candidates, "source:")
        compare(old.binaries, binaries, "binary:")
        compare(old.builds, builds, "binary:")
        return true
    }
}

/** Project-local evidence. Never open a path supplied by a capture or infer source from a binary's name. */
internal class ShaderWorkspace(
    sources: Map<String, String>,
    private val configuration: String,
    binaries: Map<String, String> = emptyMap(),
    prepared: Collection<ShaderSource>? = null,
    builds: Map<String, ShaderBuild> = emptyMap(),
    private val roots: SourceRoots = SourceRoots(),
    private val renamed: Map<String, String> = emptyMap(),
) {
    private val files = prepared ?: sources.map { (path, text) -> ShaderSource(path.replace('\\', '/'), text) }
    private val byDigest = files.groupBy({ it.digest }, { it.path })
    private val byPath = files.associateBy { it.path }
    private val byBinary = binaries.entries.groupBy({ it.value }, { it.key })
    private val byBuild = builds.entries.groupBy { it.value.binary }
    val revision by lazy {
        WorkspaceRevision(configuration, roots, renamed, byPath.mapValues { it.value.identity }, byDigest, byBinary, byBuild)
    }

    private fun resolve(
        debug: DebugSource, competitors: MutableSet<String>, lookup: (String) -> ShaderSource?,
    ): ShaderSource? {
        val exact = byDigest[debug.digest].orEmpty()
        val recorded = debug.path.replace('\\', '/')
        // A stale local source cannot be replaced by an unrelated copy of its previous contents.
        lookup(recorded)?.let { return it }
        val mapped = roots.map(recorded) ?: recorded
        val candidate = lookup(mapped) ?: renamed[mapped]?.let(lookup)
        if (exact.size > 1) {
            competitors.addAll(exact)
            return null
        }
        return candidate
    }

    fun mapping(module: ShaderModule, recorded: String, prior: ShaderMapping?): ShaderMapping {
        val binaries = byBinary[module.binary].orEmpty()
        val builds = byBuild[module.binary].orEmpty().associate { it.toPair() }
        val candidates = module.sources.map { debug -> byDigest[debug.digest].orEmpty() }
        if (prior != null && prior.configuration == configuration && prior.recorded == recorded &&
            prior.roots == roots && prior.renames == renamed && prior.binaries == binaries &&
            prior.builds == builds && prior.candidates == candidates &&
            prior.inputs.all { (path, identity) -> byPath[path]?.identity === identity }
        ) return prior
        val inputs = hashMapOf<String, ShaderSource.Revision?>()
        val result = match(module, recorded) { path -> byPath[path].also { inputs[path] = it?.identity } }
        return ShaderMapping(result, inputs, candidates, binaries, builds, roots, renamed, configuration, recorded)
    }

    fun match(
        module: ShaderModule, recordedConfiguration: String, lookup: (String) -> ShaderSource? = byPath::get,
    ): ShaderResolution {
        val competitors = hashSetOf<String>()
        val binaries = byBinary[module.binary].orEmpty().takeIf { module.binary.isNotBlank() }.orEmpty()
        if (binaries.size > 1) competitors.addAll(binaries)
        val artifact = binaries.singleOrNull()?.let(BinaryMatch::Artifact)
        val records = byBuild[module.binary].orEmpty().filter {
            it.value.entry == module.entryName && it.value.stage == shaderStages[module.stage]
        }
        val build = records.map { it.value }.distinct().singleOrNull()?.takeIf { candidate ->
            lookup(candidate.source)?.declares(module) == true &&
                candidate.inputs.all { (path, hash) -> lookup(path)?.digest == hash }
        }
        if (module.sources.isEmpty()) {
            if (records.isNotEmpty()) {
                records.forEach {
                    competitors.add(it.key)
                    competitors.addAll(it.value.inputs.keys)
                }
                if (build == null) return ShaderResolution(SourceResolution.Ambiguous, artifact, emptyMap(), competitors)
                if (build.reproduced) return ShaderResolution(
                    SourceResolution.Missing, BinaryMatch.Reproduced, build.inputs, competitors,
                )
                val resolution = if (recordedConfiguration == configuration) {
                    SourceResolution.Verified(build.source, build.inputs, build)
                } else SourceResolution.Stale(build.source)
                return ShaderResolution(resolution, artifact, build.inputs, competitors)
            }
        }
        val mapped = module.sources.map { resolve(it, competitors, lookup) }
        val base = module.sources.getOrNull(module.sourceIndex)
        val primary = if (base != null) mapped[module.sourceIndex] else mapped.filterNotNull().singleOrNull { it.declares(module) }
        val exact = primary != null && primary.declares(module) &&
            (base?.digest ?: module.sources.singleOrNull { it.digest == primary.digest }?.digest) == primary.digest
        val source = primary.takeIf { exact }
        val inputs = mapped.filterNotNull().associate { it.path to it.digest }
        val debug = source?.let { module.debugBuild(it.path, inputs, roots) }
        val recipe = debug ?: build?.takeIf {
            !it.reproduced && it.source == source?.path && it.inputs == inputs
        }
        val complete = inputs.size == module.sources.size &&
            module.sources.indices.all { module.sources[it].digest == mapped[it]?.digest } &&
            mapped.filterNotNull().all { it.dependenciesMatch(inputs, recipe?.includeRoots.orEmpty()) { path -> lookup(path) != null } }
        val resolution = when {
            source != null && recordedConfiguration == configuration && complete -> {
                val recorded = mapped.indices.associate { index ->
                    checkNotNull(mapped[index]).path to module.sources[index].path.replace('\\', '/')
                }
                SourceResolution.Verified(source.path, inputs, recipe, recorded)
            }
            primary != null -> SourceResolution.Stale(primary.path)
            competitors.isNotEmpty() -> SourceResolution.Ambiguous
            else -> SourceResolution.Missing
        }
        return ShaderResolution(resolution, artifact, inputs, competitors)
    }
}
