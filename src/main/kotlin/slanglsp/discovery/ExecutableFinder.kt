package slanglsp.discovery

import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Only explicit absolute PATH entries are suitable for machine-wide tools. */
internal object ExecutableFinder {
    fun filename(name: String): String = if (SystemInfo.isWindows) "$name.exe" else name

    fun path(value: String?): Path? {
        if (value == null || value.all(Character::isWhitespace)) return null
        return try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            null
        }
    }

    fun absolutePath(value: String): Path? = path(value.trim('"'))?.takeIf { it.isAbsolute }?.normalize()

    fun directories(searchPath: String?, absoluteOnly: Boolean): List<Path> =
        searchPath?.split(File.pathSeparatorChar).orEmpty().mapNotNull {
            if (absoluteOnly) absolutePath(it) else path(it)
        }

    fun isExecutable(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)

    fun inDirectory(directory: Path?, filename: String): Path? = try {
        directory?.resolve(filename)?.takeIf(::isExecutable)?.toAbsolutePath()
    } catch (_: InvalidPathException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun find(directories: Iterable<Path>, filename: String): Path? =
        directories.firstNotNullOfOrNull { inDirectory(it, filename) }
}
