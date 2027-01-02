package slanglsp.editor.inspections.packing

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.analysis.LocalSourceChanges
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.SharedAnalysis
import slanglsp.analysis.WeightedCache
import slanglsp.editor.inspections.unused.isPaddingName
import slanglsp.editor.navigation.IndexedSourceFiles
import slanglsp.language.CodeToken
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.literalInclude
import slanglsp.language.preprocessorDirectiveEnd
import slanglsp.language.sourceTokens

/** Retain declarations, not documents or token streams. Reparse only edited files. */
@Service(Service.Level.PROJECT)
internal class PackingSources(private val project: Project) : Disposable {
    private data class Version(val file: VirtualFile, val stamp: Long, val unsaved: Boolean)

    private data class Key(
        val revision: ProjectSlangChanges.Revision,
        val target: PackingTarget,
        val rowMajor: Boolean,
        val buildStamp: Long?,
    )
    class Snapshot(
        val files: Map<VirtualFile, PackingFile>,
        val types: PackingTypes,
        private val orders: StructPacking.Orders,
    ) {
        private data class Request(val file: PackingFile, val padding: Set<Int>, val hints: Boolean)
        private val plans = WeightedCache<Request, List<StructPacking.Plan>>(2L * 1024 * 1024, 512)

        fun plans(text: String, file: PackingFile, padding: Set<Int>, hints: Boolean = false): List<StructPacking.Plan> {
            val key = Request(file, padding, hints)
            return plans[key] ?: StructPacking.plans(text, padding, file, types, hints, orders).also { result ->
                remember(key, result)
            }
        }

        private fun remember(key: Request, result: List<StructPacking.Plan>) {
            plans.put(key, result, 128L + key.padding.size * 32L + result.sumOf { 256L + it.replacement.length * 2L })
        }

        fun retainUnchanged(old: Snapshot) {
            val requests = old.plans.keys()
            if (requests.isEmpty()) return
            val unchanged = files.values.toHashSet()
            val changed by lazy(LazyThreadSafetyMode.NONE) { types.changedFrom(old.types) }
            for (request in requests) {
                if (request.file !in unchanged || request.file.records.any {
                        types.key(it) != old.types.key(it) || types.key(it) in changed
                    }) continue
                old.plans[request]?.let { remember(request, it) }
            }
        }
    }

    private val files = WeightedCache<Version, PackingFile>(16L * 1024 * 1024, 4096)
    private val orders = StructPacking.Orders()
    private val changes = project.service<ProjectSlangChanges>()
    private val dirty = mutableSetOf<VirtualFile>()
    private var previous: Pair<Key, Snapshot>? = null
    private var generation = 0L

    init {
        service<LocalSourceChanges>().onChange(this) { file ->
            synchronized(dirty) {
                generation++
                if (file == null || dirty.size >= 256) {
                    previous = null
                    dirty.clear()
                } else if (previous != null) {
                    dirty.add(file)
                }
            }
        }
    }

    override fun dispose() = Unit

    private fun read(file: VirtualFile): PackingFile {
        ProgressManager.checkCanceled()
        val (version, overlay) = runReadActionBlocking {
            val manager = FileDocumentManager.getInstance()
            val document = manager.getCachedDocument(file)?.takeIf(manager::isDocumentUnsaved)
            Version(file, document?.modificationStamp ?: file.modificationStamp, document != null) to
                document?.immutableCharSequence
        }
        files[version]?.let { return it }
        val text = overlay ?: VfsUtilCore.loadText(file)
        return PackingFile(text).also { files.put(version, it, 256L + text.length * 4L) }
    }

    private val snapshots = SharedAnalysis<Key, Snapshot>(
        keepCompleted = true, singleRevision = true,
    )

    fun snapshot(
        revision: ProjectSlangChanges.Revision,
        target: PackingTarget,
        rowMajor: Boolean,
        buildStamp: Long?,
    ): Snapshot {
        val key = Key(revision, target, rowMajor, buildStamp)
        return snapshots.compute(key) {
            val (stamp, base, edited) = synchronized(dirty) { Triple(generation, previous, dirty.toList()) }
            val result = update(key, base, edited)
            runReadActionBlocking {
                if (revision == changes.projectRevision()) synchronized(dirty) {
                    if (generation == stamp) {
                        previous = key to result
                        dirty.clear()
                    }
                }
            }
            result
        }
    }

    private fun update(key: Key, base: Pair<Key, Snapshot>?, edited: List<VirtualFile>): Snapshot {
        val (revision, target, rowMajor, buildStamp) = key
        val old = base?.first?.revision
        val sources = if (old != null && old.vfs == revision.vfs && old.roots == revision.roots &&
            edited.isNotEmpty() && edited.all { it in base.second.files }
        ) {
            val changed = edited.associateWith(::read).filterNot { (file, model) ->
                model.canReuse(base.second.files.getValue(file))
            }
            if (changed.isEmpty() && base.first.copy(revision = revision) == key) return base.second
            base.second.files + changed
        } else {
            IndexedSourceFiles.inProject(project).associateWith(::read)
        }
        return assemble(sources, target, rowMajor, buildStamp).also { snapshot ->
            if (base != null && base.first.copy(revision = revision) == key) snapshot.retainUnchanged(base.second)
        }
    }

    private fun assemble(
        sources: Map<VirtualFile, PackingFile>,
        target: PackingTarget,
        rowMajor: Boolean,
        buildStamp: Long?,
    ): Snapshot {
        val manual = PackingDefaults(setOf(target), rowMajor)
        val graph = PackingGraph(sources.mapKeys { it.key.path })
        val seeds = mutableMapOf<PackingFile, PackingDefaults>()
        val resolved = mutableMapOf<PackingFile, PackingDefaults>()
        if (buildStamp != null) {
            val builds = project.service<PackingBuilds>()
            val byDirectory = mutableMapOf<VirtualFile, DirectoryBuild>()
            for ((file, source) in sources) {
                if (source.buffers.isEmpty() && source.dependencies.isEmpty()) continue
                val build = byDirectory.getOrPut(file.parent) { builds.detect(file, buildStamp) }
                val command = build.resolved(file)
                if (command != null) {
                    resolved[source] = command
                } else if (build.defaults.targets.isNotEmpty()) {
                    seeds[source] = build.defaults
                } else if (source.entryPoint) {
                    seeds[source] = PackingDefaults(setOf(PackingTarget.AUTO))
                }
            }
        }
        // An imported module is not a second entry point just because it has a build script
        // above it. Prefer the actual compiler invocation throughout its dependency closure.
        if (resolved.isNotEmpty()) seeds.putAll(graph.propagate(resolved))
        val byFile = if (buildStamp == null) emptyMap() else graph.propagate(seeds)
        val types = PackingTypes(sources.values, graph) {
            val defaults = byFile[it] ?: manual
            if (rowMajor) defaults.copy(rowMajor = true) else defaults
        }
        return Snapshot(sources, types, orders)
    }
}

internal data class MemberType(
    val name: String,
    val dimensions: List<Int> = emptyList(),
    val rowMajor: Boolean? = null,
    val shape: String = "",
)

internal data class Member(val type: MemberType, val offset: Int, val declaration: TextRange, val padding: Boolean)
internal data class Record(
    val name: CodeToken,
    val body: Int,
    val members: List<Member>,
    val movable: Boolean,
    val qualified: String,
)
internal data class BufferUse(
    val name: String,
    val uniform: Boolean,
    val layout: String?,
    val namespace: String,
    val pushConstant: Boolean,
)

internal fun qualify(namespace: String, name: String): String = if (namespace.isEmpty()) name else "$namespace::$name"

/** Parse only complete, movable declarations. Unknown and duplicate names remain ambiguous. */
internal class PackingFile(source: CharSequence) {
    val records = mutableListOf<Record>()
    // Keep explicit offsets available for declaration matching only. Never calculate or reorder these records.
    val decoratedRecords = mutableListOf<Record>()
    val aliases = mutableListOf<Pair<String, MemberType>>()
    val names = mutableListOf<String>()
    val buffers = mutableListOf<BufferUse>()
    val dependencies = mutableListOf<List<String>>()
    val positional = mutableSetOf<String>()
    val using = mutableSetOf<String>()
    var entryPoint = false
        private set
    var contextualInitializer = false
        private set

    // Never reuse replacement text across edits to a file containing a movable declaration.
    fun canReuse(old: PackingFile): Boolean = this === old || records.isEmpty() && old.records.isEmpty() &&
        aliases == old.aliases && names == old.names && buffers == old.buffers && dependencies == old.dependencies &&
        positional == old.positional && using == old.using && entryPoint == old.entryPoint &&
        contextualInitializer == old.contextualInitializer

    init {
        val comments = mutableListOf<Int>()
        val tokens = sourceTokens(source, includeComments = true, skipDirectiveBodies = true).filterNot {
            if (it.isComment) comments.add(it.start)
            it.isComment
        }.toList()
        if ("import" in source || "__include" in source) {
            ModuleDirectives.fileLookups(tokens.asSequence().map(CodeToken::text).iterator())?.mapTo(dependencies) { it.names }
        }
        collectDeclarations(source, tokens, comments)
    }

    private fun collectDeclarations(source: CharSequence, tokens: List<CodeToken>, comments: List<Int>) {
        val cursor = Cursor(tokens)
        var conditionalDepth = 0
        val scopes = ArrayDeque<String>()
        var namespace = ""
        var namespaceBrace = -1
        var nested = ""
        for ((i, token) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            if (token.type === SlangLexer.DIRECTIVE) {
                when (token.text.drop(1).trim()) {
                    "if", "ifdef", "ifndef" -> conditionalDepth++
                    "endif" -> if (conditionalDepth > 0) conditionalDepth--
                    "define" -> {
                        val body = source.subSequence(token.end, preprocessorDirectiveEnd(source, token.end))
                        if ('{' in body) contextualInitializer = true
                        if ('(' in body) {
                            var previous: String? = null
                            for (part in sourceTokens(body)) {
                                if (part.text == "(") previous?.let(positional::add)
                                previous = part.text
                            }
                        }
                    }
                    "include" -> {
                        val operand = source.subSequence(token.end, preprocessorDirectiveEnd(source, token.end))
                        literalInclude(operand, allowPreprocessing = true)?.let {
                            dependencies.add(listOf(it.path.toString().replace('\\', '/')))
                        }
                    }
                }
                continue
            }
            cursor.index = i + 1
            when (token.text) {
                "shader" -> if (tokens.getOrNull(i - 1)?.text == "[") entryPoint = true
                "(" -> if (tokens.getOrNull(i + 1)?.text != ")") {
                    tokens.getOrNull(i - 1)?.text?.takeIf { it.isAsciiIdentifier() }?.let(positional::add)
                }
                "namespace" -> {
                    val path = cursor.qualifiedName() ?: continue
                    if (tokens.getOrNull(i - 1)?.text == "using") {
                        using.add(path)
                    } else if (tokens.getOrNull(cursor.index)?.text == "{") {
                        namespaceBrace = cursor.index
                        nested = qualify(namespace, path)
                    }
                }
                "}" -> namespace = scopes.removeLastOrNull() ?: ""
                "{" -> {
                    scopes.addLast(namespace)
                    if (i == namespaceBrace) {
                        namespace = nested
                        continue
                    }
                    if (tokens.getOrNull(i + 1)?.text == "}") continue
                    when (val previous = tokens.getOrNull(i - 1)?.text) {
                        "=" -> {
                            val type = initializerType(tokens, i)
                            if (type == null) contextualInitializer = true else positional.add(type)
                        }
                        "return", "(", "," -> contextualInitializer = true
                        else -> if (previous != null && previous.isAsciiIdentifier()) {
                            val before = tokens.getOrNull(i - 2)?.text
                            if (before !in declarationKeywords) {
                                positional.add(previous)
                                if (before?.isAsciiIdentifier() == true) positional.add(before)
                            }
                        }
                    }
                }
                "struct", "enum", "typealias", "class", "interface" -> {
                    val name = tokens.getOrNull(i + 1) ?: continue
                    val qualified = qualify(namespace, name.text)
                    names.add(qualified)
                    cursor.index++
                    when (token.text) {
                        "struct" -> {
                            if (!cursor.take("{")) continue
                            // Directives within the body are hard boundaries in members(). A declaration
                            // behind a conditional can also have a different definition in another build.
                            if (conditionalDepth != 0) continue
                            val members = cursor.members() ?: continue
                            val body = tokens[i + 2].end
                            val firstComment = comments.binarySearch(body).let { if (it < 0) -it - 1 else it }
                            val end = tokens[cursor.index - 1].start
                            // Keep commented structs in the dependency graph but never detach a comment.
                            val movable = firstComment == comments.size || comments[firstComment] >= end
                            val destination = if (cursor.decorated) decoratedRecords else records
                            destination.add(Record(name, body, members, movable && !cursor.decorated, qualified))
                        }
                        "enum" -> {
                            val base = if (cursor.take(":")) cursor.type() ?: continue else MemberType("int")
                            if (cursor.take("{")) aliases.add(qualified to base)
                        }
                        "typealias" -> {
                            if (!cursor.take("=")) continue
                            val type = cursor.type() ?: continue
                            if (cursor.take(";")) aliases.add(qualified to type)
                        }
                    }
                }
                "typedef" -> {
                    val type = cursor.type() ?: continue
                    val name = qualify(namespace, cursor.identifier() ?: continue)
                    names.add(name)
                    val dimensions = cursor.dimensions() ?: continue
                    if (cursor.take(";")) aliases.add(name to type.copy(dimensions = dimensions + type.dimensions))
                }
                in storageBuffers, "ConstantBuffer", "ParameterBlock" -> {
                    if (!cursor.take("<")) continue
                    val type = cursor.qualifiedName() ?: continue
                    val layout = if (cursor.take(",")) cursor.qualifiedName() ?: "" else null
                    val uniform = token.text !in storageBuffers
                    val explicit = if (cursor.take(">")) layout else ""
                    buffers.add(BufferUse(type, uniform, explicit, namespace, uniform && hasPushConstant(tokens, i)))
                }
            }
        }
    }

    private fun initializerType(tokens: List<CodeToken>, opening: Int): String? {
        var name = opening - 2
        while (tokens.getOrNull(name)?.text == "]") {
            if (tokens.getOrNull(name - 2)?.text != "[") return null
            name -= 3
        }
        val previous = tokens.getOrNull(name - 1)?.text ?: return null
        val type = if (previous == ":") tokens[name].text else previous
        return type.takeIf { it.isAsciiIdentifier() && it != "let" && it != "var" }
    }

    private fun hasPushConstant(tokens: List<CodeToken>, start: Int): Boolean {
        for (i in start - 1 downTo 0) {
            when (tokens[i].text) {
                ";", "{", "}" -> return false
                "push_constant" -> return true
            }
        }
        return false
    }

    private class Cursor(val tokens: List<CodeToken>) {
        var index = 0
        private val word get() = tokens.getOrNull(index)?.text

        fun take(value: String): Boolean {
            if (word != value) return false
            index++
            return true
        }

        fun identifier(): String? {
            val name = word?.takeIf { it.isAsciiIdentifier() } ?: return null
            index++
            return name
        }

        fun qualifiedName(): String? {
            var name = identifier() ?: return null
            while (word == ":" && tokens.getOrNull(index + 1)?.text == ":") {
                index += 2
                name = qualify(name, identifier() ?: return null)
            }
            return name
        }

        var decorated = false
            private set

        fun members(): List<Member>? {
            decorated = false
            val members = mutableListOf<Member>()
            while (!take("}")) {
                val first = tokens.getOrNull(index) ?: return null
                if (first.type === SlangLexer.DIRECTIVE) return null
                if (take("[")) {
                    if (!take("[") || !take("vk") || !take(":") || !take(":") || !take("offset") || !take("(")) return null
                    if (word?.toIntOrNull() == null) return null
                    index++
                    if (!take(")") || !take("]") || !take("]")) return null
                    decorated = true
                }
                if (word in visibility) index++
                val type = type() ?: return null
                val name = tokens.getOrNull(index) ?: return null
                identifier() ?: return null
                val dimensions = dimensions() ?: return null
                if (!take(";")) return null
                members.add(Member(
                    type.copy(dimensions = dimensions + type.dimensions), name.start,
                    TextRange(first.start, tokens[index - 1].end), isPaddingName(name.text),
                ))
            }
            return members.takeIf { it.isNotEmpty() }
        }

        fun type(): MemberType? {
            if (word == "unorm" || word == "snorm") index++
            val major = when {
                take("row_major") -> true
                take("column_major") -> false
                else -> null
            }
            var name = qualifiedName() ?: return null
            var shape = ""
            if (name == "vector" || name == "matrix") {
                val matrix = name == "matrix"
                if (!take("<")) return null
                name = qualifiedName() ?: return null
                if (!take(",")) return null
                shape = (count() ?: return null).toString()
                if (matrix) {
                    if (!take(",")) return null
                    shape += "x" + (count() ?: return null)
                }
                if (!take(">")) return null
            }
            return MemberType(name, dimensions() ?: return null, major, shape)
        }

        private fun count(): Int? {
            val count = word?.trimEnd('u', 'U')?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            index++
            return count
        }

        fun dimensions(): List<Int>? {
            if (word != "[") return emptyList()
            val dimensions = mutableListOf<Int>()
            while (take("[")) {
                dimensions.add(count() ?: return null)
                if (!take("]")) return null
            }
            return dimensions
        }
    }
}

private val visibility = setOf("public", "private", "internal")
private val declarationKeywords = setOf("struct", "class", "interface", "namespace", "enum", "cbuffer")
private val storageBuffers = setOf(
    "StructuredBuffer", "RWStructuredBuffer", "RasterizerOrderedStructuredBuffer",
    "AppendStructuredBuffer", "ConsumeStructuredBuffer",
)
