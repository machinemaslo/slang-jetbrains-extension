package slanglsp.discovery.managed

import com.intellij.openapi.util.SystemInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.hours
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class ManagedSlangStoreTest {
    @TempDir lateinit var directory: Path

    private val suffix = if (SystemInfo.isWindows) ".exe" else ""
    private val installedVersion = checkNotNull(SlangVersion.parse("2026.9"))
    private val newerVersion = checkNotNull(SlangVersion.parse("2026.23"))

    @Test
    fun reusesOneInstallAndSharesUpdateCooldownWithoutDownloadingAnUpdate() {
        val bytes = archive()
        val asset = asset(bytes)
        var now = 1_800_000_000_000L
        var downloads = 0
        val requests = mutableListOf<String?>()
        val requestedTags = mutableListOf<SlangVersion>()
        fun store() = ManagedSlangStore(
            directory,
            "slangd$suffix",
            { etag ->
                requests.add(etag)
                when (etag) {
                    null -> LatestSlangRelease(installedVersion, asset, "initial")
                    "initial" -> LatestSlangRelease(newerVersion, asset, "newer")
                    else -> LatestSlangRelease(null, null, null)
                }
            },
            { _, _, file ->
                downloads++
                saveVerifiedArchive(bytes.inputStream(), asset, file)
            },
            { version ->
                requestedTags.add(version)
                LatestSlangRelease(version, asset, null)
            },
            { now },
        )
        val first = store()
        val second = store()
        val executable = first.installIfAbsent()
        assertEquals(directory.resolve("2026.9/bin/slangd$suffix"), executable)
        assertTrue(Files.isExecutable(executable))
        assertEquals(executable, second.installIfAbsent())
        assertEquals(1, downloads)
        assertNull(second.readUpdateState()?.availableFor())

        now += 3.hours.inWholeMilliseconds
        assertEquals(1.hours, second.checkForUpdates().nextCheck)
        assertEquals(listOf<String?>(null), requests)

        now += 1.hours.inWholeMilliseconds
        val refreshed = first.checkForUpdates()
        assertEquals(4.hours, refreshed.nextCheck)
        assertEquals(refreshed, second.checkForUpdates())
        assertEquals(listOf(null, "initial"), requests)
        assertEquals(newerVersion, refreshed.state?.availableFor())
        val pending = ManagedSlangStore.Update(installedVersion, newerVersion)
        assertEquals(pending, refreshed.state?.pendingDownload())
        assertEquals(refreshed.state, store().readUpdateState())

        now += 4.hours.inWholeMilliseconds
        val unchanged = second.checkForUpdates()
        assertEquals(listOf(null, "initial", "newer"), requests)
        assertEquals(pending, unchanged.state?.pendingDownload())
        second.checkForUpdates(force = true)
        assertEquals(listOf(null, "initial", "newer", "newer"), requests)
        assertEquals(executable, second.installIfAbsent())
        assertEquals(1, downloads)
        assertFalse(Files.exists(directory.resolve("2026.23")))

        val updated = second.installUpdate(newerVersion)
        assertEquals(directory.resolve("2026.23/bin/slangd$suffix"), updated.executable)
        assertEquals(updated.executable, first.installIfAbsent())
        assertEquals(updated, first.installUpdate(newerVersion))
        assertEquals(updated, first.installUpdate(installedVersion))
        assertEquals(listOf(newerVersion), requestedTags)
        assertEquals(2, downloads)
        assertTrue(Files.isExecutable(executable))
        val installed = checkNotNull(first.readUpdateState())
        assertNull(installed.availableFor())
        assertNull(installed.pendingDownload())
        assertEquals(newerVersion, installed.availableFor(installedVersion))
    }

    @Test
    fun doesNotPublishAnArchiveWithAnInvalidChecksum() {
        val bytes = archive()
        val asset = asset(bytes).copy(sha256 = "0".repeat(64))
        val store = ManagedSlangStore(
            directory,
            "slangd$suffix",
            { LatestSlangRelease(installedVersion, asset, null) },
            { _, _, file -> saveVerifiedArchive(bytes.inputStream(), asset, file) },
            { error("Unexpected update request") },
        )

        assertThrows(IOException::class.java) { store.installIfAbsent() }
        assertNull(store.installed())
        assertFalse(Files.exists(directory.resolve(installedVersion.text)))
        Files.list(directory).use { entries ->
            assertFalse(entries.anyMatch { it.fileName.toString().startsWith(".install-") })
        }
    }

    @Test
    fun keepsThePreviousVersionWhenTheUpdateFailsAndAllowsARetry() {
        val bytes = archive()
        val asset = asset(bytes)
        var updateAsset = asset.copy(sha256 = "0".repeat(64))
        val store = ManagedSlangStore(
            directory,
            "slangd$suffix",
            { LatestSlangRelease(installedVersion, asset, null) },
            { _, requested, file -> saveVerifiedArchive(bytes.inputStream(), requested, file) },
            { version -> LatestSlangRelease(version, updateAsset, null) },
        )
        val previous = store.installIfAbsent()

        assertThrows(IOException::class.java) { store.installUpdate(newerVersion) }
        assertEquals(previous, store.installed())
        assertFalse(Files.exists(directory.resolve(newerVersion.text)))

        updateAsset = asset
        val updated = store.installUpdate(newerVersion)
        assertEquals(updated.executable, store.installed())
        assertTrue(Files.isExecutable(previous))
    }

    private fun asset(bytes: ByteArray): SlangAsset {
        val ext = if (SystemInfo.isWindows) "zip" else "tar"
        val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return SlangAsset("fixture.$ext", bytes.size.toLong(), checksum)
    }

    private fun archive(): ByteArray {
        val buffer = ByteArrayOutputStream()
        val library = System.mapLibraryName("slang-compiler")
        val files = listOf("bin/slangd$suffix", if (SystemInfo.isWindows) "bin/$library" else "lib/$library")
        if (SystemInfo.isWindows) {
            ZipOutputStream(buffer).use { zip ->
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file))
                    zip.write(0)
                    zip.closeEntry()
                }
            }
        } else {
            TarArchiveOutputStream(buffer).use { tar ->
                for (file in files) {
                    tar.putArchiveEntry(TarArchiveEntry(file).apply {
                        mode = 0b111101101
                        size = 1
                    })
                    tar.write(0)
                    tar.closeArchiveEntry()
                }
            }
        }
        return buffer.toByteArray()
    }
}
