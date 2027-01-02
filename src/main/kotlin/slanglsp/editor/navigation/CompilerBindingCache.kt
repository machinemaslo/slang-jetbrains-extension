package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.analysis.WeightedCache
import slanglsp.build.engine.CompilerSdk
import slanglsp.build.engine.compilerSdk
import slanglsp.compiler.Compiler
import slanglsp.editor.navigation.CompilerBindingProbe.Site
import slanglsp.editor.navigation.CompilerBindingProbe.Snapshot
import slanglsp.settings.project.SourceAnalysisSettings

/** Reuses only positive, unambiguous results with a complete compiler input observation. */
@Service(Service.Level.PROJECT)
internal class CompilerBindingCache(private val project: Project) {
    data class Key(val file: VirtualFile, val name: String)

    class Toolchain private constructor(private val sdk: CompilerSdk) {
        fun isCurrent(project: Project, settings: SourceAnalysisSettings): Boolean =
            read { compilerSdk(Compiler.executable(project, settings)) == sdk } == true

        fun isCurrent(): Boolean = read { compilerSdk(sdk.server) == sdk } == true

        companion object {
            fun observe(executable: Path): Toolchain? = read { Toolchain(compilerSdk(executable)) }

            private inline fun <T> read(action: () -> T?): T? = try {
                action()
            } catch (_: IOException) {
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

        val watchedPaths = 2 + inputs.dependencies.pathCount
        val weight = 256L + 2L * key.name.length + 128L * confirmed.size + 512L * watchedPaths
        entries.put(key, Entry(snapshot, inputs, confirmed), weight)
    }
}
