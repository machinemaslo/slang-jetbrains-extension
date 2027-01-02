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
    private val libraryName = System.mapLibraryName("slang-compiler")
    data class Installation(val version: SlangVersion, val executable: Path)
    data class Update(val installed: SlangVersion, val available: SlangVersion)

    data class UpdateState(val installed: SlangVersion, val latest: SlangVersion?) {
        fun availableFor(runningVersion: SlangVersion = installed): SlangVersion? =
            maxOf(installed, latest ?: installed).takeIf { it > runningVersion }

        fun pendingDownload(): Update? = availableFor()?.let { Update(installed, it) }
    }

    data class UpdateCheck(val state: UpdateState?, val nextCheck: Duration)

    fun installed(): Path? = installation()?.executable

    fun readUpdateState(): UpdateState? = installation()?.let { updateState(it, readMetadata()) }

    private fun updateState(installation: Installation, metadata: Properties): UpdateState =
        UpdateState(installation.version, SlangVersion.parse(metadata.getProperty("available")))

    private fun installation(): Installation? {
        if (!Files.isDirectory(directory)) {
            return null
        }
        return Files.newDirectoryStream(directory).use { entries ->
            var newest: Installation? = null
            for (entry in entries) {
                val version = SlangVersion.parse(entry.fileName.toString()) ?: continue
                if (newest != null && version <= newest.version) {
                    continue
                }
                val executable = distributionExecutable(entry) ?: continue
                newest = Installation(version, executable)
            }
            newest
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
                ?: throw IOException("Slang archive lacks slangd or the compiler library")
            ProgressManager.checkCanceled()
            move(unpacked, target)
            return target.resolve(unpacked.relativize(executable))
        } finally {
            temporary.deleteRecursively()
        }
    }

    /** Returns the observed update state and time to the next check, even during the shared cooldown. */
    @Synchronized
    fun checkForUpdates(force: Boolean = false): UpdateCheck {
        if (!Files.isDirectory(directory)) {
            return UpdateCheck(null, checkInterval)
        }
        return withFileLock {
            val installed = installation() ?: return@withFileLock UpdateCheck(null, checkInterval)
            val state = readMetadata()
            val now = clock()
            val previous = state.getProperty("checkedAt")?.toLongOrNull()
            val remaining = previous?.takeIf { it <= now }?.let { (it - now).milliseconds + checkInterval }
            if (!force && remaining != null && remaining.isPositive()) {
                return@withFileLock UpdateCheck(updateState(installed, state), remaining)
            }

            state.setProperty("checkedAt", now.toString())
            writeMetadata(state)
            state.record(latest(state.getProperty("etag")))
            writeMetadata(state)
            val nextCheck = (checkInterval - (clock() - now).milliseconds).coerceIn(1.seconds, checkInterval)
            UpdateCheck(updateState(installed, state), nextCheck)
        }
    }

    private fun distributionExecutable(distribution: Path): Path? {
        val bin = distribution.resolve("bin")
        val executable = bin.resolve(executableName)
        if (!ExecutableLocator.isExecutable(executable)) return null
        return executable.takeIf {
            Files.isRegularFile(bin.resolve(libraryName)) || Files.isRegularFile(distribution.resolve("lib").resolve(libraryName))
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
