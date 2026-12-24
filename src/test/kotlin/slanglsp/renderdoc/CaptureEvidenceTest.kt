package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.psi.PsiManager
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.SlangBundle.message
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.editor.rendergraph.EventHistory
import slanglsp.editor.rendergraph.FrameMemory
import slanglsp.editor.rendergraph.bufferLayout
import slanglsp.editor.rendergraph.pixelEntries
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.layout
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.binding
import slanglsp.mcp.GpuQuery

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureEvidenceTest {
    @Test
    fun outputKeepsDirectAndCopiedReadsAtTheSameDeclaration() = withExtendedCapture {
        val source = fragment.files.values.single { it.file.name == "resolve.frag.slang" }
        runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(source.file))
            val output = checkNotNull(file.findElementAt(file.text.indexOf("directEmission")))
            val links = project.service<ResourceLinks>().targets(file).getValue(output.textOffset)
            assertEquals(setOf("gDirectTexture", "light"), links.map { it.target.fact.name }.toSet())
            val direct = links.filter { it.verified }.map { checkNotNull(it.runtime).read }
            assertEquals(listOf(14L, 24L), direct.sorted())
            val copied = links.filterNot { it.verified }
            assertEquals(listOf(33L, 39L), copied.map { checkNotNull(it.runtime).read }.sorted())
            assertTrue(copied.all { it.target.fact.name == "light" && it.runtime?.copies == listOf(27L) })
            for (link in copied) {
                val reference = checkNotNull(link.runtime)
                val (sourceAccess, destination) = reference.transfers.single()
                assertEquals(reference.writer?.resource, sourceAccess.resource)
                assertNotEquals(sourceAccess.resource, destination.resource)
                assertEquals(destination.resource, reference.access.resource)
                assertEquals(1L, reference.access.mip)
                assertEquals(1L, reference.access.layer)
                val reverse = fragment.files.getValue(link.target.path).links.getValue(link.target.fact.offset)
                assertTrue(reverse.any { it.runtime == reference && !it.outgoing })
            }
            assertEquals(2, verifiedTargets(output, producer = false).size)
            val markers = mutableListOf<LineMarkerInfo<*>>()
            ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
            val tooltip = checkNotNull(markers.single().lineMarkerTooltip)
            for (route in listOf("8 → 14", "8 → 24", "8 → 27 → 33", "8 → 27 → 39")) {
                assertTrue(route in tooltip, tooltip)
            }
        }
        val registry = project.service<CaptureRegistry>()
        registry.preferences(discover = false, automatic = false, probable = false)
        project.awaitCapture(path)
        runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(source.file))
            val links = project.service<ResourceLinks>().targets(file).getValue(file.text.indexOf("directEmission"))
            assertEquals(listOf(14L, 24L), links.map { checkNotNull(it.runtime).read }.sorted())
        }
    }

    @Test
    fun extendedGraphKeepsStorageAndCopyEvidenceConservative() = withExtendedCapture {
        assertEquals(5, passes.count { it.kind == OperationKind.DRAW })
        assertEquals(1, passes.count { it.kind == OperationKind.COMPUTE })
        val transfer = passes.single { it.kind == OperationKind.COPY }
        val stripped = scene.cards.getValue(NodeId.Operation(39))
        val light = stripped.inputs.single { it.name == "light" }
        val reflectedType = "Texture2D<float> · ${message("graph.reflected")}"
        assertEquals(2L, light.link.access.space)
        assertEquals(1L, light.link.access.slot)
        assertTrue(graph.capture.analysis.shaders.getValue(light.link.access.shader).sources.isEmpty())
        assertEquals(reflectedType, light.type)
        assertEquals(null, light.code?.jump)
        assertTrue(stripped.inputs.single { it.name == "tiles" }.type.startsWith("StructuredBuffer<"))
        assertEquals("float4 · ${message("graph.reflected")}", stripped.outputs.single().type)
        val blend = scene.cards.getValue(NodeId.Operation(33))
        assertEquals("Texture2D<float4>", blend.inputs.single { it.name == "light" }.type)
        val copyLinks = scene.paths.filter { it.edge.from == transfer.id || it.edge.to == transfer.id }
        assertEquals(2, copyLinks.size)
        for (link in copyLinks) {
            val marker = link.chevron.bounds2D
            assertFalse(scene.paths.any { it !== link && it.chevron.bounds2D.intersects(marker) })
        }
        assertEquals(Confidence.PROBABLE, diagram.incoming.getValue(transfer.id).single().confidence)
        val slice = diagram.outgoing.getValue(transfer.id).single().to
        val copied = scene.inspections.cards.getValue(slice as NodeId.Version).request
        assertEquals(1L, copied.mip)
        assertEquals(1L, copied.layer)
        assertEquals(256L, scene.inspections.cards.getValue(slice).width)
        assertEquals("vkCmdCopyImage", transfer.event.command)
        assertTrue(scene.cards.getValue(transfer.id).lines.any { "256 × 256" in it })
        assertFalse(scene.cards.getValue(transfer.id).lines.any { "512 × 512" in it })
        assertFalse(scene.inspections.cards.getValue(slice).partial)
        val source = scene.inspections.edges.getValue(diagram.incoming.getValue(transfer.id).single()).request
        assertTrue(source.before)
        assertEquals(transfer.event.id, source.event)
        val invalid = copied.copy(mip = 200)
        val images = loadImages(writes + listOf(source, invalid))
        fun center(request: ImageRequest): java.awt.Color {
            val image = checkNotNull(images.getValue(request).image)
            return java.awt.Color(image.getRGB(image.width / 2, image.height / 2))
        }
        assertEquals(Failure.UNSUPPORTED, images.getValue(invalid).failure)
        assertTrue(center(overwritten[0]).green in 175..185)
        assertTrue(center(overwritten[1]).green in 60..68)
        assertTrue(center(copied).red > 245)
        assertTrue(kotlin.math.abs(center(copied).green - center(source).green) <= 2)
        val readers = diagram.outgoing.getValue(slice)
        assertEquals(2, readers.map { it.access.view }.distinct().size)
        assertTrue(readers.all { it.confidence == Confidence.PROBABLE })
        assertEquals(layout(diagram), layout(diagram))
        val copies = graph.connections.filter { it.version.copies.isNotEmpty() }
        assertTrue(copies.isNotEmpty())
        assertTrue(copies.all { it.confidence != Confidence.VERIFIED })
        val storage = graph.connections.filter { it.consumer.access.evidence == "PS_RWResource" }
        assertTrue(storage.isNotEmpty())
        assertTrue(storage.all { it.confidence != Confidence.VERIFIED })
        val resource = storage.first().version.resource
        val layout = GpuQuery(fragment, true).layouts(resource)
        assertTrue("weight=32" in layout.toString(), layout.toString())
        val buffers = fragment.files.values.flatMap { it.buffers.values.flatten() }
        assertTrue(buffers.any { it.stride == 48L && it.count == 10L }, buffers.toString())
        assertTrue(fragment.verifiedCount >= 2)
    }

    @Test
    fun partialClearPreservesUntouchedColorAndDepth() = withExtendedCapture {
        val images = loadImages()
        assertEquals(2, clears.size)
        val load = clears.first()
        assertEquals("vkCmdBeginRendering", load.event.command)
        assertEquals("vkCmdClearAttachments", rectangle.event.command)
        assertEquals("Clear on load", scene.cards.getValue(load.id).title)
        assertEquals("Clear rectangle", scene.cards.getValue(rectangle.id).title)
        assertEquals(setOf("(-2, 4, 0.5, 1)", "0.75"), load.event.accesses.map { it.clearValue }.toSet())
        assertEquals(setOf("(NaN, Inf, 8, 1)", "0.25"), rectangle.event.accesses.map { it.clearValue }.toSet())
        assertTrue(rectangle.event.accesses.all { it.area == TransferArea(32, 48, 64, 32) && it.partial })
        assertEquals(2, scene.layout.preserved.size)
        assertTrue(diagram.incoming[rectangle.id].isNullOrEmpty())
        assertEquals(setOf("HDR color 0", "Depth"), diagram.preserved.map { scene.cards.getValue(it.from).title }.toSet())
        for ((from, to) in diagram.preserved) {
            val old = from as NodeId.Version
            val new = diagram.next.getValue(old)
            assertEquals(old, diagram.previous[new])
            assertEquals(rectangle.id, to)
            assertEquals(old.resource, new.resource)
            assertEquals(load.event.id, old.event)
            assertEquals(rectangle.event.id, new.event)
            assertTrue(scene.inspections.cards.getValue(new).partial)
            assertFalse(scene.inspections.cards.getValue(old).partial)
            assertFalse(diagram.trace(rectangle.id).any { it.from == old })
        }
        val targets = graph.capture.analysis.resources.filter { it.format in setOf("R32G32B32A32_FLOAT", "D32") }
        assertEquals(2, targets.size)
        for (target in targets) {
            val request = writes.single { it.resource == target.id && it.event == clears.last().event.id }
            assertTrue(images.getValue(request).image != null)
            val tile = checkNotNull(inspect(ReplayQuery(QueryKind.TEXELS, request)).tile)
            val hdr = target.format != "D32"
            var inside = 0
            for (y in 0 until 256) for (x in 0 until 256) {
                val i = y * 256 + x
                val changed = x in 32..95 && y in 48..79
                if (changed) inside++
                val red = tile.value(i, 0)
                if (!hdr) assertEquals(if (changed) 0.25 else 0.75, red)
                else if (changed) {
                    assertTrue(red.isNaN())
                    assertEquals(Double.POSITIVE_INFINITY, tile.value(i, 1))
                } else {
                    assertEquals(-2.0, red)
                    assertEquals(4.0, tile.value(i, 1))
                }
            }
            assertEquals(2048, inside)
        }
    }

    @Test
    fun storageRecordsRespectStrideAndOffsets() = withExtendedCapture {
        val storage = graph.connections.filter { it.consumer.access.evidence == "PS_RWResource" }
        val resource = storage.first().version.resource
        val bufferAccess = dispatch.event.accesses.single { it.resource == resource }
        val binding = graph.capture.analysis.shaders.getValue(bufferAccess.shader).binding(bufferAccess)
        val records = checkNotNull(bufferLayout(binding, bufferAccess.stride, bufferAccess.region.size))
        val query = ReplayQuery(QueryKind.BUFFER, event = dispatch.event.id, resource = resource, count = 480, compare = true)
        val page = checkNotNull(inspect(query).page)
        val decoded = records.decode(page.bytes, 0)
        assertEquals(10, decoded.size)
        assertEquals(listOf("0", "0.25", "1.0, 0.0, 0.0, 1.0", "0.5"), decoded.first())
        val record = fragment.bufferSources.getValue(bufferAccess)
        assertTrue(record.fields.containsKey("weight"))
        assertEquals("RWStructuredBuffer<Tile>", record.type)
        assertTrue(record.type in scene.cards.getValue(written).lines)
        assertTrue(Files.readString(directory.resolve("fill.comp.slang")).startsWith("Tile", record.offset))
        assertEquals(1, graph.versions(resource).size)
        assertTrue(bufferAccess.partial)
        assertEquals(3, storage.size)
        assertTrue(storage.all { it.version.event == dispatch.event.id })
        assertEquals("StructuredBuffer<Tile>", fragment.bufferSources.getValue(storage.first().consumer.access).type)
        val diff = records.compare(checkNotNull(page.priorBytes), page.bytes, 0)
        assertEquals(decoded.first(), diff.first().map { it.substringAfter(" → ") })
    }

    @Test
    fun pipelineReportsActiveDescriptorsAndConstants() = withExtendedCapture {
        val pipeline = inspect(ReplayQuery(QueryKind.PIPELINE, event = dispatch.event.id))
        fun property(group: PipelineGroup, label: String, vararg values: String) {
            assertTrue(PipelineProperty(group, label, values.toList()) in pipeline.properties, label)
        }
        property(PipelineGroup.CONSTANTS, "InlineUniform · Compute · material.color", "Float", "1.0, 0.0, 0.0, 1.0")
        assertEquals(Dimensions(1, 1, 1), pipeline.threads)
        assertTrue(checkNotNull(pipeline.groups?.invocations(pipeline.threads)) > 0)
        property(PipelineGroup.LAYOUT, "PushConstants +0", "8 B", "COMPUTE")
        property(PipelineGroup.CONSTANTS, "PushConstants · Compute · settings.scale", "Float", "0.25")
        property(PipelineGroup.CONSTANTS, "PushConstants · Compute · settings.weight", "Float", "0.5")
        assertTrue(pipeline.properties.any { it.label == "Set 2 · Binding 1" && it.group == PipelineGroup.BINDINGS })
        assertFalse(dispatch.event.accesses.any { it.slot == 1L })
        val resolve = inspect(ReplayQuery(QueryKind.PIPELINE, event = passes.first { it.kind == OperationKind.DRAW }.event.id))
        assertTrue(resolve.properties.any { it.label == "Set 2 · Binding 2" && it.group == PipelineGroup.LAYOUT })
        assertFalse(resolve.properties.any { it.group in setOf(PipelineGroup.BINDINGS, PipelineGroup.CONSTANTS) })
        val graphics = inspect(ReplayQuery(QueryKind.PIPELINE, event = output.event))
        assertTrue(graphics.properties.any { it.label == "Viewport[0] · width" && it.group == PipelineGroup.RASTER })
        assertTrue(graphics.properties.any { it.group == PipelineGroup.DEPTH })
        assertTrue(graphics.properties.any { it.group == PipelineGroup.BLEND })
    }

    @Test
    fun textureComparisonMatchesPixelPicksAndHistory() = withExtendedCapture {
        assertTrue(scene.inspections.cards.values.single { it.request == output }.comparable)
        val texels = inspect(ReplayQuery(QueryKind.TEXELS, output, compare = true, fingerprint = true))
        val tile = checkNotNull(texels.tile)
        val middle = 128 * 256 + 128
        assertTrue(checkNotNull(texels.prior).value(middle, 1) - tile.value(middle, 1) > 0.4)
        val rewrite = inspect(ReplayQuery(QueryKind.TEXELS, overwritten[2], compare = true, fingerprint = true))
        assertEquals(64, checkNotNull(texels.sliceDigest).length)
        assertEquals(texels.sliceDigest, rewrite.sliceDigest)
        assertEquals(texels.sliceDigest, inspect(ReplayQuery(QueryKind.TEXELS, output, step = 3, fingerprint = true)).sliceDigest)
        assertNotEquals(texels.sliceDigest, inspect(ReplayQuery(QueryKind.TEXELS, overwritten[0], fingerprint = true)).sliceDigest)
        val before = checkNotNull(rewrite.prior)
        val after = checkNotNull(rewrite.tile)
        for (i in 0 until 256 * 256) for (c in 0..3) assertEquals(before.value(i, c), after.value(i, c))
        // The final rendering instance starts with VK_ATTACHMENT_LOAD_OP_DONT_CARE.
        assertEquals(null, inspect(ReplayQuery(QueryKind.TEXELS, overwritten.last(), compare = true)).prior)
        for (p in listOf(0, 128, 255)) {
            val pick = inspect(ReplayQuery(QueryKind.PICK, output, x = p, y = p)).rows.single()
            for (i in 0..3) assertEquals(pick.cells[i + 1].toDouble(), tile.value(p * 256 + p, i), 1e-6)
        }
        val history = inspect(ReplayQuery(QueryKind.HISTORY, output, x = 128, y = 128))
        assertTrue(history.rows.any { it.event == output.event })
        runInEdtAndWait {
            var located = 0L
            val panel = EventHistory { located = it; false }
            val failed = ReplayRow(1, listOf("depthTestFailed", "old", "new"))
            panel.display(pixelEntries(history.rows + listOf(failed, failed)) { null })
            assertEquals(history.rows.size + 2, panel.events.model.size)
            assertEquals("depthTestFailed", panel.events.selectedValue.title)
            assertEquals(listOf("old", "new"), panel.events.selectedValue.details.map { it.second })
            val enter = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0)
            panel.events.getActionForKeyStroke(enter).actionPerformed(java.awt.event.ActionEvent(panel, 0, ""))
            assertEquals(1L, located)
            panel.display(pixelEntries(history.rows) { null })
            panel.addNotify()
            try {
                renderSidebar(panel, "pixel-history")
            } finally {
                panel.removeNotify()
            }
        }
    }

    @Test
    fun memoryAndCounterResultsAreEventScoped() = withExtendedCapture {
        val memory = FrameMemory(graph.capture.analysis)
        assertEquals(1, memory.intervals.count { it.resource.id == output.resource })
        assertTrue(memory.knownBytes > 0)
        val counters = inspect(ReplayQuery(QueryKind.COUNTERS))
        counters.rows.firstOrNull { it.cells.last() == "Seconds" }?.let {
            val times = inspect(ReplayQuery(QueryKind.MEASURE, counter = it.event))
            assertTrue(times.rows.any { row -> row.event == output.event && row.cells[2] == "3" })
        }
    }
}
