package slanglsp.highlighting.branches

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.compiler.CompilerLookups
import slanglsp.language.IncludeOperand

internal class ProbeHeadersTest {
    @Test
    fun chargesForLookupsAndKeepsLargeSourcesWithSmallLookupFacts(@TempDir directory: Path) {
        val headers = ProbeHeaders(byteBudget = 2048)
        val smallEntryPath = directory.resolve("small-entry.h")
        val largeEntryPath = directory.resolve("large-entry.h")
        Files.writeString(smallEntryPath, "#include <small-inner.h>\n" + "// shader body\n".repeat(512))
        Files.writeString(largeEntryPath, (0 until 24).joinToString("") { "#include <inner-$it.h>\n" })

        fun read(path: Path) = checkNotNull(headers.read(path, savedSource(path), Long.MAX_VALUE))

        val smallEntry = read(smallEntryPath)
        val largeEntry = read(largeEntryPath)
        assertNotSame(largeEntry, read(largeEntryPath))
        assertSame(smallEntry, read(smallEntryPath))

        headers.invalidate(setOf(smallEntryPath))
        assertNotSame(smallEntry, read(smallEntryPath))
    }

    @Test
    fun invalidatesExactFilesAndOnlyTheChangedDirectorySubtrees(@TempDir directory: Path) {
        val changedDirectory = Files.createDirectory(directory.resolve("includes"))
        val sibling = Files.createDirectory(directory.resolve("includes-extra"))
        val nested = Files.writeString(changedDirectory.resolve("nested.h"), "#define NESTED 1\n")
        val other = Files.writeString(sibling.resolve("other.h"), "#define OTHER 1\n")
        val changedFile = Files.writeString(directory.resolve("changed.h"), "#define CHANGED 1\n")
        val headers = ProbeHeaders()
        fun read(path: Path) = checkNotNull(headers.read(path, savedSource(path), Long.MAX_VALUE))

        val before = listOf(read(nested), read(other), read(changedFile))
        headers.invalidate(setOf(changedFile, changedDirectory), setOf(changedDirectory))

        assertNotSame(before[0], read(nested))
        assertSame(before[1], read(other))
        assertNotSame(before[2], read(changedFile))
    }

    @Test
    fun parsesLiteralLookupsAndKeepsTheFallbackForUnsupportedOperands(@TempDir directory: Path) {
        val headers = ProbeHeaders()
        val path = directory.resolve("includes.slangh")
        val absolute = directory.resolve("absolute header.h")
        val source = "\uFEFF// hidden \\\r\n#include \"hidden.h\"\r\n" +
            "#include /* spanning\r\n comment */ \"relative dir/quo\\\r\nted.h\"\r\n" +
            "#include <angle / angled.h>\r\n" +
            "#include \"$absolute\"\r\n" +
            "#include HEADER_MACRO\r\n" +
            "#include \"after-macro.h\"\r\n"
        Files.writeString(path, source)

        fun read() = checkNotNull(headers.read(path, savedSource(path), 8192))

        val lookups = checkNotNull(read().lookups)
        assertFalse(lookups.complete)
        assertEquals(
            listOf(
                IncludeOperand(Path.of("relative dir/quoted.h"), quoted = true),
                IncludeOperand(Path.of("angle/angled.h"), quoted = false),
                IncludeOperand(absolute, quoted = true),
            ),
            lookups.includes,
        )

        Files.writeString(path, "#include <angle/* comment */angled.h>\n")
        assertFalse(checkNotNull(read().lookups).complete)
        Files.writeString(path, "#include \"unterminated.h\n")
        assertNull(read().lookups)
    }

    @Test
    fun compilerLookupProofKeepsItsNarrowerIncludeRules() {
        val literal = "#include \"relative dir/quoted.h\"\n#include <angle/angled.h>\n"
        assertEquals(
            setOf(
                IncludeOperand(Path.of("relative dir/quoted.h"), quoted = true),
                IncludeOperand(Path.of("angle/angled.h"), quoted = false),
            ),
            CompilerLookups.scan(literal, literal.length)?.includes,
        )

        for (unsupported in listOf("/* before */ \"quoted.h\"", "<angle / angled.h>", "\"quoted\\name.h\"")) {
            val source = "#include $unsupported\n"
            assertNull(CompilerLookups.scan(source, source.length), unsupported)
        }
    }

    @Test
    fun reloadsOnlyMatchingSavedRevisionsForTheOverlay(@TempDir directory: Path) {
        val path = directory.resolve("config.slangh")
        Files.writeString(path, "\uFEFF#define MODE 1\r\n")
        val saved = savedSource(path)
        val edited = ProbeHeaders.Source(saved.disk, "#define MODE 2\n")
        val headers = ProbeHeaders()
        assertNotNull(headers.read(path, saved, 8192))
        assertNotNull(headers.read(path, edited, 8192))
        assertEquals("#define MODE 1\n", saved.stagingText(path))

        Files.writeString(path, "\uFEFF#define MODE 3\r\n")
        Files.setLastModifiedTime(path, FileTime.fromMillis(saved.disk.modified.toMillis() + 2000))
        assertThrows(IOException::class.java) { saved.stagingText(path) }
        assertEquals("#define MODE 2\n", edited.stagingText(path))
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun aLookupMissExpiresWhenTheHeaderAppearsOrASymlinkGainsATarget(@TempDir directory: Path) {
        val include = Files.createDirectory(directory.resolve("includes"))
        val headers = ProbeHeaders()
        val absent = include.resolve("missing.slangh")
        val target = directory.resolve("target.slangh")
        val alias = Files.createSymbolicLink(include.resolve("alias.slangh"), target)
        fun revision(path: Path) = headers.Lookup().let { lookup ->
            lookup.revision(path).also { assertTrue(lookup.finish()) }
        }

        assertNull(revision(absent))
        assertNull(revision(absent))
        assertNull(revision(alias))
        Files.writeString(target, "#define VALUE 1\n")
        assertNotNull(revision(alias))
        Files.writeString(absent, "#define VALUE 2\n")
        assertNotNull(revision(absent))
    }

    private fun savedSource(path: Path) = ProbeHeaders.Source(checkNotNull(ProbeHeaders.revision(path)))
}
