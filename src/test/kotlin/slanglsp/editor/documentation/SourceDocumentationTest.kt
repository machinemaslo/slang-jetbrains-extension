package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.runningSlangClient

internal class SourceDocumentationTest {
    @Test
    fun rendersTheSameTaggedCommentInlineAndOnHoverAtACall() {
        val fixture = NativeServerSupport.isolatedFixture("SlangSourceDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val code = """
                /* An ordinary block comment without documentation tags. */
                struct PlaygroundMaterial { float roughness; };

                /*
                 * \brief Look up *surface roughness*.
                 * \param [in] value The material <value>.
                 * @param scale A multiplier.
                 *   This can span several lines.
                 * \return The scaled roughness.
                 * \note Values are not clamped.
                 * */
                float getRoughness(PlaygroundMaterial value, float scale) { return value.roughness * scale; }
                float use(PlaygroundMaterial material) { return getRoughness(material, 0.5); }
                func twice(value: float) -> float { return value * 2.0; }
                float useTwice() { return twice(1.0); }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("materials.slang", code)
                    file.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                PlatformTestUtil.waitWithEventsDispatching("slangd starts", { runningSlangClient(fixture.project) != null }, 15)
            }

            runReadActionBlocking {
                val provider = SourceInlineDocumentationProvider()
                val inline = provider.inlineDocumentationItems(file).single()
                assertEquals(code.indexOf("getRoughness"), inline.ownerRange?.startOffset)
                assertNotNull(inline.target())
                assertNotNull(provider.findInlineDocumentation(file, inline.range))
                assertNull(SourceDocumentation.forDeclaration(file, code.lastIndexOf("getRoughness")))
                assertRendered(inline.html())
                val nameless = SourceDocumentation.render(fixture.project, """\param Description""")
                assertTrue(nameless.contains(DocumentationMarkup.SECTIONS_START), nameless)
                assertTrue(nameless.contains("Description"), nameless)
                assertFalse(nameless.contains("\\param"), nameless)
                val generic = SourceDocumentation.render(fixture.project, """\tparam T The element type.""")
                assertTrue(generic.contains("<b>T</b> — The element type."), generic)
            }
            val hover = NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.lastIndexOf("getRoughness"))
            }
            assertRendered(checkNotNull(hover))
            val fontFamily = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN).family
            assertTrue(hover.startsWith("<div style=\"font-family:"), hover)
            assertTrue(hover.contains(fontFamily), hover)
            assertTrue(hover.contains("<div>function</div><div>"), hover)
            assertFalse(hover.contains("<pre"), hover)
            assertFalse(hover.contains("background-color"), hover)
            assertTrue(hover.contains("<code>materials.slang</code>"), hover)
            assertTrue(plainText(hover).contains("float getRoughness(PlaygroundMaterial value, float scale)"), hover)
            assertFalse(plainText(hover).contains("func getRoughness"), hover)
            val modern = NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.lastIndexOf("twice"))
            }
            assertTrue(plainText(checkNotNull(modern)).contains("func twice(value: float) -> float"), modern)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun plainText(html: String): String =
        StringUtil.unescapeXmlEntities(html.replace(Regex("<[^>]*>"), "").replace("&#32;", " ").replace("&nbsp;", " "))

    private fun assertRendered(html: String) {
        assertTrue(html.contains(DocumentationMarkup.SECTIONS_START), html)
        assertTrue(html.contains("Params:"), html)
        assertTrue(html.contains("<b>value [in]</b> — The material"), html)
        assertTrue(html.contains("<b>scale</b> — A multiplier."), html)
        assertTrue(html.contains("This can span several lines."), html)
        assertTrue(html.contains("The scaled roughness."), html)
        assertTrue(html.contains("Values are not clamped."), html)
        assertTrue(html.contains("&lt;value&gt;"), html)
        assertFalse(html.contains("\\param"), html)
    }
}
