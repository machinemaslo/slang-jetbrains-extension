package slanglsp.highlighting.branches

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.language.PreprocessorDirectives
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

internal class InactiveBranchHighlightingTest {
    @Test
    fun shadesOnlyInactiveBodiesUsingTheCurrentBufferHeadersAndDefines() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("InactiveBranches")
        fixture.setUp()
        try {
            val settings = ProjectSettings.getInstance(fixture.project)
            val header = fixture.addFileToProject("headers/nested/value.slangh", "#define VALUE 2\n")
            val bridge = fixture.addFileToProject("headers/config.slangh", "#include \"nested/value.slangh\"\n")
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
                val text = fixture.editor.document.text
                return fixture.doHighlighting().filter {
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
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun unsupportedAndUnconditionalFilesHaveNoCompilerProbe() {
        val path = Path.of("probe.slang")
        for (text in listOf(
            "/* #else */\nlet s = \"#if\";",
            "let s = R\"tag(embedded \"quote\"\n#if 0\n#endif\n)tag\";",
            "#define TEXT \\\n #if 0\n",
            "#line 50 \"generated\"\n#if 0\nno\n#endif",
            "#if 0\nno\n",
            "#if 0\n#elif 1\n#else\n#else\n#endif",
            "#if 0\n#el\\\nif 1\n#endif",
        )) {
            val probe = PreprocessorDirectives.scan(text)?.let { BranchProbe.create(text, path, it) }
            assertNull(probe, text)
        }
    }
}
