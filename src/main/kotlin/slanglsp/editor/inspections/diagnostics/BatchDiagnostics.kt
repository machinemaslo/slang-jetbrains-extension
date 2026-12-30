package slanglsp.editor.inspections.diagnostics

import com.intellij.analysis.AnalysisScope
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import slanglsp.SlangBundle
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.AnalysisTiming
import slanglsp.analysis.ModuleSourceSnapshots
import slanglsp.analysis.ModuleSourceSnapshots.Source
import slanglsp.analysis.ProjectSourceRevision
import slanglsp.analysis.forEachUnsavedProjectSource
import slanglsp.analysis.projectSourceRevision
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.discovery.ExecutableLocator
import slanglsp.language.ModuleDirectives
import slanglsp.server.ServerSettings
import slanglsp.settings.ExternalSlangSettings
import slanglsp.settings.project.ProjectSettings

/**
 * Explicit, bounded batch validation. Slangd's unversioned, change-only push diagnostics cannot establish completion
 * for a clean/unchanged file. Use its sibling compiler.
 */
internal object BatchDiagnostics {
    private const val TIMEOUT_MILLIS = 10000
    private const val MAX_COMPILER_BYTES_TO_HASH = 2 * 1024 * 1024

    @JvmOverloads
    @Throws(Exception::class)
    fun check(
        input: BatchDiagnosticsAnnotator.Input,
        timeoutMillis: Int = TIMEOUT_MILLIS,
        run: Run? = null,
        ownership: Ownership? = null,
        reuseRecent: Boolean = false,
    ): List<BatchDiagnosticsAnnotator.Problem> {
        val project = input.file.project
        val settings = input.settings.sourceAnalysisSettings()
        val header = ModuleDirectives.header(input.text)
        val implementing = header?.primary == false
        val activeRun = run?.takeIf { implementing || it.stagePrimaryModules }
        val compiler = if (activeRun != null) {
            Compiler.forExecutable(project, activeRun.compilerPath(input), input.searchPaths, settings)
        } else {
            Compiler.forProject(project, input.path, settings, input.searchPaths)
        }
        val retries = if (reuseRecent && activeRun == null) project.service<DiagnosticRetries>() else null
        val executable = compiler.executable.takeIf { activeRun != null || retries != null }?.let(ExecutableRevision::read)
            ?.takeIf(ExecutableRevision::reusable)
        if (header != null && (implementing || activeRun != null && "__include" in input.text)) {
            val module = moduleFor(input, header, activeRun)
            if (module != null && (implementing || module.sources.size > 1)) {
                return checkModule(
                    compiler, input, module, timeoutMillis, activeRun?.results ?: retries?.results, executable, ownership,
                )
            }
            if (implementing) {
                throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
            }
        }

        val command = compiler.command(input.path.parent)
            .withParameters("-enable-machine-readable-diagnostics", "-no-codegen", "--", "-")
        fun compile(timeout: Int): List<BatchDiagnosticsAnnotator.Problem> =
            AnalysisTiming.start("compiler execution", input.path.toString()).use {
                collectProblems(command, input.text, timeout)
        }

        if (retries == null || executable == null) return compile(timeoutMillis)
        val digest = DiagnosticInputs.sourceDigest(input.text) ?: return compile(timeoutMillis)
        val includes = Hashed(compiler.searchPaths)
        val source = DiagnosticRetries.SourceKey(input.path, digest, includes, compiler.macros)

        fun checkStandalone(retry: Boolean): List<BatchDiagnosticsAnnotator.Problem> {
            val observations = retries.observations(source, input.text) ?: return compile(AnalysisDeadline.remainingMillis())
            val key = compilationKey(input, input.path, false, executable, compiler, includes, observations)
            try {
                return retries.results.check(key, { checkInputs(input, key, observations) }) {
                    ModuleOutput(compile(AnalysisDeadline.remainingMillis()))
                }.problems
            } catch (changed: StaleDiskInputs) {
                retries.invalidate(source, observations)
                if (!retry) throw changed
                return checkStandalone(retry = false)
            }
        }
        AnalysisDeadline.open(timeoutMillis.milliseconds).use {
            return checkStandalone(retry = true)
        }
    }

    internal fun moduleFor(
        input: BatchDiagnosticsAnnotator.Input,
        header: ModuleDirectives.Header,
        run: Run?,
    ): PreparedModule? = runReadActionBlocking {
        if (!input.file.isValid || input.document.modificationStamp != input.stamp) {
            throw IOException(SlangBundle.message("inspection.batch.changed"))
        }
        val origin = Source(input.file, input.document, input.text, input.stamp)
        val paths = input.settings.sourceAnalysisSettings().additionalIncludePaths
        if (run != null) {
            run.module(origin, header, paths)
        } else {
            ModuleSourceSnapshots.collect(origin, header, paths)?.let { PreparedModule(it.values) }
        }
    }

    private class ModuleDiscovery(
        val project: Project,
        val revision: ProjectSourceRevision,
        val includePaths: List<String?>,
        val discovery: ModuleSourceSnapshots.Discovery<PreparedModule>,
    )

    class PreparedModule(snapshots: Collection<Source>, private val inventories: ModuleInventories = ModuleInventories()) {
        val sources = snapshots.associateBy { it.file.virtualFile.toNioPath().toAbsolutePath().normalize() }
        val root: Path = sources.keys.first()
        val singleFileSystem = sources.keys.all { it.root == root.root }
        private val sourceDirectories = sources.keys.map(Path::getParent).distinct()
        val owners by lazy { sources.entries.associateBy { (path, _) -> path.toString() } }
        val stagedSources by lazy { DiagnosticInputs.StagedSources(sources.mapValues { (_, source) -> source.text }) }
        private val inventoryKeys = ArrayDeque<ModuleInventories.Key>()
        @Volatile private var validated: ProjectSourceRevision? = null

        fun includes(searchPaths: List<Path>): Hashed<List<Path>> =
            inventories.includes(sourceDirectories, searchPaths)

        @Synchronized
        fun observations(includes: List<Path>, macros: List<String>, reuse: Boolean = true): DiagnosticInputs? {
            ProgressManager.checkCanceled()
            val keys = inventoryKeys.iterator()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = inventories[key]
                if (entry == null) {
                    keys.remove()
                } else if (reuse && entry.macros == macros && entry.inputs.accepts(includes)) {
                    keys.remove()
                    inventoryKeys.addFirst(key)
                    return entry.inputs
                }
            }

            val inputs = DiagnosticInputs.capture(
                stagedSources, root.parent, includes, macros, watch = inventories.watches::share,
            ) ?: return null
            inventories.remember(ModuleInventories.Entry(macros, inputs))?.let { key ->
                inventoryKeys.addFirst(key)
                if (inventoryKeys.size > 4) inventories.remove(inventoryKeys.removeLast())
            }
            return inputs
        }

        @Synchronized
        fun invalidate(observations: DiagnosticInputs) {
            val keys = inventoryKeys.iterator()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = inventories[key]
                if (entry == null || entry.inputs === observations) {
                    keys.remove()
                    inventories.remove(key)
                }
            }
        }

        // Call under read access, including on the way out of a cached compiler result.
        fun checkCurrent(project: Project) {
            ProgressManager.checkCanceled()
            val revision = projectSourceRevision(project)
            if (validated != revision) {
                if (!sources.values.all(Source::isCurrent)) {
                    throw IOException(SlangBundle.message("inspection.batch.changed"))
                }
                validated = revision
            }
        }
    }

    data class CompilationKey(
        val root: Path,
        val module: Boolean,
        val sourceDigests: Hashed<Map<Path, String>>,
        val rootsRevision: Long,
        val executable: ExecutableRevision,
        val includes: Hashed<List<Path>>,
        val macros: List<String>,
        val disk: Hashed<DiagnosticInputs.DiskKey>,
    ) {
        val exclusiveBytes: Long get() = 512L + 2L * (root.toString().length + executable.path.toString().length) +
            includes.value.sumOf { 64L + 2L * it.toString().length } +
            macros.sumOf { 48L + 2L * it.length } +
            sourceDigests.value.keys.sumOf { 192L + 2L * it.toString().length } + disk.value.exclusiveBytes
    }

    data class ExecutableRevision(val path: Path, val version: DiagnosticInputs.FileRevision, val digest: String?) {
        val reusable: Boolean get() = version.version.canReuseBytes || digest != null

        companion object {
            fun read(path: Path): ExecutableRevision {
                val revision = try {
                    DiagnosticInputs.FileRevision.read(path)
                } catch (failure: IOException) {
                    throw IOException(SlangBundle.message("compiler.executable.not.found", path), failure)
                }
                if (revision == null || !Files.isExecutable(path)) {
                    throw IOException(SlangBundle.message("compiler.executable.not.found", path))
                }
                val digest = if (revision.version.canReuseBytes) null else revision.contentDigest(path, MAX_COMPILER_BYTES_TO_HASH)
                return ExecutableRevision(path, revision, digest)
            }
        }
    }

    class Ownership(val scope: AnalysisScope, val isInspected: (PsiFile) -> Boolean)

    class ModuleOutput(
        val problems: List<BatchDiagnosticsAnnotator.Problem>,
        val activeSources: Set<Path> = emptySet(),
        val hasErrors: Boolean = problems.any { it.severity === HighlightSeverity.ERROR },
    ) {
        private class Routing(val scope: AnalysisScope, val revision: ProjectSourceRevision, val problems: RoutedProblems)

        private var routing: Routing? = null

        fun forFile(project: Project, source: Path, scope: AnalysisScope, ownerOf: (String) -> Path?): List<BatchDiagnosticsAnnotator.Problem> {
            if (problems.isEmpty()) return problems

            val revision = projectSourceRevision(project)
            val routed = synchronized(this) {
                routing?.takeIf { it.scope === scope && it.revision == revision }?.problems
                    ?: RoutedProblems(problems, ownerOf).also { routing = Routing(scope, revision, it) }
            }
            return routed.forFile(source)
        }
    }

    private class RoutedProblems(problems: List<BatchDiagnosticsAnnotator.Problem>, ownerOf: (String) -> Path?) {
        private val owned = mutableMapOf<Path, MutableList<IndexedValue<BatchDiagnosticsAnnotator.Problem>>>()
        private val shared = mutableListOf<IndexedValue<BatchDiagnosticsAnnotator.Problem>>()
        private val sharedProblems: List<BatchDiagnosticsAnnotator.Problem>

        init {
            val owners = mutableMapOf<String, Path?>()
            for ((index, problem) in problems.withIndex()) {
                ProgressManager.checkCanceled()
                if (problem.file !in owners) {
                    owners[problem.file] = ownerOf(problem.file)
                }
                val owner = owners[problem.file]
                val destination = if (owner == null) shared else owned.getOrPut(owner, ::mutableListOf)
                destination.add(IndexedValue(index, problem))
            }
            sharedProblems = if (owned.isEmpty()) problems else shared.map { (_, problem) -> problem }
        }

        fun forFile(source: Path): List<BatchDiagnosticsAnnotator.Problem> {
            val local = owned[source] ?: return sharedProblems
            // Merge only the diagnostics this file will display, in compiler order.
            return buildList(local.size + shared.size) {
                var next = 0
                for ((index, problem) in local) {
                    ProgressManager.checkCanceled()
                    while (next < shared.size && shared[next].index < index) {
                        add(shared[next++].value)
                    }
                    add(problem)
                }
                while (next < shared.size) {
                    add(shared[next++].value)
                }
            }
        }
    }

    /** Owned by one inspection context or tool call, so a later run checks the module again. */
    class Run(internal val stagePrimaryModules: Boolean = true) {
        private data class SelectionKey(
            val project: Project,
            val diskRevision: Long,
            val serverRevision: Long,
            val configuredDirectory: String,
            val defaultDirectory: String,
            val sourceOrder: List<ExecutableLocator.Source>,
            val useVcpkg: Boolean,
        )

        private data class Selection(val key: SelectionKey, val server: Path)

        val results = DiagnosticResults(16L * 1024 * 1024, 256)
        private val watches = DiagnosticWatches()
        private var discovery: ModuleDiscovery? = null
        private var selection: Selection? = null

        fun compilerPath(input: BatchDiagnosticsAnnotator.Input): Path {
            ProgressManager.checkCanceled()
            return Compiler.siblingCompiler(selectServer(input))
        }

        @Synchronized
        private fun selectServer(input: BatchDiagnosticsAnnotator.Input): Path {
            val project = input.file.project
            val settings = input.settings
            val key = SelectionKey(
                project, VirtualFileManager.getInstance().modificationCount, ServerSettings.analysisGeneration(project),
                settings.explicitSlangdLocation, ExternalSlangSettings.getInstance().directory, settings.serverSourceOrder,
                settings.useLocalVcpkgSlangd,
            )
            selection?.takeIf { it.key == key && ExecutableLocator.isExecutable(it.server) }?.let { return it.server }

            val server = AnalysisTiming.start("compiler discovery", input.path.toString()).use {
                Compiler.locateServer(project, settings.sourceAnalysisSettings())
            }
            selection = Selection(key, server)
            return server
        }

        fun module(origin: Source, header: ModuleDirectives.Header, paths: List<String?>): PreparedModule? {
            val snapshot = discovery(origin.file.project, paths)
            return snapshot.discovery.collect(origin, header)
        }

        @Synchronized
        private fun discovery(project: Project, paths: List<String?>): ModuleDiscovery {
            val revision = projectSourceRevision(project)
            discovery?.takeIf { it.project === project && it.revision == revision && it.includePaths == paths }?.let {
                return it
            }

            // Unsaved changes can affect module membership before PSI has been committed.
            val unsaved = buildSet {
                forEachUnsavedProjectSource(ProjectFileIndex.getInstance(project)) { file, _ -> add(file) }
            }
            val includePaths = paths.toList()
            val inventories = ModuleInventories(watches)
            val modules = ModuleSourceSnapshots.Discovery(project, includePaths, unsaved) { PreparedModule(it.values, inventories) }
            return ModuleDiscovery(project, revision, includePaths, modules).also { discovery = it }
        }
    }

    private class StaleDiskInputs : IOException(SlangBundle.message("inspection.batch.changed"))

    private data class CheckedModule(
        val output: ModuleOutput,
        val includes: Hashed<List<Path>>,
        val canonical: CanonicalIncludes? = null,
    )

    private class CanonicalIncludes(val order: Hashed<List<Path>>, private val observations: DiagnosticInputs) {
        fun resolve(ordered: Hashed<List<Path>>): Hashed<List<Path>> =
            if (ordered == order || observations.accepts(ordered.value)) order else ordered
    }

    private fun checkModule(
        compiler: Compiler,
        input: BatchDiagnosticsAnnotator.Input,
        module: PreparedModule,
        timeoutMillis: Int,
        results: DiagnosticResults?,
        executable: ExecutableRevision?,
        ownership: Ownership?,
    ): List<BatchDiagnosticsAnnotator.Problem> {
        val root = module.root
        val project = input.file.project
        val source = input.path.toAbsolutePath().normalize()
        if (!module.singleFileSystem) {
            throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
        }
        val original = module.includes(compiler.searchPaths)
        val canonical = executable?.let { it to module.includes(searchPaths(input, root)) }

        fun checkModuleInputs(retry: Boolean): CheckedModule {
            val observations = canonical?.let { module.observations(original.value, compiler.macros, reuse = retry) }
            if (observations == null) {
                val output = compileModule(compiler, project, module, original.value, AnalysisDeadline.remainingMillis())
                return CheckedModule(output, original)
            }
            // The observations were captured for the original order or already checked against it.
            val (compilerRevision, canonicalOrder) = canonical
            val verifiedCanonical = canonicalOrder.takeIf { it == original || observations.accepts(it.value) }
                ?.let { CanonicalIncludes(it, observations) }
            val includes = verifiedCanonical?.order ?: original
            val key = compilationKey(input, root, true, compilerRevision, compiler, includes, observations)
            try {
                val output = checkNotNull(results).check(key, { checkInputs(input, key, observations) }) {
                    compileModule(compiler, project, module, includes.value, AnalysisDeadline.remainingMillis())
                }
                return CheckedModule(output, includes, verifiedCanonical)
            } catch (changed: StaleDiskInputs) {
                module.invalidate(observations)
                if (!retry) throw changed
                return checkModuleInputs(retry = false)
            }
        }
        val (output, includes, verifiedCanonical) = AnalysisDeadline.open(timeoutMillis.milliseconds).use {
            checkModuleInputs(retry = true)
        }
        return runReadActionBlocking {
            module.checkCurrent(project)
            if (!output.hasErrors && source != root && source !in output.activeSources) {
                throw IOException(SlangBundle.message("inspection.batch.module.unresolved"))
            }
            if (ownership == null) return@runReadActionBlocking output.problems

            val matchingDirectories = mutableMapOf<Path, Boolean>()
            output.forFile(project, source, ownership.scope) { reportedFile ->
                val (path, owner) = module.owners[reportedFile] ?: return@forFile null
                if (!ownership.isInspected(owner.file)) return@forFile null

                // Another inspected file can own this diagnostic only if it will run the same command.
                val matches = matchingDirectories.getOrPut(path.parent) {
                    val ordered = module.includes(searchPaths(input, path))
                    (verifiedCanonical?.resolve(ordered) ?: ordered) == includes
                }
                path.takeIf { matches }
            }
        }
    }

    private fun searchPaths(input: BatchDiagnosticsAnnotator.Input, source: Path): List<Path> {
        val project = input.file.project
        return Compiler.resolveSearchPaths(project, Compiler.searchPaths(project, source, input.settings.sourceAnalysisSettings()))
    }

    private fun compilationKey(
        input: BatchDiagnosticsAnnotator.Input,
        root: Path,
        module: Boolean,
        executable: ExecutableRevision,
        compiler: Compiler,
        includes: Hashed<List<Path>>,
        observations: DiagnosticInputs,
    ): CompilationKey =
        CompilationKey(
            root, module, observations.sourceDigests, rootsRevision(input.file.project),
            executable, includes, compiler.macros, observations.disk.key,
        )

    private fun checkInputs(
        input: BatchDiagnosticsAnnotator.Input,
        key: CompilationKey,
        observations: DiagnosticInputs,
    ) {
        ProgressManager.checkCanceled()
        if (ExecutableRevision.read(key.executable.path) != key.executable) throw ProcessCanceledException()
        val project = input.file.project
        val file = input.file.virtualFile
        if (file == null || !file.isValid || file.toNioPath() != input.path ||
            input.document.modificationStamp != input.stamp || rootsRevision(project) != key.rootsRevision ||
            input.settings != ProjectSettings.getInstance(project).state) {
            throw IOException(SlangBundle.message("inspection.batch.changed"))
        }
        if (!observations.isCurrent()) throw StaleDiskInputs()
    }

    private fun rootsRevision(project: Project): Long = ProjectRootModificationTracker.getInstance(project).modificationCount

    private fun compileModule(
        compiler: Compiler,
        project: Project,
        module: PreparedModule,
        includes: List<Path>,
        timeoutMillis: Int,
    ): ModuleOutput {
        val root = module.root
        val temp = FileUtil.createTempDirectory("slang-module-", null)
        try {
            val scratch = temp.toPath().toRealPath()
            val overlay = CompilerSourceOverlay(scratch.resolve("sources"), module.stagedSources.texts)

            // A compiled module is front-end output. Its depfile proves the implementation
            // was active and that the compiler saw the staged editor snapshot.
            val dependencies = scratch.resolve("module.d")
            val command = compiler.command(root.parent, overlay.includes(includes)).withParameters(
                "-enable-machine-readable-diagnostics",
                "-notes-disable", "88",
                "-depfile", dependencies.toString(),
                "-o", scratch.resolve("checked.slang-module").toString(),
                "--", overlay.staged(root).toString(),
            )
            runReadActionBlocking { module.checkCurrent(project) }
            val problems = AnalysisTiming.start("compiler execution", root.toString()).use {
                collectProblems(command, null, timeoutMillis)
            }
            runReadActionBlocking { module.checkCurrent(project) }
            val hasErrors = problems.any { it.severity === HighlightSeverity.ERROR }
            val activeSources = if (hasErrors) emptySet() else CompilerSourceOverlay.dependencies(dependencies, root.parent)
                .mapNotNullTo(hashSetOf(), overlay::original)
            val originalProblems = problems.map { problem ->
                val path = problem.file.takeIf(String::isNotEmpty)?.let { Path.of(it).toAbsolutePath().normalize() }
                val original = path?.let(overlay::original)
                if (original == null) problem else problem.copy(file = original.toString())
            }
            return ModuleOutput(originalProblems, activeSources, hasErrors)
        } finally {
            FileUtil.delete(temp)
        }
    }

    private fun collectProblems(
        command: GeneralCommandLine,
        source: String?,
        timeoutMillis: Int,
    ): List<BatchDiagnosticsAnnotator.Problem> {
        val output = Compiler.run(command, source, timeoutMillis)
        return parse(output.stderr, output.stdout, output.exitCode)
    }

    @Throws(IOException::class)
    fun parse(stderr: String, stdout: String = "", exitCode: Int = 0): List<BatchDiagnosticsAnnotator.Problem> {
        val problems = ArrayList<BatchDiagnosticsAnnotator.Problem>()
        for (line in diagnosticLines(stderr, stdout)) {
            if (line.isBlank()) {
                continue
            }
            val fields = line.split('\t', limit = 8)
            if (fields.size != 8) {
                throw IOException("Unrecognized Slang diagnostic: $line")
            }
            val severity =
                when (fields[1]) {
                    "error",
                    "fatal" -> HighlightSeverity.ERROR
                    "warning" -> HighlightSeverity.WARNING
                    "note",
                    "help" -> HighlightSeverity.WEAK_WARNING
                    else -> null
                }
            if (fields[1] == "span") {
                // The primary span carries the detailed message (e.g. the missing identifier).
                if (problems.isNotEmpty()) {
                    val previous = problems.last()
                    val (file, lineNumber, column) = previous
                    if (file == fields[2] && lineNumber == fields[3].toInt() && column == fields[4].toInt()) {
                        problems[problems.lastIndex] = previous.copy(message = fields[7])
                    }
                }
            } else if (severity != null) {
                problems.add(
                    BatchDiagnosticsAnnotator.Problem(
                        fields[2],
                        fields[3].toInt(),
                        fields[4].toInt(),
                        fields[5].toInt(),
                        fields[6].toInt(),
                        severity,
                        fields[7]))
            }
        }
        if (exitCode != 0 && problems.none { it.severity === HighlightSeverity.ERROR }) {
            val message = (stderr + stdout).ifBlank { SlangBundle.message("compiler.exit.code", exitCode) }
            throw IOException(message.trim())
        }
        return problems.toList()
    }

    private fun diagnosticLines(stderr: String, stdout: String): Sequence<String> {
        if (stdout.isEmpty()) return stderr.lineSequence()
        if (stderr.isEmpty()) return stdout.lineSequence()

        return sequence {
            val errors = stderr.lineSequence().iterator()
            val output = stdout.lineSequence().iterator()
            var last = errors.next()
            while (errors.hasNext()) {
                yield(last)
                last = errors.next()
            }
            // Preserve a diagnostic split across the streams without copying all the output.
            yield(if (last.isEmpty()) output.next() else last + output.next())
            yieldAll(output)
        }
    }
}
