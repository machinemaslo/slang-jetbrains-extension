package slanglsp.compiler

import com.intellij.openapi.progress.ProgressManager
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Stages editor text without changing filenames or relative include paths. */
internal class CompilerSourceOverlay(
    directory: Path,
    sources: Map<Path, String>,
) {
    private val roots = sources.keys.map(Path::getRoot).distinct().withIndex()
        .associate { (index, root) -> root to directory.resolve(index.toString()) }
    private val originals = sources.keys.associateBy(::staged)

    init {
        for ((path, text) in sources) {
            ProgressManager.checkCanceled()
            write(path, text)
        }
    }

    fun staged(path: Path): Path = roots.getValue(path.root).resolve(path.root.relativize(path))

    fun original(path: Path): Path? = originals[path]

    fun write(path: Path, text: String) {
        val destination = staged(path)
        Files.createDirectories(destination.parent)
        Files.writeString(destination, text, StandardCharsets.UTF_8)
    }

    fun includes(paths: List<Path>): List<Path> = buildList {
        for (directory in paths.distinct()) {
            val absolute = directory.toAbsolutePath().normalize()
            if (absolute.root in roots) {
                val overlay = staged(absolute)
                if (Files.isDirectory(overlay)) {
                    add(overlay)
                }
            }
            add(directory)
        }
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
