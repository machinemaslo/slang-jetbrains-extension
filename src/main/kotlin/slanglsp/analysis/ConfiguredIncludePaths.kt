package slanglsp.analysis

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal fun Path.resolveAgainstProject(base: Path?): Path =
    if (isAbsolute || base == null) this else base.resolve(this)

/** VFS consumers can only inspect valid local paths; their directory and ordering policies stay with the caller. */
internal fun Project.findConfiguredIncludePaths(paths: Sequence<String>): Sequence<VirtualFile> {
    val fileSystem = LocalFileSystem.getInstance()
    return configuredIncludePaths(paths).mapNotNull(fileSystem::findFileByNioFile)
}

internal fun Project.configuredIncludePaths(paths: Sequence<String>): Sequence<Path> {
    val base = basePath?.let(Path::of)
    return paths.filter(String::isNotBlank).mapNotNull { configured ->
        val path = try {
            Path.of(configured).resolveAgainstProject(base)
        } catch (_: InvalidPathException) {
            return@mapNotNull null
        }
        path.takeIf(Path::isAbsolute)?.normalize()
    }
}
