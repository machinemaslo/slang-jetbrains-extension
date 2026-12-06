package slanglsp.editor.inspections.diagnostics

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.analysis.DiskRevision

internal class ModuleInventoriesTest {
    @Test
    fun checksReorderedSearchPathsWithoutRescanningTheOrderForEachInclude(@TempDir temp: Path) {
        val root = temp.toRealPath()
        val winner = Files.createDirectory(root.resolve("winner"))
        val loser = Files.createDirectory(root.resolve("loser"))
        val source = (0 until 48).joinToString("\n") { index ->
            val name = "shared-$index.h"
            Files.writeString(winner.resolve(name), "int selected;\n")
            Files.writeString(loser.resolve(name), "int shadowed;\n")
            "#include <$name>"
        }
        val original = List(96) { root.resolve("unused-$it") } + listOf(winner, loser)
        val inputs = checkNotNull(DiagnosticInputs.capture(
            mapOf(root.resolve("module.slang") to source), true, root, original, emptyList(),
        ))

        val reordered = original.drop(1) + listOf(original.first())
        var reads = 0
        val counted = object : AbstractList<Path>() {
            override val size: Int get() = reordered.size

            override fun get(index: Int): Path {
                reads++
                return reordered[index]
            }
        }
        assertTrue(inputs.accepts(counted))
        assertTrue(reads <= 2 * reordered.size, "Read $reads entries for ${reordered.size} directories")
        assertTrue(inputs.accepts(reordered + listOf(winner)))
        assertFalse(inputs.accepts(listOf(loser) + reordered))
        assertFalse(inputs.accepts(reordered.dropLast(1)))
        assertFalse(inputs.accepts(reordered + listOf(root.resolve("added"))))
    }

    @Test
    fun reusesStagedDigestsWhileRecapturingDiskInputs(@TempDir temp: Path) {
        val root = temp.toRealPath()
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val firstHeader = Files.writeString(first.resolve("shared.h"), "int first;")
        val secondHeader = Files.writeString(second.resolve("shared.h"), "int second;")
        val staged = DiagnosticInputs.StagedSources(mapOf(root.resolve("module.slang") to "#include <shared.h>"))

        fun capture(vararg order: Path) =
            checkNotNull(DiagnosticInputs.capture(staged, root, order.toList(), emptyList()))

        val original = capture(first, second)
        val reordered = capture(second, first)
        assertSame(original.sourceDigests, reordered.sourceDigests)
        assertEquals(setOf(firstHeader), original.disk.key.value.files.keys)
        assertEquals(setOf(secondHeader), reordered.disk.key.value.files.keys)

        Files.writeString(secondHeader, "int changedHeader;")
        assertFalse(reordered.isCurrent())
        val refreshed = capture(second, first)
        assertSame(original.sourceDigests, refreshed.sourceDigests)
        assertNotEquals(reordered.disk.key, refreshed.disk.key)
        assertTrue(refreshed.isCurrent())
    }

    @Test
    fun retainsInventoriesWithSharedMissingNamePayload(@TempDir temp: Path) {
        val moduleDirectory = Files.createDirectory(temp.resolve("modules"))
        val roots = List(32) {
            Files.createDirectory(temp.resolve("root-$it")).also { root -> Files.createFile(root.resolve("unrelated")) }
        }
        val name = "missing-" + "x".repeat(90)
        val source = List(40) { "#include <$name-$it.h>" }.joinToString("\n")
        val inventories = ModuleInventories()
        val keys = List(32) {
            val inputs = checkNotNull(
                DiagnosticInputs.capture(
                    mapOf(moduleDirectory.resolve("module-$it.slang") to source),
                    true, moduleDirectory, roots, emptyList(), watch = inventories.watches::share,
                )
            )
            checkNotNull(inventories.remember(ModuleInventories.Entry(emptyList(), inputs)))
        }
        val first = checkNotNull(inventories[keys.first()]).inputs
        val sharedNames = first.disk.key.value.misses[roots.first()]
        assertNotNull(sharedNames)

        for (key in keys) {
            val inputs = checkNotNull(inventories[key]).inputs
            assertEquals(1, inputs.sharedMissWeights.size)
            assertEquals(roots.size, inputs.disk.key.value.misses.size)
            for (names in inputs.disk.key.value.misses.values) {
                assertSame(sharedNames, names)
            }
        }

        Files.createFile(roots.first().resolve("new-unrelated"))
        val unshared = checkNotNull(
            DiagnosticInputs.capture(
                mapOf(moduleDirectory.resolve("module-0.slang") to source), true, moduleDirectory, roots, emptyList(),
            )
        )
        assertEquals(first.disk.key, unshared.disk.key)
    }

    @Test
    fun sharesFreshDirectoryProofsAcrossInventoriesWithDifferentDiscoveryRevisions(@TempDir root: Path) {
        Files.createFile(root.resolve("existing.h"))
        fun revision(time: Long): DiskRevision {
            Files.setLastModifiedTime(root, FileTime.fromMillis(time))
            return checkNotNull(DiskRevision.read(root, followLinks = true))
        }

        val original = revision(1000)
        assumeTrue(original.canReuseBytes)
        val watchers = DiagnosticWatches()
        val name = Path.of("missing.h")
        val first = watchers.share(root, original, setOf(name))
        val other = watchers.share(root, revision(2000), setOf(name))
        val differentNames = watchers.share(root, original, setOf(Path.of("another.h")))

        Files.createFile(root.resolve("unrelated.h"))
        val current = revision(3000)
        assertTrue(first.isCurrent())
        assertTrue(other.isCurrent(current) { error("The identical watch has already checked this revision") })
        assertNotEquals(first.revision, other.revision)
        var checked = false
        assertTrue(differentNames.isCurrent(current) {
            checked = true
            true
        })
        assertTrue(checked)

        Files.createFile(root.resolve(name))
        revision(4000)
        assertFalse(other.isCurrent())
    }

    @Test
    fun replyKeysChargeSharedNamesOncePerCache(@TempDir temp: Path) {
        val executable = Files.createFile(temp.resolve("slangc"))
        val version = checkNotNull(DiagnosticInputs.FileRevision.read(executable))
        val root = temp.resolve("main.slang")
        val includes = listOf(temp)
        val inventories = ModuleInventories()
        val inputs = checkNotNull(
            DiagnosticInputs.capture(
                mapOf(root to "#include <missing.h>"), true, temp, includes, emptyList(),
                watch = inventories.watches::share,
            )
        )
        val first = BatchDiagnostics.CompilationKey(
            root, true, inputs.sourceDigests, 0L, BatchDiagnostics.ExecutableRevision(executable, version, null),
            Hashed(includes), emptyList(), inputs.disk.key,
        )
        val second = first.copy(macros = listOf("OPTION=1"))
        val shared = inputs.sharedMissWeights.single().bytes

        fun invocations(cache: DiagnosticResults, keys: List<BatchDiagnostics.CompilationKey>): Int {
            var compiled = 0
            for (key in keys) {
                cache.check(key, {}) {
                    compiled++
                    BatchDiagnostics.ModuleOutput(emptyList())
                }
            }
            return compiled
        }

        val smaller = DiagnosticResults(first.exclusiveBytes + shared - 1, 2)
        assertEquals(2, invocations(smaller, listOf(first, first)))

        val exact = DiagnosticResults(first.exclusiveBytes + second.exclusiveBytes + shared, 2)
        assertEquals(2, invocations(exact, listOf(first, second, first, second)))
    }
}
