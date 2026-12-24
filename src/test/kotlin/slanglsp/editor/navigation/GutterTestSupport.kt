package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import org.junit.jupiter.api.Assertions.assertEquals

internal fun CodeInsightTestFixture.findGuttersWithAsyncRefresh(): List<GutterMark> {
    val fixture = this as CodeInsightTestFixtureImpl
    val document = editor.document
    val stamp = document.modificationStamp
    // Compiler results and server startup can restart the daemon while the fixture dispatches events.
    fixture.canChangeDocumentDuringHighlighting(true)
    val gutters = try {
        fixture.findAllGutters()
    } finally {
        fixture.canChangeDocumentDuringHighlighting(false)
    }
    assertEquals(stamp, document.modificationStamp, "Gutter refresh changed the document")
    return gutters
}
