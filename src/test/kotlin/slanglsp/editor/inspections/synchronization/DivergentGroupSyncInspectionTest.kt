package slanglsp.editor.inspections.synchronization

import com.intellij.codeInspection.InspectionManager
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport

internal class DivergentGroupSyncInspectionTest {
    private val call = "GroupMemoryBarrierWithGroupSync();"
    private val guard = "if (lane == 0) $call"

    private fun shader(body: String, dimensions: String = "8, 2, 1") = """
        [shader("compute")]
        [numthreads($dimensions)]
        void main(uint lane : SV_GroupIndex, uint3 local : SV_GroupThreadID,
                  uint3 global : SV_DispatchThreadID, uint3 groupIndex : SV_GroupID) {
            $body
        }
    """.trimIndent()

    @Test
    fun highlightsOnlyTheCallNameInEditorAndBatch() {
        val fixture = NativeServerSupport.isolatedFixture("DivergentGroupSync")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val file = fixture.configureByText("sync.slang", shader("$guard\n$call"))
                val inspection = DivergentGroupSyncInspection()
                val manager = InspectionManager.getInstance(fixture.project)
                for (onTheFly in listOf(true, false)) {
                    val warning = inspection.checkFile(file, manager, onTheFly).orEmpty().single()
                    assertEquals("GroupMemoryBarrierWithGroupSync", warning.psiElement.text)
                    assertEquals(file.text.indexOf(call), warning.psiElement.textOffset)
                    assertEquals(message("sync.divergent.problem", "SV_GroupIndex"), warning.descriptionTemplate)
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun checksAllThreeBarriersAndBothBranches() {
        val source = shader("""
            if (lane < 8u) { work(); $call }
            if (local.y != 1) DeviceMemoryBarrierWithGroupSync();
            if (global.x >= 9) work(); else { AllMemoryBarrierWithGroupSync(); }
        """)
        assertEquals(
            listOf(
                DivergentBarrier(source.indexOf(call), "SV_GroupIndex"),
                DivergentBarrier(source.indexOf("DeviceMemory"), "SV_GroupThreadID"),
                DivergentBarrier(source.indexOf("AllMemory"), "SV_DispatchThreadID"),
            ),
            divergentBarriers(source),
        )
    }

    @Test
    fun excludesUniformOrUncertainConditions() {
        for (condition in listOf(
            "groupIndex.x == 0", "local.z == 0", "global.z != 0", "global.x < 8", "global.x > 7",
            "lane >= 16", "lane == 16", "lane < 0", "local.y <= 1", "lane == lane",
            "obj.lane == 0", "lane == 0 || true", "all(lane == 0)", "lane / 16 == 0",
        )) {
            assertTrue(divergentBarriers(shader("if ($condition) $call")).isEmpty(), condition)
        }
        assertTrue(divergentBarriers(shader(guard, "1, 1, 1")).isEmpty())
        assertTrue(divergentBarriers(shader(guard, "N, 1, 1")).isEmpty())
    }

    @Test
    fun keepsParameterAndCallIdentityLocal() {
        for (source in listOf(
            shader("{ uint lane = 0; $guard }"),
            shader("lane = 0; $guard"),
            shader("reset(lane); $guard"),
            shader("if (lane == 0) obj.$call"),
            shader("if (lane == 0) GroupMemoryBarrier();"),
            shader("if (false) { $guard }"),
            shader("return; $guard"),
            shader("// $guard\nlog(\"$guard\");"),
            shader(guard).replace("compute", "mesh"),
            shader("") + "\nvoid helper(uint lane) { $guard }",
            shader(guard) + "\nvoid GroupMemoryBarrierWithGroupSync() {}",
            "#define GroupMemoryBarrierWithGroupSync() noop()\n" + shader(guard),
            "#if FEATURE\n${shader(guard)}\n#endif",
        )) {
            assertTrue(divergentBarriers(source).isEmpty(), source)
        }
    }

    @Test
    fun requiresComputeStageAndMatchingSystemValueTypes() {
        for (source in listOf(
            shader(guard).replace("[shader(\"compute\")]", ""),
            shader(guard).replace("uint lane", "float lane"),
            shader(guard).replace("uint lane", "uint3 lane"),
            shader(guard).replace("uint lane", "Index lane"),
            shader("if (local.x == 0) $call").replace("uint3 local", "uint2 local"),
            shader("if (global.x == 0) $call").replace("uint3 global", "float3 global"),
        )) {
            assertTrue(divergentBarriers(source).isEmpty(), source)
        }
    }

    @Test
    fun skipsPossibleExternalBindingsAndLocalBarrierDeclarations() {
        for (declaration in listOf(
            "#include \"aliases.h\"",
            "#include <macros.h>",
            "import helpers;",
            "__include helpers;",
            "implementing helpers;",
            "using namespace helpers;",
            "void $call",
            "func GroupMemoryBarrierWithGroupSync() {}",
            "let GroupMemoryBarrierWithGroupSync = noop;",
        )) {
            val source = "$declaration\n${shader(guard)}"
            assertTrue(divergentBarriers(source).isEmpty(), source)
        }
        val inactive = "#if 0\n#include \"aliases.h\"\nimport helpers;\n#endif\n${shader(guard)}"
        assertEquals(listOf(DivergentBarrier(inactive.indexOf(call), "SV_GroupIndex")), divergentBarriers(inactive))
    }

    @Test
    fun preservesOffsetsAcrossDisabledCodeAndBoundsWork() {
        val source = shader("\n#if 0\n$guard\n#else\n$guard\n#endif\n")
        assertEquals(listOf(DivergentBarrier(source.lastIndexOf(call), "SV_GroupIndex")), divergentBarriers(source))
        assertTrue(divergentBarriers(source + " ".repeat(MAX_SOURCE_LENGTH)).isEmpty())
        assertTrue(divergentBarriers(source + ";".repeat(50_000)).isEmpty())
    }
}
