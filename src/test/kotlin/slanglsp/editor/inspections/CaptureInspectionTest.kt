package slanglsp.editor.inspections

import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.analysis.sourceDigest
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.FindingKind
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.RuntimeSource
import slanglsp.gpu.runtime.ShaderSource
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.runtime.runtimeFragment
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature
import slanglsp.renderdoc.renderPanel

internal class CaptureInspectionTest {
    @Test
    fun outputObservationsAreOptInAndDetailsIdentifyBothWrites() {
        val fixture = NativeServerSupport.isolatedFixture("GpuInspectionDetails")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val inspections = LocalInspectionEP.LOCAL_INSPECTION.extensionList.filter { it.shortName.orEmpty().startsWith("Slang") }
                assertEquals(
                    setOf("SlangGpuOverwrite", "SlangGpuUnconsumed"),
                    inspections.filterNot { it.enabledByDefault }.map { it.shortName }.toSet(),
                )
                val gpu = inspections.filter { it.shortName.startsWith("SlangGpu") }
                assertEquals(6, gpu.size)
                assertEquals(6, gpu.map { (it.instantiateTool() as CaptureInspection).staticDescription }.distinct().size)

                val source = """
                    struct Output { float4 color : SV_Target0; };
                    [shader("fragment")] Output main() { return Output(1); }
                """.trimIndent()
                val file = fixture.configureByText("light.frag.slang", source).virtualFile
                val shader = ShaderModule(
                    entry = "main", stage = "Pixel", sources = listOf(DebugSource(file.path, sourceDigest(source))),
                    outputs = listOf(Signature(slot = 0, system = "ColorOutput")),
                )
                val write = ResourceAccess(
                    "image", AccessMode.WRITE, "ColorTarget", region = Region(mips = 1, layers = 1), shader = "p", slot = 0,
                )
                val barrier = ResourceAccess("image", AccessMode.BARRIER, "Barrier")
                val frame = FrameAnalysis(
                    shaders = mapOf("p" to shader),
                    resources = listOf(GpuResource("image", "Texture", width = 64, height = 64, mips = 1, layers = 1)),
                    events = listOf(
                        FrameEvent(7, marker = "Lighting", accesses = listOf(write), shaders = listOf("p")),
                        FrameEvent(21, marker = "Resolve", accesses = listOf(barrier, write), shaders = listOf("p")),
                    ),
                )
                val metadata = CaptureMetadata(
                    CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
                    null, null, 0, 2, setOf("Pixel"), true, frame,
                )
                val versions = ResourceVersions(metadata, ShaderWorkspace(mapOf(file.path to source), "config"), "config")
                val fragment = runtimeFragment(
                    "light.rdc", 0, versions, mapOf(file.path to RuntimeSource(file, ShaderSource(file.path, source))),
                )
                val findings = fragment.files.getValue(file.path).findings.getValue(source.indexOf("color"))
                val overwrite = findings.single { it.kind == FindingKind.OVERWRITE }
                assertEquals(CapturedSite("light.rdc", 21, 1), overwrite.nextWrite)
                assertEquals(21L, findings.single { it.kind == FindingKind.UNCONSUMED }.event)
                val choice = CaptureChoice(fragment, CapturedSite("light.rdc", 7, 0))
                val values = overwrite.properties(choice).map { it.value }
                assertTrue(values.containsAll(listOf("7", "21", "Lighting", "Resolve", "image")), values.toString())
                val details = CaptureDetails(overwrite, message("gpu.overwrite"))
                val popup = details.popup(fixture.editor, choice)
                try {
                    val links = UIUtil.findComponentsOfType(popup.content, ActionLink::class.java).map { it.text }
                    assertEquals(listOf(message("gpu.detail.goToWrite")), links)
                    renderPanel(popup.content, "overwrite-details", 560, 460)
                } finally {
                    Disposer.dispose(popup)
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
