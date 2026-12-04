package slanglsp.language

import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class CodeTokensTest {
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
