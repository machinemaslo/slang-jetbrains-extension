package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.compiler.Compiler
import slanglsp.editor.navigation.CompilerBindingProbe.Site
import slanglsp.editor.navigation.CompilerBindingProbe.Snapshot
import slanglsp.settings.project.SourceAnalysisSettings

/** Reuses only positive, unambiguous results with a complete compiler input observation. */
@Service(Service.Level.PROJECT)
internal class CompilerBindingCache(private val project: Project) {
    data class Key(val file: VirtualFile, val name: String)

    class Toolchain private constructor(
        private val executable: Path,
        private val files: Map<Path, DiskRevision?>,
    ) {
        val pathCount: Int get() = files.size

        fun isCurrent(project: Project, settings: SourceAnalysisSettings): Boolean =
            read { executable == Compiler.executable(project, settings) && isCurrent() } == true

        fun isCurrent(): Boolean = read {
            files.all { (path, revision) ->
                ProgressManager.checkCanceled()
                DiskRevision.read(path, followLinks = true) == revision
            }
        } == true

        companion object {
            fun observe(executable: Path): Toolchain? = read {
                val revision = DiskRevision.read(executable, followLinks = true)?.takeIf(DiskRevision::regularFile)
                    ?: return null
                val files = linkedMapOf<Path, DiskRevision?>(executable to revision)

                // Stock SDKs ship a small driver which loads its compiler library at startup.
                val binaryDirectories = setOf(executable.parent, executable.toRealPath().parent)
                val libraries = binaryDirectories + binaryDirectories.map { it.resolveSibling("lib") }
                for (directory in libraries) {
                    val version = DiskRevision.read(directory, followLinks = true, likelyMissing = true)
                    files[directory] = version
                    if (version?.directory != true) continue

                    Files.newDirectoryStream(directory, "*slang*").use { paths ->
                        for (path in paths) {
                            ProgressManager.checkCanceled()
                            val name = path.fileName.toString()
                            if (!name.startsWith("libslang") && !name.endsWith(".dll", ignoreCase = true)) continue
                            if (files.size >= MAX_TOOLCHAIN_PATHS) return null
                            files[path] = DiskRevision.read(path, followLinks = true) ?: return null
                        }
                    }
                }
                Toolchain(executable, files)
            }

            private inline fun <T> read(action: () -> T?): T? = try {
                action()
            } catch (_: IOException) {
                null
            } catch (_: DirectoryIteratorException) {
                null
            } catch (_: InvalidPathException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    data class Inputs(val toolchain: Toolchain, val dependencies: ExternalConformanceInputs)

    private data class Entry(
        val snapshot: Snapshot,
        val inputs: Inputs,
        val bindings: Map<Int, Site>,
    )

    private val entries = WeightedCache<Key, Entry>(1024L * 1024, 64)

    fun find(key: Key, offset: Int, text: CharSequence): Site? {
        val entry = entries[key] ?: return null
        val binding = entry.bindings[offset] ?: return null
        val snapshot = entry.snapshot
        if (!runReadActionBlocking { snapshot.isCurrent(project) } ||
            !entry.inputs.toolchain.isCurrent(project, snapshot.settings) ||
            !entry.inputs.dependencies.isCurrent()
        ) {
            return null
        }

        return runReadActionBlocking {
            val document = FileDocumentManager.getInstance().getCachedDocument(key.file)
            binding.takeIf { snapshot.isCurrent(project) && document?.immutableCharSequence.contentEquals(text) }
        }
    }

    fun remember(key: Key, snapshot: Snapshot, inputs: Inputs, bindings: Map<Site, Set<Site>>) {
        val confirmed = buildMap {
            for ((site, declarations) in bindings) {
                if (site.file == key.file) declarations.singleOrNull()?.let { put(site.offset, it) }
            }
        }
        if (confirmed.isEmpty()) return

        val watchedPaths = inputs.toolchain.pathCount + inputs.dependencies.pathCount
        val weight = 256L + 2L * key.name.length + 128L * confirmed.size + 512L * watchedPaths
        entries.put(key, Entry(snapshot, inputs, confirmed), weight)
    }
}

private const val MAX_TOOLCHAIN_PATHS = 64
