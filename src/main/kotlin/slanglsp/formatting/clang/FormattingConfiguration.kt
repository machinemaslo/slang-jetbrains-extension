package slanglsp.formatting.clang

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.time.Duration.Companion.seconds
import slanglsp.analysis.DiskRevision
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.captureWithStreamingStdout

/** Compatibility for slangd 2026.22: config discovery and discarded clang-format errors. */
internal object FormattingConfiguration {
    private const val STYLE = "slang.format.clangFormatStyle"
    private const val FALLBACK = "slang.format.clangFormatFallbackStyle"
    private const val MAX_CACHED = 64
    private const val MAX_CONFIG_BYTES = 1024 * 1024
    private val CONFIG_NAMES = listOf(".clang-format", "_clang-format")
    private val VALIDATION_TIMEOUT = 10.seconds
    private val VALIDATED = LinkedHashMap<Validation, Unit>(16, 0.75f, true)
    private val FINGERPRINTS = WeightedCache<ConfigContent, String>(64L * 1024, MAX_CACHED)

    fun validate(
        source: Path,
        executable: String,
        settings: MutableMap<String?, Any?>,
        started: (OSProcessHandler) -> Unit,
    ) {
        val directory = source.parent
        val requestedStyle = settings[STYLE] as String
        val fallback = settings[FALLBACK]

        fun observe(): Pair<String, Validation?> {
            ProgressManager.checkCanceled()
            val visited = hashSetOf<Path>()
            val sourceConfigs = if (requestedStyle == "file") configFiles(directory, visited).toList() else emptyList()
            val style = if (requestedStyle == "file") {
                // slangd checks "_clang_format" instead of clang-format's "_clang-format".
                // An explicit path also makes discovery independent of the server working directory.
                sourceConfigs.firstOrNull()?.let { "file:$it" } ?: (fallback as String)
            } else {
                requestedStyle
            }

            return style to revision(directory, executable, style, sourceConfigs, visited)
        }

        val (style, revision) = observe()
        settings[STYLE] = style

        synchronized(VALIDATED) {
            if (revision != null && VALIDATED[revision] != null) {
                return
            }
        }

        validateUncached(source, executable, style, started)

        if (revision != null && revision == observe().second) {
            synchronized(VALIDATED) {
                VALIDATED[revision] = Unit

                if (VALIDATED.size > MAX_CACHED) {
                    VALIDATED.pollFirstEntry()
                }
            }
        }
    }

    private fun revision(
        directory: Path,
        executable: String,
        style: String,
        sourceConfigs: List<Path>,
        visited: MutableSet<Path>,
    ): Validation? {
        if (!style.startsWith("file:") && style.contains("InheritParentConfig")) {
            return null
        }

        return try {
            val binary = Path(executable).toRealPath()
            val attributes = DiskRevision.read(binary, followLinks = true)?.takeIf(DiskRevision::regularFile) ?: return null
            val configs = linkedSetOf<Path>()

            if (style.startsWith("file:")) {
                val requested = directory.resolve(style.removePrefix("file:"))
                val config = requested.toRealPath()
                configs.add(config)
                configs.addAll(sourceConfigs)

                // InheritParentConfig can depend on both the explicit config location and the source tree.
                for (parent in listOf(requested.parent, config.parent, directory)) {
                    configFiles(parent, visited).toCollection(configs)
                }
            }

            val fingerprints = mutableMapOf<Path, String>()
            Validation(
                directory,
                binary,
                attributes,
                style,
                configs.mapTo(linkedSetOf()) { path ->
                    val real = path.toRealPath()
                    ConfigRevision(path, real, fingerprints.getOrPut(real) { fingerprint(real) })
                },
            )
        } catch (_: IOException) {
            // Let clang-format report missing or invalid files; don't cache ambiguous inputs.
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun fingerprint(file: Path): String {
        val revision = DiskRevision.read(file, followLinks = true)?.takeIf(DiskRevision::regularFile)
            ?: throw IOException("clang-format config is not a regular file: $file")
        if (revision.size > MAX_CONFIG_BYTES) {
            throw IOException("clang-format config exceeds validation cache limit")
        }

        // A restored mtime is insufficient to identify config contents. On those providers
        // keep hashing every observation, including the checks around the subprocess.
        val key = if (revision.canReuseBytes) ConfigContent(file, revision) else null
        val cached = key?.let { FINGERPRINTS[it] }
        if (cached != null) return cached

        return try {
            val bytes = revision.readBytes(file, followLinks = true)
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString().also { digest ->
                if (key != null) {
                    FINGERPRINTS.put(key, digest, 384L + 2L * file.toString().length)
                }
            }
        } catch (impossible: NoSuchAlgorithmException) {
            throw IllegalStateException(impossible)
        }
    }

    private fun validateUncached(
        source: Path,
        executable: String,
        style: String,
        started: (OSProcessHandler) -> Unit,
    ) {
        // Only validate configuration here. Slangd owns the formatting invocation and Slang-specific edits.
        // Its formatSource currently discards both the exit code and stderr, returning an empty edit list.
        val command =
            GeneralCommandLine(executable)
                .withCharset(Charsets.UTF_8)
                .withWorkDirectory(source.parent.toFile())
                .withParameters("--assume-filename=$source.cs", "--style=$style", "--dump-config")
        val process = OSProcessHandler(command)

        try {
            val runner = process.captureWithStreamingStdout()
            started(process)
            val indicator = ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator()
            val output = runner.runProcess(
                indicator,
                VALIDATION_TIMEOUT.inWholeMilliseconds.toInt(),
                true,
            )
            ProgressManager.checkCanceled()

            if (output.isCancelled) {
                throw ProcessCanceledException()
            }

            if (output.isTimeout) {
                throw IOException("clang-format configuration validation timed out")
            }

            if (output.exitCode != 0) {
                throw IOException(output.stderr)
            }
        } finally {
            process.destroyProcess()
        }
    }

    private fun configFiles(directory: Path?, visited: MutableSet<Path>): Sequence<Path> {
        return generateSequence(directory) { it.parent }
            .takeWhile(visited::add)
            .flatMap { parent -> CONFIG_NAMES.asSequence().map(parent::resolve) }
            .filter { it.isRegularFile() }
    }

    private data class ConfigContent(val path: Path, val revision: DiskRevision)
    private data class ConfigRevision(val path: Path, val realPath: Path, val digest: String)

    private data class Validation(
        val directory: Path,
        val executable: Path,
        val revision: DiskRevision,
        val style: String,
        val configs: Set<ConfigRevision>,
    )
}
