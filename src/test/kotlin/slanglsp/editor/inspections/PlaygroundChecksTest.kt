package slanglsp.editor.inspections

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import slanglsp.editor.inspections.contracts.hostAssertions
import slanglsp.editor.inspections.contracts.layoutMismatches
import slanglsp.editor.inspections.expressions.ExpressionIssue
import slanglsp.editor.inspections.expressions.expressionFindings
import slanglsp.editor.inspections.resources.shaderFindings
import slanglsp.editor.inspections.synchronization.divergentBarriers

internal class PlaygroundChecksTest {
    @Test
    fun examplesReportAllEightChecksAndClearAfterSuggestedEdits() = runBlocking(Dispatchers.IO) {
        fun example(name: String) = Files.readString(Path.of("dev/playground/checks", name))

        val arithmetic = example("arithmetic.slang")
        assertEquals(
            listOf(ExpressionIssue.DIVISION, ExpressionIssue.NORMALIZE, ExpressionIssue.SATURATE, ExpressionIssue.OVERWRITE),
            expressionFindings(arithmetic).map { it.issue },
        )
        val corrected = arithmetic.replace("samples / 4;", "samples / 4.0;")
            .replace("float3(0)", "float3(0, 1, 0)")
            .replace("> 1.0", ">= 1.0")
            .replace("attenuation = 1.0;", "")
        assertEquals(0, expressionFindings(corrected).size)

        val texture = example("texture.slang")
        assertEquals(1, shaderFindings(texture).textureLoads.size)
        assertEquals(0, shaderFindings(texture.replace("-1", "0")).textureLoads.size)
        val outputs = example("outputs.slang")
        assertEquals(1, shaderFindings(outputs).stageOutputs.size)
        assertEquals(0, shaderFindings(outputs.replace("color : SV_Position", "color : COLOR0")).stageOutputs.size)
        val barrier = example("barrier.slang")
        assertEquals(1, divergentBarriers(barrier).size)
        assertEquals(0, divergentBarriers(barrier.replace("if (lane == 0)", "")).size)

        val layout = example("layout.slang")
        val header = example("particle.hpp")
        fun mismatches(source: String) = layoutMismatches(source) { path, host ->
            assertEquals("particle.hpp", path)
            hostAssertions(header, host)
        }
        assertEquals(setOf(16L to 32L, 4L to 16L), mismatches(layout).map { it.expected to it.actual }.toSet())
        assertEquals(0, mismatches(layout.replace("Std430DataLayout", "ScalarDataLayout")).size)
    }
}
