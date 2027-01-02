package slanglsp.highlighting.branches

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.language.IncludeOperand
import slanglsp.language.PreprocessorDirectives
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

internal class InactiveBranchHighlightingTest {
    @Test
    fun reusesHeaderScansUntilTheEditorOrDiskContentsChange(@TempDir directory: Path) {
        val path = directory.resolve("config.slangh")
        val old = "\uFEFF#include \"old.slangh\"\r\n"
        val updated = "\uFEFF#include \"new.slangh\"\r\n"
        Files.writeString(path, old)
        val cache = ProbeHeaders()

        fun source(edited: CharSequence? = null) =
            ProbeHeaders.Source(checkNotNull(ProbeHeaders.revision(path)), edited)

        fun read(edited: CharSequence? = null) = checkNotNull(cache.read(path, source(edited), 1024))

        val first = read()
        assertEquals(IncludeOperand(Path.of("old.slangh"), quoted = true), first.lookups?.includes?.single())
        assertSame(first, read())
        assertNull(cache.read(path, source(), 1))

        val unsaved = "#include \"buffer.slangh\"\n"
        val edited = read(unsaved)
        assertEquals(IncludeOperand(Path.of("buffer.slangh"), quoted = true), edited.lookups?.includes?.single())
        assertSame(edited, read(unsaved))
        assertEquals(first.lookups?.includes, read().lookups?.includes)

        val time = Files.getLastModifiedTime(path)
        Files.writeString(path, updated)
        Files.setLastModifiedTime(path, FileTime.fromMillis(time.toMillis() + 2000))
        val changed = read()
        assertEquals(IncludeOperand(Path.of("new.slangh"), quoted = true), changed.lookups?.includes?.single())
        assertSame(changed, read())

        // A VFS content event can also invalidate a same-size, same-timestamp rewrite.
        val unchangedTime = Files.getLastModifiedTime(path)
        Files.writeString(path, old)
        Files.setLastModifiedTime(path, unchangedTime)
        cache.invalidate(setOf(path))
        val invalidated = read()
        assertNotSame(changed, invalidated)
        assertEquals(first.lookups?.includes, invalidated.lookups?.includes)
    }

    @Test
    fun shadesOnlyInactiveBodiesUsingTheCurrentBufferHeadersAndDefines() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("InactiveBranches")
        fixture.setUp()
        try {
            (fixture as com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl)
                .canChangeDocumentDuringHighlighting(true)
            val settings = ProjectSettings.getInstance(fixture.project)
            val header = fixture.addFileToProject("headers/nested/value.h", "#define VALUE 2\n")
            val bridge = fixture.addFileToProject("headers/config.slangh", "#include \"nested/value.h\"\n")
            settings.setState(settings.state.copy(
                explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString(),
                additionalIncludePaths = mutableListOf(bridge.virtualFile.parent.path),
                enableSearchingSubDirectoriesOfWorkspace = false,
                predefinedMacros = mutableListOf("MODE=1"),
            ))
            NativeServerSupport.enable(fixture.project)
            val source = """
                #include "config.slangh"
                // #if ignored 🙂
                #define CHECK(x) ((x) == 2)
                #if MODE == 0
                int first;
                #if 1
                int nested;
                #endif
                /* comment
                 */ #elif CHECK(VALUE) && \
                    __LINE__ == 11
                // middle
                #else
                int last;
                #endif
            """.trimIndent()
            val shader = fixture.addFileToProject("shaders/test.slang", source)
            fixture.configureFromExistingVirtualFile(shader.virtualFile)
            fun shaded(): List<String> {
                val document = fixture.editor.document
                val virtualFile = shader.virtualFile
                val cache = fixture.project.service<BranchHighlights>()
                val stamp = document.modificationStamp
                fixture.doHighlighting()
                PlatformTestUtil.waitWithEventsDispatching(
                    "the background compiler publishes the current inactive ranges",
                    { cache.cached(cache.entry(shader, document.modificationStamp, virtualFile.toNioPath().normalize())) != null },
                    10,
                )
                val text = document.text
                val highlights = fixture.doHighlighting()
                assertEquals(stamp, document.modificationStamp)
                return highlights.filter {
                    it.forcedTextAttributesKey == CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES
                }.map { text.substring(it.startOffset, it.endOffset).trim() }
            }
            assertEquals(listOf("int first;", "int nested;", "int last;"), shaded())
            settings.setState(settings.state.copy(predefinedMacros = mutableListOf("MODE=0")))
            assertEquals(listOf("// middle", "int last;"), shaded())

            val manager = PsiDocumentManager.getInstance(fixture.project)
            val document = checkNotNull(manager.getDocument(header))
            settings.setState(settings.state.copy(predefinedMacros = mutableListOf("MODE=1")))
            assertEquals(listOf("int first;", "int nested;", "int last;"), shaded())
            WriteCommandAction.runWriteCommandAction(fixture.project) { document.replaceAllText("#define VALUE 0\n") }
            manager.commitAllDocuments()
            assertEquals(listOf("int first;", "int nested;", "// middle"), shaded())
            assertEquals("#define VALUE 2\n", Files.readString(header.virtualFile.toNioPath()))

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                fixture.editor.document.replaceAllText("#if UNDEFINED_FLAG\n// off\n#endif")
            }
            manager.commitAllDocuments()
            assertEquals(listOf("// off"), shaded())
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                fixture.editor.document.replaceAllText("#if (\n// invalid\n#endif")
            }
            manager.commitAllDocuments()
            assertEquals(emptyList<String>(), shaded())

            val root = fixture.editor.document
            val previousText = root.immutableCharSequence
            val previousStamp = root.modificationStamp
            val previous = PreprocessorDirectives.scan(root, previousStamp, previousText)
            assertSame(previous, PreprocessorDirectives.scan(root, previousStamp, root.immutableCharSequence))

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                root.replaceAllText("#if 0\n// off\n#endif\n/* unfinished")
            }
            manager.commitAllDocuments()
            val current = PreprocessorDirectives.scan(root, root.modificationStamp, root.immutableCharSequence)
            assertEquals(listOf("if", "endif"), current.directives.map { it.name })
            assertNull(current.completeDirectives)
            assertEquals(previous, PreprocessorDirectives.scan(root, previousStamp, previousText))
            assertSame(current, PreprocessorDirectives.scan(root, root.modificationStamp, root.immutableCharSequence))
            assertEquals(emptyList<String>(), shaded())
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun invalidatesOnlyConsumersOfAChangedPathOrNewIncludeName() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("BranchIncludeWatches")
        fixture.setUp()
        try {
            NativeServerSupport.disable(fixture.project)
            val settings = ProjectSettings.getInstance(fixture.project)
            val cache = fixture.project.service<BranchHighlights>()
            val fallback = fixture.addFileToProject("fallback/config.slangh", "#define VALUE 0\n").virtualFile.parent
            fixture.addFileToProject("headers/nested/value.slangh", "#define VALUE 1\n")
            val shadowed = fixture.addFileToProject("shaders/shadowed.slang", "#include \"config.slangh\"\n")
            val alsoShadowed = fixture.addFileToProject("shaders/also-shadowed.slang", "#include \"config.slangh\"\n")
            val missing = fixture.addFileToProject("shaders/missing.slang", "#include \"missing.slangh\"\n")
            val nested = fixture.addFileToProject("shaders/nested.slang", "#include \"../headers/nested/value.slangh\"\n")
            val headers = checkNotNull(nested.virtualFile.parent.parent.findChild("headers"))

            fun watch(file: PsiFile): BranchHighlights.Entry {
                val path = file.virtualFile.toNioPath()
                val entry = cache.entry(file, file.modificationStamp, path)
                val before = cache.revision()
                val probe = ProbeIncludes(cache.headers)
                val text = file.text
                val directives = checkNotNull(PreprocessorDirectives.scan(text).completeDirectives)
                assertTrue(probe.collect(path, text, directives, listOf(fallback.toNioPath())))
                assertTrue(cache.watch(file, entry, probe, before))
                return entry
            }

            val shadowedEntry = watch(shadowed)
            val alsoShadowedEntry = watch(alsoShadowed)
            assertSame(shadowedEntry.includes, alsoShadowedEntry.includes)
            val missingEntry = watch(missing)
            val nestedEntry = watch(nested)
            settings.loadState(settings.state.copy(clangFormatStyle = "LLVM", enableInlayHints = false))
            assertTrue(cache.current(nested, nestedEntry), "Display-only settings must keep the include watches")
            val editors = FileEditorManager.getInstance(fixture.project)
            editors.openFile(nested.virtualFile, false)
            fixture.addFileToProject("other/unrelated.slangh", "// unrelated\n")
            assertTrue(cache.current(shadowed, shadowedEntry))
            assertTrue(cache.current(missing, missingEntry))
            assertTrue(cache.current(nested, nestedEntry))

            fixture.addFileToProject("shaders/config.slangh", "#define VALUE 1\n")
            assertFalse(cache.current(shadowed, shadowedEntry), "A new higher-priority header shadows the old one")
            assertFalse(cache.current(alsoShadowed, alsoShadowedEntry))
            assertTrue(cache.current(missing, missingEntry))
            assertTrue(cache.current(nested, nestedEntry))

            fixture.addFileToProject("other/missing.slangh", "#define VALUE 1\n")
            assertFalse(cache.current(missing, missingEntry), "The missing include name must be watched outside known paths")
            assertTrue(cache.current(nested, nestedEntry))

            WriteCommandAction.runWriteCommandAction(fixture.project) { headers.rename(this, "renamed") }
            assertFalse(cache.current(nested, nestedEntry), "Moving a directory invalidates consumers of its descendants")

            val reopened = watch(nested)
            assertTrue(reopened.includes.isNotEmpty())
            editors.closeFile(nested.virtualFile)
            assertFalse(cache.current(nested, reopened))
            assertTrue(reopened.includes.isEmpty(), "Closing the editor must unregister its reverse watches")

            val afterClose = watch(nested)
            settings.loadState(settings.state.copy(predefinedMacros = mutableListOf("VALUE=1")))
            assertFalse(cache.current(nested, afterClose), "A macro change must invalidate the highlight result")
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun splicedCommentsAndDirectivesKeepTheirPhysicalOffsets() {
        val text = "/\\\n/ hidden \\\n#if 0\n\\\n\\\n# define NAME \\\n1\n#el\\\nse\\\n"
        val scan = PreprocessorDirectives.scan(text)
        val (define, otherwise) = scan.directives
        assertEquals(listOf("define", "else"), scan.directives.map { it.name })
        assertFalse(scan.complete)
        assertEquals(text.indexOf("# define"), define.hash)
        assertEquals(text.indexOf("define"), define.keyword)
        assertEquals(text.indexOf(" NAME"), define.operand)
        assertEquals(text.indexOf("#el"), define.end)
        assertEquals(6, define.keywordLine)
        assertEquals(8, define.nextLine)
        assertEquals(text.length, otherwise.end)
        assertEquals(text.lastIndexOf("se") + 2, otherwise.operand)
    }

    @Test
    fun unsupportedAndUnconditionalFilesHaveNoCompilerProbe() {
        val path = Path.of("probe.slang")
        for (text in listOf(
            "#include \"header.slangh\"\nfloat value;\n",
            "/* #else */\nlet s = \"#if\";",
            "let s = R\"tag(embedded \"quote\"\n#if 0\n#endif\n)tag\";",
            "#define TEXT \\\n #if 0\n",
            "#line 50 \"generated\"\n#if 0\nno\n#endif",
            "#if 0\nno\n",
            "#if 0\n#elif 1\n#else\n#else\n#endif",
            "#if 0\n#el\\\nif 1\n#endif",
        )) {
            val probe = PreprocessorDirectives.scan(text).completeDirectives?.let { BranchProbe.create(text, path, it) }
            assertNull(probe, text)
        }
    }

    @Test
    fun buildsConditionalProbeWithoutFlatteningTheSourceSnapshot() {
        val text = "#include \"header.slangh\"\n#if 0\nfloat value;\n#endif\n"
        val snapshot = object : CharSequence {
            override val length: Int get() = text.length
            override fun get(index: Int): Char = text[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)
            override fun toString(): String = error("Do not flatten the input snapshot")
        }
        val directives = checkNotNull(PreprocessorDirectives.scan(snapshot).completeDirectives)
        val probe = checkNotNull(BranchProbe.create(snapshot, Path.of("probe.slang"), directives))
        assertTrue(probe.source.contains("#include \"header.slangh\"\n"))
        assertTrue(probe.source.contains("float value;\n"))
        assertTrue(IncludeLookups.scan(snapshot, directives).complete)
    }

    @Test
    fun streamsTheLastBranchTrailerAcrossProcessChunks() {
        val source = "#if 0\nint skipped;\n#else\nint selected;\n#endif\n"
        val directives = checkNotNull(PreprocessorDirectives.scan(source).completeDirectives)
        val probe = checkNotNull(BranchProbe.create(source, Path.of("probe.slang"), directives))
        val begin = probe.source.lineSequence().first { it.endsWith("_BEGIN") }
        val marker = begin.removeSuffix("_BEGIN")
        val active = "${marker}_ACTIVE_1"
        val end = "${marker}_END"
        val trailer = "$begin $active $end"

        fun ranges(output: String) = probe.output().let { reader ->
            output.chunked(3).forEach(reader::accept)
            reader.inactiveRanges()
        }

        assertEquals(
            listOf("int skipped;"),
            ranges("${"ordinary output\n".repeat(4096)}$begin invalid $trailer\r\n")
                ?.map { it.substring(source).trim() },
        )
        assertNull(ranges("$begin $active"))
        assertNull(ranges("$begin $active $active $end"))
        assertNull(ranges("$trailer extra output"))
        assertNull(ranges("$trailer $begin"))
    }
}
