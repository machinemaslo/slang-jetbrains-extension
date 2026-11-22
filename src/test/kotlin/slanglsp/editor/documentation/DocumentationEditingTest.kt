package slanglsp.editor.documentation

import com.intellij.testFramework.fixtures.CompletionAutoPopupTester
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.highlighting.SyntaxColors

internal class DocumentationEditingTest {
    @Test
    fun recognizesOnlySupportedTagsOutsideFencedExamples() {
        val text = """
            /*
             * \tparam T The item type.
             * @param value A value.
             * \unknown Not a supported command.
             * ```slang
             * \param inExample
             * ```
             * \return A result.
             */
        """.trimIndent()

        val tags = buildList {
            DocumentationEditing.tagRanges(text) { range, _ -> add(range.substring(text)) }
        }
        assertEquals(listOf("\\tparam", "@param", "\\return"), tags)
    }

    @Test
    fun completesCommandsAndSelectsTheRightKindOfParameter() = runInEdtAndWait {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(
            factory.createLightFixtureBuilder("SlangDocumentationEditing").getFixture(), TempDirTestFixtureImpl(),
        )
        fixture.setUp()
        try {
            fixture.configureByText("highlight.slang", """
                /**
                 * \tparam T A type.
                 * \param value An input.
                 * \param invalid Not a declaration parameter.
                 */
                float example<T>(T value);
            """.trimIndent())
            val tagOffset = fixture.editor.document.text.indexOf("\\tparam")
            val highlights = fixture.doHighlighting()
            assertTrue(highlights.any {
                it.forcedTextAttributesKey == SyntaxColors.DOCUMENTATION_TAG &&
                    it.startOffset == tagOffset && it.endOffset == tagOffset + "\\tparam".length
            })
            val text = fixture.editor.document.text
            val parameterNames = highlights.filter { it.forcedTextAttributesKey == SyntaxColors.DOCUMENTATION_PARAMETER }
                .map { text.substring(it.startOffset, it.endOffset) }.toSet()
            assertEquals(setOf("T", "value"), parameterNames)

            fixture.configureByText("completion.slang", """/* \tp<caret> */ float example<T, U>(T value, U other);""")
            assertNull(DocumentationEditing.context(fixture.file, fixture.editor.caretModel.offset))

            fixture.configureByText("completion.slang", """/** \tp<caret> */ float example<T, U>(T value, U other);""")
            fixture.completeBasic()
            assertTrue(fixture.editor.document.text.contains("\\tparam"), fixture.editor.document.text)
            assertFalse(fixture.editor.document.text.contains("\\\\tparam"))

            fixture.configureByText("completion.slang", """/** \tparam <caret> */ float example<T, U>(T value, U other);""")
            val types = fixture.completeBasic().orEmpty().map { it.lookupString }
            assertTrue(types.containsAll(listOf("T", "U")), types.toString())
            assertFalse(types.any { it == "value" || it == "other" }, types.toString())

            fixture.configureByText("completion.slang", """/*! @param <caret> */ float example<T, U>(T value, U other);""")
            val values = fixture.completeBasic().orEmpty().map { it.lookupString }
            assertTrue(values.containsAll(listOf("value", "other")), values.toString())
            assertFalse(values.any { it == "T" || it == "U" }, values.toString())
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun openingTagMarkerInvokesTheStandardCompletionPopup() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(
            factory.createLightFixtureBuilder("SlangDocumentationAutoPopup").getFixture(), TempDirTestFixtureImpl(),
        )
        runInEdtAndWait {
            fixture.setUp()
            fixture.configureByText("completion.slang", "/* <caret> */ float example<T>(T value);")
        }
        try {
            val tester = CompletionAutoPopupTester(fixture)
            tester.runWithAutoPopupEnabled {
                tester.typeWithPauses("\\")
                runInEdtAndWait {
                    assertNull(tester.lookup)
                    fixture.configureByText("completion.slang", "/** <caret> */ float example<T>(T value);")
                }
                tester.typeWithPauses("\\")
                runInEdtAndWait {
                    val items = tester.lookup?.items.orEmpty().map { it.lookupString }
                    assertTrue(items.containsAll(listOf("param", "tparam")), items.toString())
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
