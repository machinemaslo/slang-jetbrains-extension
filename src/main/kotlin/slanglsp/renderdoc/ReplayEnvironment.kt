package slanglsp.renderdoc

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.HexFormat
import slanglsp.analysis.sha256

private const val MAX_SHADER_CACHE = 16L * 1024 * 1024
private const val MAX_PROFILES = 4
private val snapshotName = Regex("[0-9a-f]{64}\\.cache")
private val log = Logger.getInstance(ReplayEnvironment::class.java)

/** Each process writes its own temporary profile. Only a clean exit can publish a reusable snapshot. */
internal class ReplayEnvironment(
    private val root: Path = PathManager.getSystemDir().resolve("slang/renderdoc/replay"),
) {
    private fun snapshots(): List<Path> {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(root).use { entries ->
            entries.filter { snapshotName.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
        }
    }

    fun diskBytes() = snapshots().sumOf(Files::size)

    fun clear() {
        snapshots().forEach(Files::deleteIfExists)
    }

    fun prepare(installation: RenderDocInstallation, work: Path, cold: Boolean): Profile? {
        if (!SystemInfo.isLinux || installation.vulkanDriver.isBlank()) return null
        if (Files.isSymbolicLink(root)) return null
        return try {
            val executable = installation.host.executable.toRealPath()
            val attributes = Files.readAttributes(executable, BasicFileAttributes::class.java)
            val identity = listOf(
                "v1", "Vulkan", System.getProperty("os.arch"), installation.version, installation.vulkanDriver,
                installation.localGpus.sorted(), executable, attributes.fileKey(), attributes.size(),
                attributes.lastModifiedTime(), installation.host.modules,
            ).joinToString("\u0000")
            val key = HexFormat.of().formatHex(sha256(identity.encodeToByteArray()))
            val local = Files.createDirectories(work.resolve(".renderdoc")).resolve("vkshaders.cache")
            val snapshot = root.resolve("$key.cache")
            if (!cold && snapshot.usable()) {
                try {
                    Files.copy(snapshot, local, NOFOLLOW_LINKS)
                } catch (error: IOException) {
                    Files.deleteIfExists(local)
                    log.debug(error)
                }
            }
            Profile(local, snapshot)
        } catch (error: IOException) {
            log.debug(error)
            null
        }
    }

    private fun Path.usable() = Files.isRegularFile(this, NOFOLLOW_LINKS) && Files.size(this) in 1..MAX_SHADER_CACHE

    inner class Profile(private val local: Path, private val snapshot: Path) {
        fun discard() {
            if (Files.isDirectory(root, NOFOLLOW_LINKS)) Files.deleteIfExists(snapshot)
        }

        fun publish() {
            if (!local.usable()) return
            Files.createDirectories(root)
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
            val pending = Files.createTempFile(root, "worker-", ".tmp")
            try {
                Files.copy(local, pending, REPLACE_EXISTING, NOFOLLOW_LINKS)
                Files.move(pending, snapshot, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
            snapshots().sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                .drop(MAX_PROFILES).forEach(Files::deleteIfExists)
        }
    }
}
