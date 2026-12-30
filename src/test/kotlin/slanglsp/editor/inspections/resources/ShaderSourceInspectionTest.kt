package slanglsp.editor.inspections.resources

import com.intellij.codeInspection.InspectionManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.usages.UsageViewManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.UsagePositionPresentation

internal class ShaderSourceInspectionTest {
    @Test
    fun findListsOnlyOutputsThatConflictInTheSameEntry() {
        val source = """
            struct Result {
                float4 position : SV_Position;
                float4 color : sv_position;
            };
            [shader("vertex")] Result main(float4 input : SV_Position) {}
            [shader("vertex")] float4 unrelated() : SV_Position {}
        """.trimIndent()
        val fixture = NativeServerSupport.isolatedFixture("OutputConflicts")
        runInEdtAndWait {
            fixture.setUp()
            try {
                val file = fixture.configureByText("outputs.slang", source)
                val manager = InspectionManager.getInstance(fixture.project)
                val problem = checkNotNull(StageOutputInspection().checkFile(file, manager, true)).single()
                val action = checkNotNull(problem.fixes).single()
                assertEquals("Show conflicting outputs", action.familyName)
                action.applyFix(fixture.project, problem)
                val views = UsageViewManager.getInstance(fixture.project)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Conflicting shader outputs appear in Find", { views.selectedUsageView?.usages?.size == 2 }, 10,
                )
                val view = checkNotNull(views.selectedUsageView)
                try {
                    assertEquals(setOf(source.indexOf("SV_Position"), source.indexOf("sv_position")),
                        view.usages.map { (it as UsagePositionPresentation).navigationOffset }.toSet())
                } finally {
                    view.close()
                }
            } finally {
                fixture.tearDown()
            }
        }
    }

    @Test
    fun negativeTexelSliceAndMipAreAnchoredAtTheirSigns() {
        val source = """
            [[vk::binding(2, 0)]] Texture2DArray<float4> image;
            Texture2D<float4> tex : register(t1);
            float4 read(int x, int y, int2 pixel) {
                return image.Load(int4(x, y, -3, 0)) + tex.Load(int3(x, y, -2))
                    + tex.mips[-1][int2(x, y)] + tex.Load(int3(-4, y, 0))
                    + tex.Load(int3(pixel, -5));
            }
        """.trimIndent()
        assertEquals(
            listOf("-3", "-2", "-1", "-4", "-5").map { source.indexOf(it) },
            shaderFindings(source).textureLoads.keys.map { it.start },
        )
    }

    @Test
    fun customTextureTypeIsSkipped() {
        val source = """
            struct Texture2D { int Load(int3 location) { return location.z; } };
            Texture2D data;
            int read() { return data.Load(int3(0, 0, -1)); }
        """.trimIndent()
        assertTrue(shaderFindings(source).textureLoads.isEmpty())
    }

    @Test
    fun samplingOffsetsExpressionsAndUnknownExtentsAreSkipped() {
        val source = """
            Texture2D<float4> t;
            float4 read(int x, SamplerState s) {
                // t.Load(int3(0, 0, -1))
                return t.SampleLevel(s, float2(0), -2) + t.Load(int3(-1, 0, 0), int2(1, 0))
                    + t.Load(int3(999, 999, 20)) + t.Load(int3(x, 0, -1 + 2)) + t.Load(int3(0, 0, -0));
            }
        """.trimIndent()
        assertTrue(shaderFindings(source).textureLoads.isEmpty())
    }

    @Test
    fun shadowedAndUnresolvedReceiversAreSkipped() {
        val source = """
            Texture2D<float4> t;
            float4 read(Custom t) { return t.Load(int3(0, 0, -1)) + other.mips[-1][0]; }
        """.trimIndent()
        assertTrue(shaderFindings(source).textureLoads.isEmpty())
    }

    @Test
    fun outputsAreScopedToTheirOwnStageAndEntry() {
        val source = """
            struct Vertex { float4 a : SV_Position; float4 b : sv_position; };
            [shader("vertex")] Vertex first() { return Vertex(0, 1); }
            [shader("fragment")] uint second(out uint c : SV_Coverage) : SV_Coverage { c = 0; return 1; }
            [shader("vertex")] float4 third() : SV_Position { return 1; }
        """.trimIndent()
        assertEquals(
            listOf(source.indexOf("sv_position"), source.lastIndexOf("SV_Coverage")),
            shaderFindings(source).stageOutputs.keys.map { it.start },
        )
    }

    @Test
    fun inputSemanticsUnusedStructsAndTargetDependentLocationsAreSkipped() {
        val source = """
            struct Unused { float4 a : SV_Position; float4 b : SV_Position; };
            struct Colors { float4 a : SV_Target; float4 b : SV_Target0; float4 c : SV_Target; };
            [shader("fragment")] Colors color() { return Colors(0, 1, 2); }
            [shader("fragment")] uint mask(uint inputMask : SV_Coverage) : SV_Coverage { return inputMask; }
            [shader("fragment")] float depth(out float d : SV_Depth) : SV_Depth { d = 0; return 1; }
        """.trimIndent()
        assertTrue(shaderFindings(source).stageOutputs.isEmpty())
    }

    @Test
    fun conditionalSourcesAreSkipped() {
        val source = """
            #if ENABLED
            Texture2D<float4> t;
            [shader("vertex")] float4 main(out float4 c : SV_Position) : SV_Position {
                c = 0;
                return t.Load(int3(0, 0, -1));
            }
            #endif
        """.trimIndent()
        val findings = shaderFindings(source)
        assertTrue(findings.textureLoads.isEmpty())
        assertTrue(findings.stageOutputs.isEmpty())
    }

    @Test
    fun oversizedFilesAndTokenStreamsNeverReportPartialResults() {
        val source = """
            Texture2D<float4> t;
            [shader("vertex")] float4 main(out float4 c : SV_Position) : SV_Position {
                c = 0;
                return t.Load(int3(0, 0, -1));
            }
        """.trimIndent()
        val complete = shaderFindings(source.padEnd(MAX_SOURCE_LENGTH))
        assertEquals("t", complete.textureLoads.values.single())
        assertEquals("SV_Position", complete.stageOutputs.values.single().semantic)
        for (oversized in listOf(source.padEnd(MAX_SOURCE_LENGTH + 1), source + ";".repeat(MAX_TOKENS))) {
            val findings = shaderFindings(oversized)
            assertTrue(findings.textureLoads.isEmpty())
            assertTrue(findings.stageOutputs.isEmpty())
        }
    }

    @Test
    fun sharedOutputRecordsDoNotExpandPerParameterOrEntry() {
        val source = buildString {
            appendLine("struct Large {")
            repeat(4_500) { appendLine("float4 field$it : TEXCOORD$it;") }
            appendLine("float4 position : SV_Position; };")
            repeat(250) { appendLine("""[shader("vertex")] Large v$it() {}""") }
            append("""[shader("vertex")] void many(""")
            repeat(7_000) { append("out Large p$it,") }
            appendLine("out Large last) {}")
            appendLine("""[shader("fragment")] uint mask(out uint a : SV_Coverage, out uint b : SV_Coverage) : SV_Coverage {}""")
        }
        val findings = shaderFindings(source)
        assertEquals(listOf("SV_Position", "SV_Coverage"), findings.stageOutputs.values.map { it.semantic })
        assertEquals(3, findings.stageOutputs.values.last().sites().size)
        assertEquals(source.indexOf("SV_Coverage", source.indexOf("uint b")), findings.stageOutputs.keys.last().start)
    }
}
