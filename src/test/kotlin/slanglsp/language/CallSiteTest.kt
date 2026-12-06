package slanglsp.language

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class CallSiteTest {
    @Test
    fun findsTheNearestCallAndIgnoresNestedSeparators() {
        val fixture = NativeServerSupport.isolatedFixture("CallSite")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = """outer<float>(inner(")", list[2]), {1, 2}, /* , ) */ value"""
                val file = fixture.configureByText("calls.slang", source)
                val outerOpening = source.indexOf('(')
                val innerName = source.indexOf("inner")
                val innerOpening = source.indexOf('(', innerName)
                val outerSeparator = source.indexOf("},") + 1

                assertEquals(CallSite(innerOpening, innerName, innerOpening + 1), CallSite.at(file, innerOpening + 1))
                assertEquals(CallSite(outerOpening, 0, outerSeparator + 1), CallSite.at(file, source.length))
                assertEquals(innerName, firstArgumentOffset(file, outerOpening))

                val initializerOpening = source.indexOf('{')
                val secondField = source.indexOf("2}", initializerOpening)
                val initializer = argumentSiteAt(file, secondField) as InitializerSite
                assertEquals(initializerOpening, initializer.opening.textOffset)
                assertEquals(1, initializer.index)
                assertNull(CallSite.at(file, secondField))
                val insideValue = source.indexOf("value") + 2
                assertEquals(CallSite(outerOpening, 0, outerSeparator + 1), argumentSiteAt(file, insideValue))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun reusesCompleteListsWithoutMaskingNestedSitesOrEdits() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("ArgumentListCache")
        fixture.setUp()
        try {
            val source = "outer(inner(1, 2), items[3], {4, 5}, value);"
            val file = fixture.configureByText("calls.slang", source)
            val document = fixture.editor.document
            val documents = PsiDocumentManager.getInstance(fixture.project)
            val outerOpening = source.indexOf('(')
            val outerCall = CallSite(outerOpening, 0, source.lastIndexOf(',') + 1)
            val end = source.indexOf(");")
            repeat(2) { assertEquals(outerCall, CallSite.at(file, end)) }

            val innerName = source.indexOf("inner")
            val innerOpening = source.indexOf('(', innerName)
            val innerComma = source.indexOf(',', innerOpening)
            assertEquals(CallSite(innerOpening, innerName, innerComma + 1), CallSite.at(file, source.indexOf('2') + 1))
            val initializer = source.indexOf('{')
            val caret = source.indexOf('5') + 1
            repeat(2) {
                val site = argumentSiteAt(file, caret) as InitializerSite
                assertEquals(initializer, site.opening.textOffset)
                assertEquals(1, site.index)
            }
            assertNull(CallSite.at(file, caret))
            assertEquals(outerCall, CallSite.at(file, end))

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.insertString(source.indexOf("value"), "extra, ")
                documents.commitDocument(document)
            }
            val edited = document.text
            val editedEnd = edited.indexOf(");")
            val updated = outerCall.copy(argumentStartOffset = edited.lastIndexOf(',') + 1)
            repeat(2) { assertEquals(updated, CallSite.at(file, editedEnd)) }
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                val bracket = edited.indexOf(']')
                document.replaceString(bracket, bracket + 1, ")")
                documents.commitDocument(document)
            }
            assertNull(CallSite.at(file, editedEnd))
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun reusesThePrefixOfUnfinishedAndMismatchedLists() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("UnfinishedArgumentLists")
        fixture.setUp()
        try {
            val source = "outer(1, items[3], inner(4, 5"
            val file = fixture.configureByText("unfinished.slang", source)
            val outerOpening = source.indexOf('(')
            val innerName = source.indexOf("inner")
            val innerOpening = source.indexOf('(', innerName)
            val outerCaret = source.indexOf(',', source.indexOf(']')) + 1
            val outer = CallSite(outerOpening, 0, outerCaret)
            val inner = CallSite(innerOpening, innerName, source.lastIndexOf(',') + 1)

            repeat(3) {
                assertEquals(outer, CallSite.at(file, outerCaret))
                assertEquals(inner, CallSite.at(file, source.length))
            }

            val mismatched = fixture.configureByText("mismatch.slang", "$source]")
            repeat(3) {
                assertEquals(outer, CallSite.at(mismatched, outerCaret))
                assertEquals(inner, CallSite.at(mismatched, source.length))
                assertNull(CallSite.at(mismatched, source.length + 1))
            }
        } finally {
            fixture.tearDown()
        }
    }

    @Test
    fun recognizesAnEmptyCallWithoutScanningAcrossStatements() {
        val fixture = NativeServerSupport.isolatedFixture("EmptyCallSite")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = "float4(/* nothing */); next"
                val file = fixture.configureByText("calls.slang", source)
                val opening = source.indexOf('(')

                assertEquals(CallSite(opening, 0, opening + 1), CallSite.at(file, opening + 1))
                assertNull(firstArgumentOffset(file, opening))
                assertNull(CallSite.at(file, source.length))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
