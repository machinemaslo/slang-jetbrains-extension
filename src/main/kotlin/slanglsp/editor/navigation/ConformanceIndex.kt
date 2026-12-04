package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiModificationTracker
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.ModuleSourceSnapshots.Source
import slanglsp.compiler.Compiler
import slanglsp.compiler.CompilerSourceOverlay
import slanglsp.compiler.ModuleWitnesses
import slanglsp.language.ModuleDirectives
import slanglsp.server.ServerSettings
import slanglsp.settings.project.ProjectSettings

internal data class NavigationSite(val path: Path, val offset: Int, val name: String)
internal data class TargetSite(val site: NavigationSite, val label: String)

/** Everything in a batch is resolved against the same staged sources and compiler search paths. */
internal class ConformanceGraph {
    val implementations = mutableMapOf<NavigationSite, MutableSet<TargetSite>>()
    val requirements = mutableMapOf<NavigationSite, MutableSet<TargetSite>>()
    val parents = mutableMapOf<NavigationSite, MutableSet<NavigationSite>>()
    val children = mutableMapOf<NavigationSite, MutableSet<NavigationSite>>()
    val interfaces = mutableSetOf<NavigationSite>()

    fun implementation(requirement: NavigationSite, body: TargetSite) {
        implementations.getOrPut(requirement, ::linkedSetOf).add(body)
    }

    fun requirement(body: NavigationSite, requirement: TargetSite) {
        requirements.getOrPut(body, ::linkedSetOf).add(requirement)
    }

    fun parent(child: NavigationSite, parent: NavigationSite) {
        if (child == parent) return
        parents.getOrPut(child, ::linkedSetOf).add(parent)
        children.getOrPut(parent, ::linkedSetOf).add(child)
    }
}

@Service(Service.Level.PROJECT)
internal class ConformanceIndex(private val project: Project) {
    data class Revision(val structure: Long, val roots: Long, val settings: Long)
    data class GutterRevision(val index: Revision, val psi: Long)
    private data class Toolchain(
        val executable: Path,
        val modified: FileTime,
        val size: Long,
        val includes: List<String?>,
        val macros: List<String?>,
        val searchWorkspace: Boolean,
    )
    private data class Batch(
        val revision: Revision,
        val toolchain: Toolchain,
        val sources: List<Source>,
        val graph: ConformanceGraph,
    )
    private class Input(val path: Path, val source: Source) {
        val header = ModuleDirectives.header(source.text)
        val hasRemappedLines = LINE_DIRECTIVE.containsMatchIn(source.text)
        val probe by lazy { InterfaceProbe(path, source.text) }
    }

    private val cache = ConcurrentHashMap<List<Path>, Batch>()
    private val splitBatches = ConcurrentHashMap<List<Path>, Revision>()
    private val inputs = ConcurrentHashMap<Path, Input>()

    private fun revision() = Revision(
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
        ProjectRootModificationTracker.getInstance(project).modificationCount,
        ServerSettings.analysisGeneration(project),
    )

    fun gutterRevision() = GutterRevision(revision(), PsiModificationTracker.getInstance(project).modificationCount)

    fun graphs(): List<ConformanceGraph> {
        val revision = revision()
        val files = runReadActionBlocking {
            IndexedSourceFiles.inProject(project).filter { it.isValid && it.isInLocalFileSystem }.mapNotNull { file ->
                val path = file.toNioPath().toAbsolutePath().normalize()
                inputs[path]?.takeIf { it.source.isCurrent() } ?: run {
                    val psi = PsiManager.getInstance(project).findFile(file) ?: return@mapNotNull null
                    val document = FileDocumentManager.getInstance().getDocument(file) ?: return@mapNotNull null
                    Input(path, Source(psi, document)).also { inputs[path] = it }
                }
            }.associateBy(Input::path)
        }
        inputs.keys.retainAll(files.keys)
        val batches = files.values.filter { it.header?.primary != false }.sortedBy { it.path }
            .groupBy { it.path.parent }.values.flatMap { directory ->
                directory.chunked(8).map { entries -> entries.map(Input::path) }
            }
        val first = files.keys.firstOrNull() ?: run {
            cache.clear()
            splitBatches.clear()
            return emptyList()
        }
        val settings = ProjectSettings.getInstance(project).state.snapshot()
        val executable = Compiler.forProject(project, first, settings).executable
        val toolchain = Toolchain(
            executable, Files.getLastModifiedTime(executable), Files.size(executable),
            settings.additionalIncludePaths, settings.predefinedMacros, settings.enableSearchingSubDirectoriesOfWorkspace,
        )
        cache.entries.removeIf { it.value.revision != revision || it.value.toolchain != toolchain }
        splitBatches.entries.removeIf { it.value != revision }
        val results = mutableListOf<ConformanceGraph>()
        fun cached(entries: List<Path>): Boolean {
            val batch = cache[entries] ?: return false
            if (batch.revision != revision || batch.toolchain != toolchain ||
                !runReadActionBlocking { batch.sources.all(Source::isCurrent) }) return false
            results.add(batch.graph)
            return true
        }

        fun split(entries: List<Path>): List<List<Path>> = entries.chunked((entries.size + 1) / 2)
        fun leaves(entries: List<Path>): List<List<Path>> =
            if (splitBatches[entries] == revision) split(entries).flatMap(::leaves) else listOf(entries)

        val dirty = batches.flatMap(::leaves).filterNot(::cached)
        if (dirty.isNotEmpty()) {
            val directory = FileUtil.createTempDirectory("slang-navigation-", null)
            try {
                val scratch = directory.toPath().toRealPath()
                val overlay = CompilerSourceOverlay(scratch.resolve("sources"), files.mapValues { it.value.source.text })
                fun refresh(entries: List<Path>) {
                    ProgressManager.checkCanceled()
                    if (cached(entries)) return
                    val built = compile(entries, files, overlay, scratch, settings)
                    if (built != null) {
                        val (sources, graph, cacheable) = built
                        if (!runReadActionBlocking { sources.all(Source::isCurrent) } || revision() != revision) {
                            throw ProcessCanceledException()
                        }
                        results.add(graph)
                        if (cacheable) cache[entries] = Batch(revision, toolchain, sources, graph)
                    } else if (entries.size > 1) {
                        // Failed compilations emit partial IR. Discard it and isolate the failing root.
                        splitBatches[entries] = revision
                        split(entries).forEach(::refresh)
                    }
                }
                dirty.forEach(::refresh)
            } finally {
                FileUtil.delete(directory)
            }
        }
        if (revision() != revision) throw ProcessCanceledException()
        return results
    }

    private data class Built(val sources: List<Source>, val graph: ConformanceGraph, val cacheable: Boolean)
    private data class Output(val modules: List<ModuleWitnesses>, val dependencies: Set<Path>)

    private fun compile(
        entries: List<Path>,
        files: Map<Path, Input>,
        overlay: CompilerSourceOverlay,
        scratch: Path,
        settings: ProjectSettings.State,
    ): Built? {
        val directory = entries.first().parent
        val compiler = Compiler.forProject(project, entries.first(), settings)
        val includes = overlay.includes(compiler.searchPaths)
        val entry = if (entries.size == 1) overlay.staged(entries.single()) else {
            val names = entries.map { it.fileName.toString().removeSuffix(".slang") }
            if (names.any { !IMPORT_NAME.matches(it) } || names.distinct().size != names.size) return null
            val name = "jbNavigation" + UUID.randomUUID().toString().replace("-", "")
            scratch.resolve("$name.slang").also {
                Files.writeString(it, names.joinToString("\n", prefix = "module $name;\n") { module -> "import $module;" })
            }
        }
        val depfile = scratch.resolve("navigation.d")
        val command = compiler.command(directory, includes).withParameters(
            "-g1", "-dump-ir", "-notes-disable", "88", "-depfile", depfile.toString(),
            "-o", scratch.resolve("navigation.slang-module").toString(), "--", entry.toString(),
        )
        fun run(): Output? {
            Files.deleteIfExists(depfile)
            val output = Compiler.run(command, null, AnalysisDeadline.remainingMillis())
            if (output.exitCode != 0) return null
            val deps = CompilerSourceOverlay.dependencies(depfile, directory)
            if (entries.any { overlay.staged(it) !in deps } || deps.any(files::containsKey)) return null
            // IR IDs are local to a single LOWER-TO-IR section, even within the same process.
            val modules = BLOCK.findAll(output.stderr + "\n" + output.stdout).map { ModuleWitnesses(it.groupValues[1]) }.toList()
            return if (modules.isEmpty()) null else Output(modules, deps)
        }
        val original = run() ?: return null
        val external = original.dependencies.filter { overlay.original(it) == null && it != entry }.toSet()
        if (external.isNotEmpty() && runReadActionBlocking {
                val manager = FileDocumentManager.getInstance()
                manager.unsavedDocuments.any { document ->
                    manager.getFile(document)?.takeIf { it.isInLocalFileSystem }?.toNioPath() in external
                }
            }) return null
        val dependencies = original.dependencies.mapNotNull(overlay::original).map(files::getValue)
        val names = dependencies.filter { it.header?.primary != false }.map { it.header?.name ?: it.path.fileName.toString() }
        if (names.size != names.distinct().size) return null
        val marked = dependencies.mapNotNull { input -> input.probe.markedText?.let { input to it } }
        val graph = ConformanceGraph()
        val types = mutableMapOf<String, NavigationSite>()
        val requirements = mutableMapOf<String, NavigationSite>()
        val properties = mutableMapOf<NavigationSite, NavigationSite>()
        if (marked.isNotEmpty()) {
            val instrumented = try {
                marked.forEach { (input, text) -> overlay.write(input.path, text) }
                run()
            } finally {
                marked.forEach { (input, _) -> overlay.write(input.path, input.source.text) }
            } ?: return null
            if (instrumented.dependencies != original.dependencies) return null
            val contracts = original.modules.flatMap(ModuleWitnesses::contracts).distinct().groupBy { it.link }
            for (contract in instrumented.modules.flatMap(ModuleWitnesses::contracts).distinct()) {
                val clean = contracts[contract.link]?.singleOrNull() ?: continue
                for ((input, _) in marked) input.probe.bind(clean, contract, types, requirements, properties)
            }
            graph.interfaces.addAll(types.values)
        }
        fun site(position: ModuleWitnesses.SourcePosition): NavigationSite? {
            val path = overlay.original(directory.resolve(position.path).normalize()) ?: return null
            val input = files[path]?.takeIf { overlay.staged(path) in original.dependencies } ?: return null
            return runReadActionBlocking { sourceSite(input, position) }
        }
        for (module in original.modules) {
            for ((link, position) in module.types()) site(position)?.let { types[link] = it }
            for ((key, position) in module.implementations()) {
                val declaration = requirements[key.link] ?: continue
                val body = site(position) ?: continue
                val label = position.function.removeSuffix("\$defaultImpl")
                val implementation = TargetSite(body, label)
                val requirement = TargetSite(declaration, key.name.ifEmpty { declaration.name })
                graph.implementation(declaration, implementation)
                properties[declaration]?.let { graph.implementation(it, implementation) }
                graph.requirement(body, requirement)
                val input = files.getValue(body.path)
                input.probe.properties[body.offset]?.let { property ->
                    graph.requirement(property, requirement)
                }
            }
        }
        for (relation in original.modules.flatMap(ModuleWitnesses::parents)) {
            val child = types[relation.subtype] ?: continue
            val parent = types[relation.supertype] ?: continue
            graph.parent(child, parent)
        }
        // Dependencies outside the staged project may change independently of IDE document stamps.
        return Built(dependencies.map(Input::source), graph, external.isEmpty())
    }

    private fun sourceSite(input: Input, position: ModuleWitnesses.SourcePosition): NavigationSite? {
        val source = input.source
        if (!source.isCurrent() || input.hasRemappedLines) return null
        val line = position.line - 1
        val document = source.document
        if (line !in 0..<document.lineCount || position.column < 1) return null
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        if (position.column > source.text.codePointCount(start, end)) return null
        val offset = source.text.offsetByCodePoints(start, position.column - 1)
        val name = position.function.removeSuffix("\$defaultImpl").substringAfterLast('.')
        return NavigationSite(input.path, offset, name).takeIf { source.text.startsWith(name, offset) }
    }

    private companion object {
        val IMPORT_NAME = Regex("""[A-Za-z_]\w*""")
        val BLOCK = Regex("""(?ms)^### LOWER-TO-IR:\r?\n(.*?)^###\r?$""")
        val LINE_DIRECTIVE = Regex("""(?m)^[\t ]*#[\t ]*line\b""")
    }
}
