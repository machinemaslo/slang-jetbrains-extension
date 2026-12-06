package slanglsp.compiler

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class CompilerSourceOverlayTest {
    @Test
    fun updatesChangedSourcesAndRemovesDeletedPathsWithoutRewritingTheRest(@TempDir directory: Path) {
        val unchanged = directory.resolve("project/keep.slang")
        val changed = directory.resolve("project/edit.slang")
        val removed = directory.resolve("project/old/part.slang")
        val staging = CompilerSourceOverlay(
            directory.resolve("staged"),
            mapOf(unchanged to "keep", changed to "old", removed to "part"),
        )
        val stagedUnchanged = staging.staged(unchanged)
        val stagedRemoved = staging.staged(removed)
        Files.setLastModifiedTime(stagedUnchanged, FileTime.fromMillis(123456000))
        val preserved = Files.getLastModifiedTime(stagedUnchanged)

        staging.update(mapOf(unchanged to "keep", changed to "edited"))

        assertEquals(preserved, Files.getLastModifiedTime(stagedUnchanged))
        assertEquals("edited", Files.readString(staging.staged(changed)))
        assertFalse(Files.exists(stagedRemoved.parent))
        assertNull(staging.original(stagedRemoved))
    }

    @Test
    fun loadsTextOnlyForNewOrChangedRevisions(@TempDir directory: Path) {
        val staging = CompilerSourceOverlay(directory.resolve("staged"))
        val first = directory.resolve("first.slang")
        val second = directory.resolve("second.slang")
        staging.update(mapOf(first to 1, second to 1)) { it.fileName.toString() }

        val loaded = mutableListOf<Path>()
        staging.update(mapOf(first to 1, second to 2)) {
            loaded.addLast(it)
            "updated"
        }

        assertEquals(listOf(second), loaded)
        assertEquals("first.slang", Files.readString(staging.staged(first)))
        assertEquals("updated", Files.readString(staging.staged(second)))
    }

    @Test
    fun expandsInCommandOrderForEachStagedLayout(@TempDir directory: Path) {
        val first = directory.resolve("first/part.slang")
        val second = directory.resolve("second/part.slang")
        val staging = CompilerSourceOverlay(directory.resolve("staged"), mapOf(first to "first"))

        fun assertOrder(expected: List<Path>) {
            val includePaths = staging.includePathsForBuild()
            val search = listOf(second.parent, first.parent, second.parent)
            assertEquals(expected, includePaths(search))
            val reversed = search.asReversed() + listOf(first.parent)
            assertEquals(staging.includes(reversed), includePaths(reversed))
        }

        assertOrder(listOf(second.parent, staging.staged(first.parent), first.parent))
        staging.update(mapOf(second to "second"))
        assertOrder(listOf(staging.staged(second.parent), second.parent, first.parent))
    }

    @Test
    fun readsEscapedPathsFromEachDependencyRule(@TempDir directory: Path) {
        val depfile = directory.resolve("module.d")
        val source = directory.resolve("surface #[]$ body.slang")
        val shared = directory.resolve("shared.slang")

        Files.writeString(
            depfile,
            "first.slang-module: surface\\ \\#\\[\\]$$\\ body.slang shared.slang\n" +
                "second.slang-module: shared.slang\n",
        )

        assertEquals(setOf(source, shared), CompilerSourceOverlay.dependencies(depfile, directory))
    }
}
