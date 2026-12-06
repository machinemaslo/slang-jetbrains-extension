package slanglsp.compiler

import com.intellij.openapi.progress.ProgressManager
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional

/** Stages editor text without changing filenames or relative include paths. */
internal class CompilerSourceOverlay(
    private val directory: Path,
    sources: Map<Path, String> = emptyMap(),
) {
    private val roots = mutableMapOf<Path, Path>()
    private val originals = mutableMapOf<Path, Path>()
    private val revisions = mutableMapOf<Path, Any>()

    init {
        update(sources)
    }

    fun update(sources: Map<Path, String>) = update(sources, sources::getValue)

    /** Refresh an exclusively held overlay, loading only changed sources. Discard it if updating fails. */
    fun update(sources: Map<Path, Any>, text: (Path) -> CharSequence) {
        val removed = revisions.keys.filter {
            ProgressManager.checkCanceled()
            it !in sources
        }
        updateChanged(removed, sources, text)
    }

    fun updateChanged(removed: Collection<Path>, changed: Map<Path, Any>, text: (Path) -> CharSequence) {
        for (path in removed) {
            ProgressManager.checkCanceled()
            if (revisions.remove(path) == null) continue

            val destination = staged(path)
            Files.delete(destination)
            originals.remove(destination)
            var parent = destination.parent
            while (parent != directory) {
                try {
                    Files.delete(parent)
                } catch (_: DirectoryNotEmptyException) {
                    break
                }
                parent = parent.parent
            }
        }
        val preparedParents by lazy(LazyThreadSafetyMode.NONE) { hashSetOf<Path>() }
        for ((path, revision) in changed) {
            ProgressManager.checkCanceled()
            if (revisions[path] != revision) {
                roots.getOrPut(path.root) { directory.resolve(roots.size.toString()) }
                val destination = staged(path)
                writeStaged(destination, text(path), preparedParents)
                originals[destination] = path
                revisions[path] = revision
            }
        }
    }

    fun staged(path: Path): Path = roots.getValue(path.root).resolve(path.root.relativize(path))

    fun original(path: Path): Path? = originals[path]

    fun write(path: Path, text: CharSequence) {
        writeStaged(staged(path), text)
    }

    private fun writeStaged(destination: Path, text: CharSequence, preparedParents: MutableSet<Path>? = null) {
        val parent = destination.parent
        if (preparedParents == null || preparedParents.add(parent)) {
            Files.createDirectories(parent)
        }
        Files.writeString(destination, text, StandardCharsets.UTF_8)
    }

    fun includes(paths: List<Path>): List<Path> = expandIncludes(paths, ::stagedInclude)

    /** Share both hits and misses while one build owns this unchanged directory layout. */
    fun includePathsForBuild(): (List<Path>) -> List<Path> {
        val stagedDirectories = mutableMapOf<Path, Optional<Path>>()
        return { paths ->
            expandIncludes(paths) { path ->
                stagedDirectories.getOrPut(path) { Optional.ofNullable(stagedInclude(path)) }.orElse(null)
            }
        }
    }

    private fun expandIncludes(paths: List<Path>, stage: (Path) -> Path?): List<Path> = buildList {
        for (directory in paths.distinct()) {
            stage(directory)?.let(::add)
            add(directory)
        }
    }

    private fun stagedInclude(directory: Path): Path? {
        val absolute = directory.toAbsolutePath().normalize()
        return if (absolute.root in roots) staged(absolute).takeIf(Files::isDirectory) else null
    }

    companion object {
        fun dependencies(depfile: Path, directory: Path): Set<Path> {
            if (!Files.isRegularFile(depfile)) {
                return emptySet()
            }
            return Files.readString(depfile).lineSequence()
                .flatMap { DEPENDENCY.findAll(it.substringAfter(": ", "")) }
                .mapTo(linkedSetOf()) { dependency ->
                    val path = DEPFILE_ESCAPE.replace(dependency.value) { it.value.last().toString() }
                    directory.resolve(path).normalize()
                }
        }

        // slangc prefixes these characters with '\' and doubles '$' in make depfiles.
        private val DEPFILE_ESCAPE = Regex("""\\[ :#\[\]\\]|\$\$""")
        private val DEPENDENCY = Regex("""(?:${DEPFILE_ESCAPE.pattern}|[^\s])+""")
    }
}
