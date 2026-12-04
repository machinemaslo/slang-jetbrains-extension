package slanglsp.language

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
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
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
