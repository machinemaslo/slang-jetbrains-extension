package slanglsp.language

import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class CodeTokensTest {
    @Test
    fun keepsDirectiveBoundariesAndSkipsContinuedOperands() {
        val source = "\uFEFF#define UNUSED /* comment */ import hidden; \\\r\n  __include hidden;\r\nmodule actual;"
        val tokens = directiveAwareTokens(source).toList()

        assertEquals(listOf("#define", "module", "actual", ";"), tokens.map(CodeToken::text))
        assertEquals(source.indexOf("module"), tokens[1].start)
        assertEquals(ModuleDirectives.Header(primary = true, name = "actual"), ModuleDirectives.header(source))
    }

    @Test
    fun skipsTriviaAndFindsMatchingDelimitersInBothDirections() {
        val fixture = NativeServerSupport.isolatedFixture("CodeTokens")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = "outer /* ) */ (inner(\")\"),\n // )\n 1);"
                val file = fixture.configureByText("tokens.slang", source)
                val name = checkNotNull(file.findElementAt(0))
                val opening = checkNotNull(name.adjacentCodeToken())
                val closing = checkNotNull(opening.matchingCodeDelimiter("(", ")"))

                assertEquals("(", opening.text)
                assertEquals(source.lastIndexOf(')'), closing.textOffset)
                assertEquals(opening, closing.matchingCodeDelimiter(")", "(", forward = false))
                assertNull(opening.matchingCodeDelimiter("(", ")", limit = 1))
                assertNull(opening.matchingCodeDelimiter("(", ")") { it.textMatches(",") })
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
