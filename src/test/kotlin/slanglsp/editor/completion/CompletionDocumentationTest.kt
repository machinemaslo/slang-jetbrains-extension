package slanglsp.editor.completion

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.documentation.SourceDocumentation

internal class CompletionDocumentationTest {
    @Test
    fun nativeDocumentationResolvesEachSelectedCompletionWithoutInvokingAnAction() {
        val fixture = NativeServerSupport.isolatedFixture("SlangSelectedCompletion")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject(
                        "completion.slang",
                        """
                        float sampleSurface(float surfaceValue) { return surfaceValue; }
                        int sampleSurface(int materialIndex, int layerIndex) { return materialIndex + layerIndex; }
                        int sampleIndex(int indexValue) { return indexValue; }
                        float useSamples() { return sample<caret>; }
                        """.trimIndent(),
                    )
                    file.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            lateinit var targets: List<CompletionDocumentation.Target>
            lateinit var sourceBeforeDocumentation: String
            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val candidates = fixture.completeBasic().orEmpty()
                val provider = CompletionDocumentation()
                targets = listOf("sampleSurface", "sampleIndex").map { name ->
                    val item = candidates.single { it.lookupString == name }
                    fixture.lookup.currentItem = item
                    runReadActionBlocking {
                        checkNotNull(provider.documentationTarget(file, checkNotNull(fixture.lookup.currentItem), fixture.caretOffset))
                    }
                }
                sourceBeforeDocumentation = fixture.editor.document.text
            }

            val (surface, index) = runBlocking { targets.map { checkNotNull(it.loadPage()).html } }
            assertTrue("sampleSurface" in surface && "surfaceValue" in surface, surface)
            assertTrue("sampleIndex" in index && "indexValue" in index, index)
            assertFalse("indexValue" in surface, surface)
            assertFalse("surfaceValue" in index, index)

            runInEdtAndWait {
                assertEquals(sourceBeforeDocumentation, fixture.editor.document.text)
                val selected = fixture.lookup.items.single { it.lookupString == "sampleSurface" }
                fixture.lookup.currentItem = selected
                fixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
                val source = fixture.editor.document.text
                val call = source.lastIndexOf("sampleSurface()")
                assertTrue(call >= 0, source)
                assertEquals(call + "sampleSurface(".length, fixture.caretOffset)
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun rendersSignaturesAndDocumentationWithPlatformMarkup() {
        val fixture = NativeServerSupport.isolatedFixture("SlangCompletionDescription")
        runInEdtAndWait { fixture.setUp() }
        try {
            runReadActionBlocking {
                val footer = "Defined in materials.slang(12)"
                val item = CompletionItem("sample").apply {
                    setDocumentation(MarkupContent(MarkupKind.MARKDOWN, "Optional **description**.\n\n$footer"))
                }
                val resolved = CompletionItem("sample").apply {
                    detail = "func sample(const MaterialConstants& material) -> float"
                    setDocumentation(MarkupContent(MarkupKind.MARKDOWN, "\n\n"))
                }
                val html = checkNotNull(completionDocumentationHtml(fixture.project, item, resolved))
                assertTrue("definition" in html && "sample" in html, html)
                assertTrue("MaterialConstants" in html && "&amp;" in html, html)
                assertTrue("Optional <b>description</b>." in html, html)
                assertTrue(footer in html, html)

                val empty = CompletionItem("sample")
                assertNull(completionDocumentationHtml(fixture.project, empty))

                val tagged = """
                    * Sample description.
                    * \param material An input.
                    * ```
                    * \param example This is code.
                    * ```
                """.trimIndent()
                item.setDocumentation(MarkupContent(MarkupKind.MARKDOWN, tagged))
                val taggedHtml = checkNotNull(completionDocumentationHtml(fixture.project, item))
                assertTrue("Sample description." in taggedHtml && "<b>material</b>" in taggedHtml, taggedHtml)
                val parameters = SourceDocumentation.parameterDescriptions(tagged)
                assertEquals(setOf("material"), parameters.keys)
                assertTrue(parameters.getValue("material").startsWith("An input."))

                item.setDocumentation(MarkupContent(MarkupKind.MARKDOWN, "* Regular Markdown list item."))
                val listHtml = checkNotNull(completionDocumentationHtml(fixture.project, item))
                assertTrue("<li>" in listHtml && "Regular Markdown list item." in listHtml, listHtml)

                val plain = "**literal** <tag>\r\nx & y"
                item.setDocumentation(MarkupContent(MarkupKind.PLAINTEXT, plain))
                val plainHtml = checkNotNull(completionDocumentationHtml(fixture.project, item))
                assertTrue("**literal** &lt;tag&gt;<br>x &amp; y" in plainHtml, plainHtml)
                item.setDocumentation(plain)
                assertEquals(plainHtml, completionDocumentationHtml(fixture.project, item))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
