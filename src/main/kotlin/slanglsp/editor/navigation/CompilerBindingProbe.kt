package slanglsp.editor.navigation

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletionException
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.CodePointLocations
import slanglsp.analysis.ProjectSourceRevision
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.projectSourceRevision
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.compiler.isStandaloneSlangSource
import slanglsp.language.ModuleDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.sourceTokens
import slanglsp.settings.project.ProjectSettings
import slanglsp.settings.project.SourceAnalysisSettings

/** Uses the stock compiler's declaration-specific warnings when slangd cannot resolve a use. */
internal class CompilerBindingProbe private constructor(
    private val project: Project,
    private val sources: Map<VirtualFile, String>,
    private val snapshot: Snapshot,
) {
    data class Site(val file: VirtualFile, val offset: Int)

    class Snapshot(project: Project) {
        private val revision: ProjectSourceRevision = projectSourceRevision(project)
        val settings: SourceAnalysisSettings = ProjectSettings.getInstance(project).sourceAnalysisSettings()

        fun isCurrent(project: Project): Boolean =
            !project.isDisposed && ProjectTrust.isTrusted(project) &&
                settings === ProjectSettings.getInstance(project).sourceAnalysisSettings() &&
                revision == projectSourceRevision(project)
    }

    private val settings: SourceAnalysisSettings get() = snapshot.settings

    fun filesWithName(name: String): Set<VirtualFile> {
        val identifier = Regex("""\b${Regex.escape(name)}\b""")
        return sources.asSequence().filter { (_, text) ->
            text.contains(name) && identifier.containsMatchIn(text)
        }.mapTo(linkedSetOf()) { it.key }
    }

    /** A dotted entry filename cannot be named by a dotted import (dots map to directories).
     * Exclude quoted imports, textual inclusion and multi-file modules before limiting verification.
     * Keep all sources in the compiler overlay so the entry's own imports still resolve. */
    fun isolatedEntry(file: VirtualFile): Boolean {
        val text = sources[file] ?: return false
        val stem = file.name.removeSuffix(".slang")
        if (!stem.endsWith(".entry") || settings.predefinedMacros.any { !it.isNullOrBlank() } ||
            sourceTokens(text).any { it.text in setOf("module", "implementing", "__include", "__file_decl") }
        ) return false
        return sources.none { (other, content) ->
            ProgressManager.checkCanceled()
            other != file && (content.contains(stem, ignoreCase = true) || indirectLookup.containsMatchIn(content))
        }
    }

    private fun compilationUnit(file: VirtualFile): VirtualFile? {
        val header = ModuleDirectives.header(sources[file] ?: return null)
        if (header == null || header.primary) return file
        // An implementing file is only valid inside its owning module. Keep its markers and
        // diagnostics in the fragment, but compile the primary that actually includes it.
        return sources.keys.singleOrNull { candidate ->
            candidate.parent == file.parent && candidate.name in ModuleDirectives.sourceFileNames(header.name) &&
                ModuleDirectives.header(sourceTokens(sources.getValue(candidate)).dropWhile {
                    it.text != "module" && it.text != "implementing" && it.text != ";"
                }.iterator()) == ModuleDirectives.Header(true, header.name) &&
                ModuleDirectives.includeFileNames(sources.getValue(candidate))?.any { file.name in it } == true
        }
    }

    fun declarationStarts(candidates: Collection<Site>): Map<Site, Int> = buildMap {
        for ((file, sites) in candidates.groupBy(Site::file)) {
            val text = sources[file] ?: continue
            val scanner = FunctionRedeclarations.Scanner(FunctionRedeclarations.tokenize(text), captureParameterStarts = true)
            val starts = scanner.bindingDeclarationStarts(sites.mapTo(hashSetOf(), Site::offset))
            for (site in sites) {
                starts[site.offset]?.let { put(site, it) }
            }
        }
    }

    /** Positions in the result refer to the unmarked snapshot, after any supplied replacements. */
    fun bindings(
        name: String,
        declarations: Map<Site, Int>,
        checkedFiles: Set<VirtualFile>,
        edits: Map<VirtualFile, List<Int>> = emptyMap(),
        replacement: String = name,
    ): Map<Site, Set<Site>>? =
        checkedBindings(name, declarations, checkedFiles, edits, replacement)?.bindings

    private data class CompiledBindings(
        val bindings: Map<Site, Set<Site>>,
        val inputs: CompilerBindingCache.Inputs?,
    )

    private fun checkedBindings(
        name: String,
        declarations: Map<Site, Int>,
        checkedFiles: Set<VirtualFile>,
        edits: Map<VirtualFile, List<Int>>,
        replacement: String,
        cacheSite: Site? = null,
    ): CompiledBindings? {
        if (declarations.isEmpty() || declarations.size > MAX_MARKERS || checkedFiles.isEmpty() || !isCurrent()) return null

        return try {
            AnalysisDeadline.open().use {
                compile(name, declarations, checkedFiles, edits, replacement, cacheSite)?.takeIf { isCurrent() }
            }
        } catch (_: IOException) {
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: CompletionException) {
            null
        }
    }

    private fun compile(
        name: String,
        declarations: Map<Site, Int>,
        checkedFiles: Set<VirtualFile>,
        edits: Map<VirtualFile, List<Int>>,
        replacement: String,
        cacheSite: Site?,
    ): CompiledBindings? {
        val prefix = "jbBinding" + UUID.randomUUID().toString().replace("-", "")
        val markedName = if (edits.isEmpty()) name else replacement
        val targets = declarations.keys.toList()
        val marks = targets.withIndex().groupBy { it.value.file }
        val paths = sources.keys.associateWith { it.toNioPath().toAbsolutePath().normalize() }
        val executable = Compiler.executable(project, settings)
        val toolchain = cacheSite?.let { CompilerBindingCache.Toolchain.observe(executable) }
        val workspace = Compiler.workspaceSearchPaths(project, settings)
        val marked = sources.mapValues { (file, text) ->
            ProgressManager.checkCanceled()
            val changes = edits[file].orEmpty()
            if (changes.any { !text.regionMatches(it, name, 0, name.length) }) return null
            val delta = replacement.length - name.length
            val inserts = marks[file].orEmpty().map { (index, site) ->
                val start = declarations.getValue(site)
                Insertion(start + changes.count { it < start } * delta, """[deprecated("$prefix$index")] """)
            }.sortedBy(Insertion::offset)
            // Multiple identifiers in one declaration cannot be distinguished by a shared attribute.
            if (inserts.zipWithNext().any { (left, right) -> left.offset == right.offset }) return null
            MarkedSource(text, changes, name, replacement, inserts)
        }

        val temp = FileUtil.createTempDirectory("slang-bindings-", null)
        try {
            val scratch = temp.toPath().toRealPath()
            val stagedSources = marked.entries.associate { (file, source) -> paths.getValue(file) to source.text }
            val overlay = CompilerSourceOverlay(scratch, stagedSources)
            val originals = paths.entries.associate { (file, path) -> path to file }
            val includes = overlay.includePathsForBuild()

            fun readBindings(output: ProcessOutput, result: MutableMap<Site, MutableSet<Site>>): Boolean {
                if (output.exitCode != 0) return false

                for (diagnostic in output.stderr.lineSequence() + output.stdout.lineSequence()) {
                    if (!diagnostic.startsWith("E31200\tspan\t") || prefix !in diagnostic) continue
                    val fields = diagnostic.split('\t', limit = 8)
                    val target = fields.getOrNull(7)?.substringAfterLast(prefix)?.toIntOrNull()?.let(targets::getOrNull)
                        ?: return false
                    val reported = try {
                        Path.of(fields[2]).toAbsolutePath().normalize()
                    } catch (_: InvalidPathException) {
                        return false
                    }
                    val original = overlay.original(reported) ?: return false
                    val source = originals[original] ?: return false
                    val line = fields[3].toIntOrNull() ?: return false
                    val column = fields[4].toIntOrNull() ?: return false
                    if (fields[5].toIntOrNull() != line || fields[6].toIntOrNull() != column + markedName.length) return false

                    val offset = marked.getValue(source).offset(line, column, markedName) ?: return false
                    result.getOrPut(Site(source, offset), ::linkedSetOf).add(target)
                }
                return true
            }

            val result = mutableMapOf<Site, MutableSet<Site>>()
            for (file in checkedFiles.mapTo(linkedSetOf()) { compilationUnit(it) ?: return null }) {
                ProgressManager.checkCanceled()
                val path = paths[file] ?: return null
                val input = overlay.staged(path)
                val search = Compiler.searchPaths(project, path, settings, workspace)
                val compiler = Compiler.forExecutable(project, executable, search, settings)
                val includePaths = includes(compiler.searchPaths)

                fun run(bindings: MutableMap<Site, MutableSet<Site>>, vararg options: String): Boolean {
                    val command = compiler.command(input.parent, includePaths).withParameters(
                        "-enable-machine-readable-diagnostics", *options, input.toString(),
                    )
                    return readBindings(Compiler.run(command, null, AnalysisDeadline.remainingMillis()), bindings)
                }

                if (toolchain != null && cacheSite.file == file) {
                    // A serialized module supplies the depfile. If it cannot prove this use,
                    // keep the normal no-codegen path (e.g. for an implementation source).
                    val depfile = scratch.resolve("bindings.d")
                    val started = FileTime.from(Instant.now())
                    val module = mutableMapOf<Site, MutableSet<Site>>()
                    val success = run(module, "-depfile", depfile.toString(), "-o", scratch.resolve("bindings.slang-module").toString())
                    if (success && module[cacheSite]?.size == 1) {
                        val dependencies = observeDependencies(
                            depfile, input, overlay, started, compiler.searchPaths, originals,
                        )
                        val inputs = dependencies?.takeIf { toolchain.isCurrent() }
                            ?.let { CompilerBindingCache.Inputs(toolchain, it) }
                        return CompiledBindings(module, inputs)
                    }
                }

                if (!run(result, "-no-codegen")) return null
            }
            return CompiledBindings(result, null)
        } finally {
            FileUtil.delete(temp)
        }
    }

    private fun observeDependencies(
        depfile: Path,
        input: Path,
        overlay: CompilerSourceOverlay,
        started: FileTime,
        searchPaths: List<Path>,
        originals: Map<Path, VirtualFile>,
    ): ExternalConformanceInputs? {
        val dependencies = try {
            CompilerSourceOverlay.dependencies(depfile, input.parent)
        } catch (_: IOException) {
            return null
        } catch (_: InvalidPathException) {
            return null
        }
        if (input !in dependencies) return null

        val staged = dependencies.mapNotNull(overlay::original)
        val external = dependencies.filterTo(linkedSetOf()) { overlay.original(it) == null }
        if (ExternalConformanceInputs.hasUnsaved(external)) return null

        val lookupDirectories = buildSet {
            addAll(searchPaths)
            staged.mapTo(this, Path::getParent)
            external.mapTo(this, Path::getParent)
        }
        return ExternalConformanceInputs.Capture(
            { path -> sources.getValue(originals.getValue(path)) }, settings.predefinedMacros,
        ).inputs(external, lookupDirectories, started, staged)?.takeIf(ExternalConformanceInputs::hasReliableFileRevisions)
    }

    private fun isCurrent(): Boolean = runReadActionBlocking { snapshot.isCurrent(project) }

    private data class Insertion(val offset: Int, val text: String)

    private class MarkedSource(
        source: String,
        changes: List<Int>,
        name: String,
        replacement: String,
        insertions: List<Insertion>,
    ) {
        private val spans = mutableListOf<IntRange>()
        val text: String

        init {
            val renamed = if (changes.isEmpty()) source else {
                val result = StringBuilder(source.length)
                result.append(source, 0, changes.first())
                for ((index, offset) in changes.withIndex()) {
                    result.append(replacement)
                    val next = changes.getOrElse(index + 1) { source.length }
                    result.append(source, offset + name.length, next)
                }
                result.toString()
            }
            text = if (insertions.isEmpty()) renamed else {
                val result = StringBuilder(renamed.length)
                result.append(renamed, 0, insertions.first().offset)
                for ((index, insertion) in insertions.withIndex()) {
                    val start = result.length
                    result.append(insertion.text)
                    spans.add(start until result.length)
                    val next = insertions.getOrNull(index + 1)?.offset ?: renamed.length
                    result.append(renamed, insertion.offset, next)
                }
                result.toString()
            }
        }

        private val locations by lazy(LazyThreadSafetyMode.NONE) { CodePointLocations(DocumentImpl(text), text) }

        fun offset(line: Int, column: Int, name: String): Int? {
            val offset = locations.strictOffset(line, column) ?: return null
            if (spans.any { offset in it } || !text.regionMatches(offset, name, 0, name.length)) return null
            return offset - spans.sumOf { if (it.last < offset) it.last - it.first + 1 else 0 }
        }
    }

    companion object {
        /** A private instance field cannot capture names in unrelated modules. In particular,
         * an `implementing` fragment containing the proposed spelling is not a compilation unit. */
        fun privateField(project: Project, target: Site, text: CharSequence): CompilerBindingProbe? {
            if (!isStandaloneSlangSource(target.file, text)) return null
            val tokens = sourceTokens(text).takeWhile { it.start <= target.offset }.toList()
            val name = tokens.lastIndex
            if (name < 3 || tokens[name].start != target.offset || tokens[name - 1].type !== SlangLexer.BUILTIN_TYPE ||
                tokens[name - 2].text != "private" || tokens[name - 3].text !in setOf("{", ";", "}")
            ) return null

            var depth = 0
            for (index in name - 3 downTo 0) {
                ProgressManager.checkCanceled()
                when (tokens[index].type) {
                    SlangLexer.RBRACE -> depth++
                    SlangLexer.LBRACE -> {
                        if (depth == 0) {
                            if (tokens.getOrNull(index - 2)?.text != "struct") return null
                            return runReadActionBlocking {
                                if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@runReadActionBlocking null
                                val snapshot = Snapshot(project)
                                if (snapshot.settings.predefinedMacros.any { !it.isNullOrBlank() }) return@runReadActionBlocking null
                                CompilerBindingProbe(project, mapOf(target.file to text.toString()), snapshot)
                            }
                        }
                        depth--
                    }
                }
            }
            return null
        }

        /** The common null declaration-site reply stays on the normal document-symbol path. */
        fun resolveUse(project: Project, source: Site, text: CharSequence, name: String): Site? {
            if (project.isDisposed || text.length > MAX_CHARACTERS) return null
            val cache = project.service<CompilerBindingCache>()
            val key = CompilerBindingCache.Key(source.file, name)
            cache.find(key, source.offset, text)?.let { return it }

            val scanner = FunctionRedeclarations.Scanner(FunctionRedeclarations.tokenize(text), captureParameterStarts = true)
            if (source.offset in scanner.bindingDeclarationStarts(setOf(source.offset))) return null

            val probe = capture(project) ?: return null
            if (probe.sources[source.file] != text.toString()) return null
            val candidates = buildList {
                for ((file, content) in probe.sources) {
                    for (offset in UsageCandidates.find(content, name)) {
                        add(Site(file, offset))
                    }
                }
            }
            val marks = probe.declarationStarts(candidates)
            val compiled = probe.checkedBindings(name, marks, setOf(source.file), emptyMap(), name, cacheSite = source)
                ?: return null
            compiled.inputs?.let { cache.remember(key, probe.snapshot, it, compiled.bindings) }
            return compiled.bindings[source]?.singleOrNull()
        }

        fun capture(project: Project): CompilerBindingProbe? = runReadActionBlocking {
            if (project.isDisposed || !ProjectTrust.isTrusted(project)) return@runReadActionBlocking null
            val files = IndexedSourceFiles.inProject(project)
            if (files.size > MAX_FILES) return@runReadActionBlocking null

            val documents = FileDocumentManager.getInstance()
            var remaining = MAX_CHARACTERS
            val sources = buildMap {
                for (file in files) {
                    ProgressManager.checkCanceled()
                    if (!file.isInLocalFileSystem || file.canonicalPath != file.path) return@runReadActionBlocking null
                    val document = documents.getDocument(file) ?: return@runReadActionBlocking null
                    remaining -= document.textLength
                    if (remaining < 0) return@runReadActionBlocking null
                    val text = document.text
                    if ('\r' in text || text.startsWith('\uFEFF') || sourceRemapping.containsMatchIn(text)) {
                        return@runReadActionBlocking null
                    }
                    put(file, text)
                }
            }
            CompilerBindingProbe(project, sources, Snapshot(project))
        }

        private const val MAX_FILES = 256
        private const val MAX_CHARACTERS = 4 * 1024 * 1024
        private const val MAX_MARKERS = 32
        private val sourceRemapping = Regex("""(?m)^\s*#\s*(?:line\b|\d)""")
        private val indirectLookup = Regex("""(?m)^\s*#\s*include\b""")
    }
}
