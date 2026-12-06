package slanglsp.analysis

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class DirectoryMissesTest {
    @Test
    fun anUnrelatedEntryOnlyInvalidatesTheHintOnce(@TempDir directory: Path) {
        Files.createFile(directory.resolve("existing.h"))
        Files.setLastModifiedTime(directory, FileTime.fromMillis(1000))
        val revision = checkNotNull(DiskRevision.read(directory, followLinks = true))
        assumeTrue(revision.canReuseBytes)

        val candidate = Path.of("missing.h")
        val misses = DirectoryMisses(directory, revision, setOf(candidate))
        Files.createFile(directory.resolve("unrelated.h"))
        val updated = checkNotNull(DiskRevision.read(directory, followLinks = true))
        assertNotEquals(revision, updated)
        assertTrue(misses.isCurrent())
        assertEquals(revision, misses.revision)
        assertTrue(misses.isCurrent(updated) { error("The new hint should cover the known miss") })

        Files.createFile(directory.resolve(candidate))
        Files.setLastModifiedTime(directory, FileTime.fromMillis(2000))
        assertFalse(misses.isCurrent())
    }

    @Test
    fun refreshingAHintChecksTheFilesystemRatherThanPassLocalObservations(@TempDir directory: Path) {
        Files.createFile(directory.resolve("existing.h"))
        Files.setLastModifiedTime(directory, FileTime.fromMillis(1000))
        val revision = checkNotNull(DiskRevision.read(directory, followLinks = true))
        assumeTrue(revision.canReuseBytes)

        val candidate = Path.of("missing.h")
        val misses = DirectoryMisses(directory, revision, setOf(candidate))
        Files.createFile(directory.resolve("unrelated.h"))
        val passRevision = checkNotNull(DiskRevision.read(directory, followLinks = true))
        assertNotEquals(revision, passRevision)

        Files.createFile(directory.resolve(candidate))
        Files.setLastModifiedTime(directory, FileTime.fromMillis(2000))
        assertFalse(misses.isCurrent(passRevision, refreshHint = true) { true })
        assertFalse(misses.isCurrent())
    }

    @Test
    fun checksCandidatesWhenTheProviderLacksChangeTime(@TempDir directory: Path) {
        val revision = checkNotNull(DiskRevision.read(directory, followLinks = true)).copy(changed = null)
        val misses = DirectoryMisses(directory, revision, setOf(Path.of("missing.h")))

        var checks = 0
        assertTrue(misses.isCurrent(revision, refreshHint = true) { ++checks == 1 })
        assertFalse(misses.isCurrent(revision, refreshHint = true) { ++checks == 1 })
        assertEquals(2, checks)
    }

    @Test
    fun anEmptyWatchCoversOnlyParentsThatCannotContainFiles(@TempDir temp: Path) {
        val parent = temp.resolve("parent")
        val misses = DirectoryMisses(parent, revision = null)
        assertTrue(misses.isCurrent())

        Files.createDirectory(parent)
        Files.setLastModifiedTime(parent, FileTime.fromMillis(1000))
        assertTrue(misses.isCurrent())

        Files.createFile(parent.resolve("new.h"))
        assertFalse(misses.isCurrent())

        Files.delete(parent.resolve("new.h"))
        Files.delete(parent)
        Files.createFile(parent)
        assertTrue(misses.isCurrent())
    }
}
