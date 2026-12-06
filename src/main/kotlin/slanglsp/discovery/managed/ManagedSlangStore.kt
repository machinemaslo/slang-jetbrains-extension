package slanglsp.discovery.managed

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.io.Decompressor
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import slanglsp.discovery.ExecutableLocator

internal class ManagedSlangStore(
    private val directory: Path,
    private val executableName: String,
    private val latest: (String?) -> LatestSlangRelease,
    private val download: (SlangVersion, SlangAsset, Path) -> Unit,
    private val taggedRelease: (SlangVersion) -> LatestSlangRelease,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val metadata = directory.resolve("release-check.properties")
    private val compilerName = if (executableName.endsWith(".exe")) "slangc.exe" else "slangc"
    data class Installation(val version: SlangVersion, val executable: Path)

    fun installed(): Path? = installation()?.executable

    fun availableUpdate(runningVersion: SlangVersion? = null): SlangVersion? {
        val installed = installation() ?: return null
        val latest = SlangVersion.parse(readMetadata().getProperty("available"))
        return maxOf(installed.version, latest ?: installed.version).takeIf { it > (runningVersion ?: installed.version) }
    }

    private fun installation(): Installation? {
        if (!Files.isDirectory(directory)) {
            return null
        }
        return Files.newDirectoryStream(directory).use { entries ->
            entries.mapNotNull { entry ->
                val version = SlangVersion.parse(entry.fileName.toString()) ?: return@mapNotNull null
                distributionExecutable(entry)?.let { Installation(version, it) }
            }.maxByOrNull(Installation::version)
        }
    }

    @Synchronized
    fun installIfAbsent(): Path {
        installed()?.let { return it }
        return withFileLock {
            installed()?.let { return@withFileLock it }
            val now = clock()
            val release = latest(null)
            val version = release.version ?: throw IOException("Missing Slang release version")
            val asset = release.asset ?: throw IOException("No compatible Slang archive for ${version.text}")
            val state = readMetadata()
            state.setProperty("checkedAt", now.toString())
            state.record(release)
            writeMetadata(state)
            install(version, asset)
        }
    }

    /** The user approves a specific release. A concurrent installation of that version or newer already satisfies it. */
    @Synchronized
    fun installUpdate(version: SlangVersion): Installation =
        withFileLock {
            ProgressManager.checkCanceled()
            installation()?.takeIf { it.version >= version }?.let { return@withFileLock it }
            val release = taggedRelease(version)
            val asset = release.asset
            if (release.version != version || asset == null) {
                throw IOException("No compatible Slang archive for ${version.text}")
            }
            Installation(version, install(version, asset))
        }

    @OptIn(ExperimentalPathApi::class)
    private fun install(version: SlangVersion, asset: SlangAsset): Path {
        val target = directory.resolve(version.text)
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            throw IOException("Slang install directory already exists: $target")
        }
        val temporary = Files.createTempDirectory(directory, ".install-")
        try {
            val archive = temporary.resolve(asset.name)
            download(version, asset, archive)
            val unpacked = temporary.resolve("distribution")
            val decompressor = if (asset.name.endsWith(".zip")) Decompressor.Zip(archive) else Decompressor.Tar(archive)
            decompressor.escapingSymlinkPolicy(Decompressor.EscapingSymlinkPolicy.DISALLOW)
                .entryFilter { entry ->
                    ProgressManager.checkCanceled()
                    if (Path.of(entry.name).isAbsolute || (SystemInfo.isWindows && ':' in entry.name)) {
                        throw IOException("Invalid path in Slang archive: ${entry.name}")
                    }
                    true
                }
                .extract(unpacked)
            val executable = distributionExecutable(unpacked)
                ?: throw IOException("Slang archive has no usable slangd and slangc")
            ProgressManager.checkCanceled()
            move(unpacked, target)
            return target.resolve(unpacked.relativize(executable))
        } finally {
            temporary.deleteRecursively()
        }
    }

    /** Returns the time to the next check, including when another IDE just performed it. */
    @Synchronized
    fun checkForUpdates(force: Boolean = false, notify: ((SlangVersion, SlangVersion) -> Unit)? = null): Duration {
        val installed = installation() ?: return checkInterval
        return withFileLock {
            val state = readMetadata()
            val now = clock()
            val previous = state.getProperty("checkedAt")?.toLongOrNull()
            val remaining = previous?.takeIf { it <= now }?.let { (it - now).milliseconds + checkInterval }
            if (!force && remaining != null && remaining.isPositive()) {
                return@withFileLock remaining
            }

            state.setProperty("checkedAt", now.toString())
            writeMetadata(state)
            state.record(latest(state.getProperty("etag")))
            val update = SlangVersion.parse(state.getProperty("available"))
                ?.takeIf { notify != null && it > installed.version && state.getProperty("notified") != it.text }
            update?.let { state.setProperty("notified", it.text) }
            writeMetadata(state)
            update?.let { notify?.invoke(installed.version, it) }
            (checkInterval - (clock() - now).milliseconds).coerceIn(1.seconds, checkInterval)
        }
    }

    private fun distributionExecutable(distribution: Path): Path? {
        val bin = distribution.resolve("bin")
        val executable = bin.resolve(executableName)
        return executable.takeIf {
            ExecutableLocator.isExecutable(it) && ExecutableLocator.isExecutable(bin.resolve(compilerName))
        }
    }

    private fun <T> withFileLock(action: () -> T): T {
        Files.createDirectories(directory)
        return FileChannel.open(directory.resolve("distribution.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use { action() }
        }
    }

    private fun readMetadata(): Properties = Properties().apply {
        if (Files.isRegularFile(metadata)) {
            try {
                Files.newInputStream(metadata).use { load(it) }
            } catch (_: IllegalArgumentException) {
                clear()
            }
        }
    }

    private fun writeMetadata(state: Properties) {
        val temporary = Files.createTempFile(directory, ".release-check-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { state.store(it, null) }
            move(temporary, metadata, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun Properties.record(result: LatestSlangRelease) {
        if (result.version != null) {
            remove("etag")
            remove("available")
            result.etag?.let { setProperty("etag", it) }
            if (result.asset != null) {
                setProperty("available", result.version.text)
            }
        }
    }

    private fun move(source: Path, target: Path, vararg options: CopyOption) {
        try {
            Files.move(source, target, *options, ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, *options)
        }
    }

    companion object {
        val checkInterval = 4.hours
    }
}
