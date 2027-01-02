package slanglsp.editor.inspections.synchronization

import com.intellij.codeInspection.InspectionManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.TestApplicationManager
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.validation.safety.Hazard
import slanglsp.gpu.validation.safety.computeSafety

internal class ShaderSafetyInspectionTest {
    @BeforeEach
    fun initialize() {
        TestApplicationManager.getInstance()
    }

    private fun shader(body: String) = """
        RWStructuredBuffer<uint> outputData;
        groupshared uint values[32];
        [shader("compute")] [numthreads(64, 1, 1)]
        void main(uint i : SV_GroupIndex) {
            $body
        }
    """.trimIndent()

    private fun check(body: String, vararg expected: Hazard) {
        assertEquals(expected.toList(), sourceSafety(shader(body)).map { it.kind }, body)
    }

    @Test
    fun boundsAndGuardedAccess() {
        val source = shader("if (i < 64) values[i] = i;")
        val issue = sourceSafety(source).single()
        assertEquals(source.lastIndexOf("values"), issue.offset)
        assertTrue("32–63" in issue.details, issue.details)
        check("if (i < 32) values[i] = i;")
        check("if (i >= 32) return; values[i] = i;")
        check("if (i < 32) values[i + 1] = i;", Hazard.BOUNDS)
        check("outputData[i] = values[i & 31];")
        check("uint local[32]; local[i] = i;", Hazard.BOUNDS)
        check("if (i == 65) values[100] = i;")
        check("outputData[i] = 12u / i;", Hazard.DIVISION)
        check("if (i != 0) outputData[i] = 12u / i;")
        check("if (i != 0 && 12u / i > 1) values[i] = i;")
        check("if (i == 0 || i >= 32) return; values[i] = 12u / i;")
        check("if (i > 31 && i < 40) values[i] = i;", Hazard.BOUNDS)
        check("outputData[i] = 1u << i;", Hazard.SHIFT)
        check("if (i < 32) outputData[i] = 1u << i;")
        check("uint slot = i + 1; if (i < 32) values[slot] = i;", Hazard.BOUNDS)
        check("uint slot = i + 1; if (slot < 32) values[slot] = i;")
        check("if (i == 0) outputData[i] = 1u / i; else values[i & 31] = i;", Hazard.DIVISION)
        check("if (i == 0) values[32 + 1 / i] = i;", Hazard.DIVISION)
        check("if ((1 - 2) > 0) values[i] = i;")
        check("outputData[i] = 1u / 0;")
        check("outputData[i] = 1u << 32;")
        check("uint slot = i; slot = 0; values[slot] = i;")
        val vector = source.replace("64, 1, 1", "8, 8, 1").replace("uint i : SV_GroupIndex", "uint3 i : SV_GroupThreadID")
            .replace("if (i < 64) values[i] = i;", "values[i.x + i.y * 8] = i.x;")
        assertTrue("32–63" in sourceSafety(vector).single().details)
        val mixed = shader("outputData[tid.x] = values[i];")
            .replace("uint i", "uint3 tid : SV_DispatchThreadID, uint i")
        assertEquals(Hazard.BOUNDS, sourceSafety(mixed).single().kind)
        assertTrue(sourceSafety(mixed.replace("values[i]", "values[tid.x]")).isEmpty())
    }

    @Test
    fun synchronizationAndConflicts() {
        check("if (i >= 32) return; GroupMemoryBarrierWithGroupSync();", Hazard.BARRIER)
        check("if (i < 32) values[i] = i; GroupMemoryBarrierWithGroupSync(); outputData[i] = values[i & 31];")
        check("if (i < 32) values[i] = i; outputData[i] = values[i & 31];", Hazard.RACE)
        check("values[i % 32] = i;", Hazard.RACE)
        check("if (i == 0) values[0] = 1; else { if (i == 1) values[0] = 3; }", Hazard.RACE)
        check("if (i < 32) values[i] = i; else return;")
        check("if (i == 0) GroupMemoryBarrierWithGroupSync();")
    }

    @Test
    fun unknownsAndFragmentDerivatives() {
        for (prefix in listOf("import lib;", "#define i index\n", "void helper() {}", "/*")) {
            assertTrue(sourceSafety(prefix + shader("values[i] = i;")).isEmpty())
        }
        check("if (unknown) values[i] = i;")
        check("for (;;) values[i] = i;")
        check("InterlockedAdd(values[0], 1);")
        check("outputData[i] = ${"(".repeat(512)}i${")".repeat(512)};")
        val fragment = """
            [shader("fragment")] float shade(float4 p : SV_Position) : SV_Target {
                if (p.x < 32) return ddx(p.y);
                return 0;
            }
        """.trimIndent()
        assertEquals(Hazard.DERIVATIVE, sourceSafety(fragment).single().kind)
        assertTrue(sourceSafety(fragment.replace("ddx", "abs")).isEmpty())
        assertTrue(sourceSafety(fragment.replace("p.x", "1")).isEmpty())
        val earlyReturn = fragment.replace("return ddx(p.y);", "return 1;").replace("return 0;", "return ddy(p.x);")
        assertEquals(Hazard.DERIVATIVE, sourceSafety(earlyReturn).single().kind)
    }

    @Test
    fun cancellationPropagatesThroughBothProofs() {
        for (source in listOf(true, false)) {
            val indicator = EmptyProgressIndicator()
            assertThrows(ProcessCanceledException::class.java) {
                ProgressManager.getInstance().runProcess({
                    indicator.cancel()
                    if (source) sourceSafety(shader("values[i] = i;")) else computeSafety(byteArrayOf(), "main", "")
                }, indicator)
            }
        }
    }

    @Test
    fun highlightsOffendingArrayInEditorAndBatch() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("ShaderSafety")
        fixture.setUp()
        try {
            val file = fixture.configureByText("bounds.slang", shader("values[i] = i;"))
            for (live in listOf(true, false)) {
                val issue = ShaderSafetyInspection().checkFile(file, InspectionManager.getInstance(file.project), live).orEmpty().single()
                assertEquals("values", issue.psiElement.text)
                assertTrue("32–63" in issue.descriptionTemplate)
            }
        } finally {
            fixture.tearDown()
        }
    }
}
