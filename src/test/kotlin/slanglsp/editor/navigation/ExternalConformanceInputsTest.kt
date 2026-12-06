package slanglsp.editor.navigation

import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport

internal class ExternalConformanceInputsTest {
    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun sharesLookupsAcrossBatchesAndObservesHeaderEditsAndNewShadowing(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ExternalConformanceInputs")
        runInEdtAndWait { fixture.setUp() }
        try {
            val defaults = Files.createDirectory(temp.resolve("defaults"))
            val options = Files.createDirectory(defaults.resolve("options"))
            val other = Files.createDirectory(temp.resolve("other"))
            Files.createFile(other.resolve("existing.h"))
            val aliases = Files.createSymbolicLink(temp.resolve("aliases"), other)
            val header = Files.writeString(defaults.resolve("setup.h"), "#include <options/one.h>\n")
            val one = Files.writeString(options.resolve("one.h"), "#define LEVEL 1\n")
            val two = Files.writeString(options.resolve("two.h"), "#define LEVEL 2\n")
            val modified = FileTime.fromMillis(123456000)
            Files.setLastModifiedTime(header, modified)

            var sourceReads = 0
            val capture = ExternalConformanceInputs.Capture({
                sourceReads++
                "#include <setup.h>\n"
            }, emptyList())
            val sources = listOf(temp.resolve("sample.slang"))
            val roots = setOf(aliases, defaults)
            fun started() = FileTime.from(Instant.now().plusSeconds(1))

            val first = checkNotNull(capture.inputs(setOf(header, one), roots, started(), sources))
            val next = checkNotNull(capture.inputs(setOf(header, one), roots, started(), sources))
            val firstGroup = temp.resolve("first.slang")
            val secondGroup = temp.resolve("second.slang")
            val index = ExternalConformanceInputs.Index(first.pathCount)
            val retained = checkNotNull(index.replace(firstGroup, emptyList(), listOf(first)))
            val shared = checkNotNull(retained.replace(secondGroup, emptyList(), listOf(next)))
            fun invalid(strict: Boolean = false) = shared.invalid(ExternalConformanceInputs.Check(strict))
            assertEquals(1, sourceReads)
            assertTrue(invalid().isEmpty())
            assertEquals(
                setOf(firstGroup, secondGroup),
                shared.invalid(
                    ExternalConformanceInputs.Check(),
                    ExternalConformanceInputs.StagedChanges(setOf(aliases.resolve("options/one.h"))),
                ),
                "A newly staged path can satisfy a previously missing lookup even when the disk has not changed",
            )

            Files.createFile(other.resolve("unrelated.h"))
            assertTrue(invalid().isEmpty(), "An unrelated sibling does not affect a failed lookup")
            assertEquals(
                setOf(firstGroup, secondGroup), invalid(strict = true),
                "Compilation still depends on the captured directory revisions",
            )

            Files.writeString(header, "#include <options/two.h>\n")
            Files.setLastModifiedTime(header, modified)
            assertEquals(setOf(firstGroup, secondGroup), invalid())
            val changed = Files.getAttribute(header, "unix:ctime") as FileTime
            assertNull(capture.inputs(setOf(header, two), roots, changed, sources))

            val edited = checkNotNull(capture.inputs(setOf(header, two), roots, started(), sources))
            assertTrue(edited.isCurrent(), "The edited header must account for the new dependency")
            assertEquals(1, sourceReads)

            val overlapBudget = ExternalConformanceInputs.Index(first.pathCount + edited.pathCount - 1)
            val originalGroup = checkNotNull(overlapBudget.replace(firstGroup, emptyList(), listOf(first)))
            val overlapping = checkNotNull(originalGroup.replace(secondGroup, emptyList(), listOf(edited)))
            assertEquals(setOf(firstGroup), overlapping.invalid(ExternalConformanceInputs.Check()))

            val remaining = checkNotNull(shared.replace(firstGroup, listOf(first), emptyList()))
            assertNull(remaining.replace(firstGroup, emptyList(), listOf(edited)))
            val replaced = checkNotNull(remaining.replace(secondGroup, listOf(next), listOf(edited)))
            assertTrue(replaced.invalid(ExternalConformanceInputs.Check()).isEmpty())

            Files.writeString(Files.createDirectory(other.resolve("options")).resolve("two.h"), "#define LEVEL 3\n")
            assertEquals(
                setOf(secondGroup), replaced.invalid(ExternalConformanceInputs.Check()),
                "A previously missing lookup directory can appear through a symlink",
            )
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
