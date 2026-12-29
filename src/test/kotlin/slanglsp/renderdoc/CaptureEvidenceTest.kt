package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.editor.documentation.shaderInterfaceDeclaration
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.CaptureCommand
import slanglsp.editor.navigation.gpu.ConnectionUsage
import slanglsp.editor.navigation.gpu.ConnectionUsages
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.ShaderConnections
import slanglsp.editor.navigation.gpu.bufferLayout
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.imageRequest
import slanglsp.editor.navigation.gpu.routeText
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.binding
import slanglsp.mcp.GpuQuery

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureEvidenceTest {
    @Test
    fun indexedBuildResolvesStrippedStorageReader() = withExtendedCapture(withBuild = true) {
        val reads = graph.connections.filter { it.consumer.access.evidence == "PS_RWResource" }
        assertEquals(listOf(24L, 33L, 39L), reads.map { it.consumer.event })
        assertTrue(reads.all { it.current && it.confidence == Confidence.VERIFIED })
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        assertEquals(blend.file.path, graph.matches[reads.last().consumer.access.shader]?.source)
        assertEquals(setOf(24L, 33L, 39L), blend.invocations.values.flatten().map { it.event }.toSet())
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                blend.file.setBinaryContent(blend.file.contentsToByteArray() + "\n// edited".toByteArray())
            }
        }
        val edited = project.awaitCapture(path).versions
        assertEquals(null, edited.matches[reads.last().consumer.access.shader]?.source)
    }

    @Test
    fun outputKeepsDirectAndCopiedReadsAtTheSameDeclaration() = withExtendedCapture {
        val source = fragment.files.values.single { it.file.name == "resolve.frag.slang" }
        runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(source.file))
            val output = checkNotNull(file.findElementAt(file.text.indexOf("directEmission")))
            val outputChoice = captureChoices(file, output.textOffset).single()
            assertEquals(8L, outputChoice.site.event)
            assertFalse(outputChoice.before)
            assertTrue(outputChoice.supports(CaptureCommand.TEXTURE, true))
            assertFalse(outputChoice.supports(CaptureCommand.TEXTURE, false))
            val links = project.service<ResourceLinks>().targets(file).getValue(output.textOffset)
            assertEquals(setOf("gDirectTexture", "light"), links.map { it.target.fact.name }.toSet())
            val direct = links.filter { it.verified }.map { checkNotNull(it.runtime).read }
            assertEquals(listOf(14L, 24L), direct.sorted())
            val copied = links.filterNot { it.verified }
            assertEquals(listOf(33L), copied.map { checkNotNull(it.runtime).read })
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
            assertEquals(2, verifiedTargets(output).size)
            val markers = mutableListOf<LineMarkerInfo<*>>()
            ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
            assertTrue(markers.isEmpty(), "Captured connections already appear in Code Vision")
            val choices = ShaderConnections(links)
            assertEquals(null, choices.direct)
            val tentative = ShaderConnections(copied.toSet())
            assertEquals(null, tentative.direct)
            assertTrue(tentative.destinations.isEmpty())
            assertTrue(choices.destinations.all { it.retaining(copied.toSet()) == null })
            val probableOnly = ConnectionUsages(SmartPointerManager.createPointer(output), tentative)
            probableOnly.createUsageSearcher().generate { error("A probable route produced a usage: $it") }
            val handler = ConnectionUsages(SmartPointerManager.createPointer(output), choices)
            val rows = buildList {
                handler.createUsageSearcher().generate { add(it as ConnectionUsage) }
            }
            assertEquals(listOf("light", "gDirectTexture"), rows.map { it.element?.text })
            assertEquals(listOf(2, 1), rows.map { it.routes.size })
            assertTrue(rows.all { row -> row.routes.any { it.verified } })
            assertFalse("8 → 27 → 39" in rows.first().tooltipText)
            val labels = choices.routes.map(::routeText)
            for (route in listOf("8 → 14", "8 → 24", "8 → 27 → 33")) {
                assertTrue(labels.any { route in it }, labels.toString())
            }
        }
        val registry = project.service<CaptureRegistry>()
        registry.preferences(discover = false, automatic = false, probable = false)
        project.awaitCapture(path)
        runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(source.file))
            val links = project.service<ResourceLinks>().targets(file).getValue(file.text.indexOf("directEmission"))
            assertEquals(listOf(14L, 24L), links.map { checkNotNull(it.runtime).read }.sorted())
            assertEquals(8L, captureChoices(file, file.text.indexOf("directEmission")).single().site.event)
        }
    }

    @Test
    fun extendedGraphKeepsStorageAndCopyEvidenceConservative() = withExtendedCapture {
        assertEquals(5, passes.count { "Drawcall" in it.flags })
        assertEquals(1, passes.count { "Dispatch" in it.flags })
        val transfer = passes.single { it.command == "vkCmdCopyImage" }
        fun request(mode: AccessMode): ImageRequest {
            val ordinal = transfer.accesses.indices.single { transfer.accesses[it].mode == mode }
            return CaptureChoice(fragment, CapturedSite(path, transfer.id, ordinal)).imageRequest(false)
        }
        val copied = request(AccessMode.DESTINATION)
        val source = request(AccessMode.SOURCE)
        assertFalse(copied.before)
        assertEquals(1L, copied.mip)
        assertEquals(1L, copied.layer)
        assertTrue(source.before)
        assertEquals(transfer.id, source.event)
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
        val copies = graph.connections.filter { it.version.copies.isNotEmpty() }
        assertTrue(copies.isNotEmpty())
        assertTrue(copies.all { it.confidence != Confidence.VERIFIED })
        val storage = graph.connections.filter { it.consumer.access.evidence == "PS_RWResource" }
        assertTrue(storage.isNotEmpty())
        assertEquals(listOf(24L, 33L), storage.filter { it.confidence == Confidence.VERIFIED }.map { it.consumer.event })
        assertEquals(listOf(39L), storage.filter { it.confidence != Confidence.VERIFIED }.map { it.consumer.event })
        assertEquals(listOf(0L to 4L, 16L to 16L, 32L to 4L),
            storage.first().version.writtenRanges.map { it.offset to it.size })
        assertTrue(copies.all { it.version.exactTransfer })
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
        assertEquals("vkCmdBeginRendering", load.command)
        assertEquals("vkCmdClearAttachments", rectangle.command)
        assertEquals(setOf("(-2, 4, 0.5, 1)", "0.75"), load.accesses.map { it.clearValue }.toSet())
        assertEquals(setOf("(NaN, Inf, 8, 1)", "0.25"), rectangle.accesses.map { it.clearValue }.toSet())
        assertTrue(rectangle.accesses.all { it.area == TransferArea(32, 48, 64, 32) && it.partial })
        val targets = graph.capture.analysis.resources.filter { it.format in setOf("R32G32B32A32_FLOAT", "D32") }
        assertEquals(2, targets.size)
        for (target in targets) {
            val request = writes.single { it.resource == target.id && it.event == clears.last().id }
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
        val bufferAccess = dispatch.accesses.single { it.resource == resource }
        val binding = graph.capture.analysis.shaders.getValue(bufferAccess.shader).binding(bufferAccess)
        val records = checkNotNull(bufferLayout(binding, bufferAccess.stride, bufferAccess.region.size))
        val query = ReplayQuery(QueryKind.BUFFER, event = dispatch.id, resource = resource, count = 480, compare = true)
        val page = checkNotNull(inspect(query).page)
        val decoded = records.decode(page.bytes, 0)
        assertEquals(10, decoded.size)
        assertEquals(listOf("0", "0.25", "1.0, 0.0, 0.0, 1.0", "0.5"), decoded.first())
        val record = fragment.bufferSources.getValue(bufferAccess)
        val hints = project.service<SelectedEvent>()
        runInEdtAndWait {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(fragment.files.getValue(record.path).file))
            val entry = file.text.indexOf("main")
            val declaration = checkNotNull(shaderInterfaceDeclaration(checkNotNull(file.findElementAt(entry))))
            assertTrue("1 × 1 × 1" in declaration.html(project))
            assertEquals(dispatch.id, captureChoices(file, entry).single().site.event)
            val choices = captureChoices(file, record.fields.getValue("weight"))
            val write = choices.single { !it.before }
            assertTrue(write.supports(CaptureCommand.BUFFER, true))
            assertEquals(bufferAccess, write.access)
            assertEquals(480L, bufferAccess.region.size)
            assertEquals(48, records.stride)
            assertTrue(hints.values(file).isEmpty())
            hints.inspect(fragment, write.site)
            val values = hints.values(file)
            assertTrue(values.values.none { '#' in it })
            assertTrue(values.values.any { "0.25" in it }, values.toString())
            assertTrue(values.values.any { "0.5" in it }, values.toString())
            val stale = hints.inspect(fragment, write.site, record = 1)
            val current = hints.inspect(fragment, write.site)
            current(mapOf("weight" to "42"), null)
            stale(mapOf("weight" to "17"), null)
            assertFalse(hints.beforeModification(fragment, write.site))
            assertTrue(hints.values(file).values.any { it.endsWith("42") })
            hints.clearSelection()
            assertTrue(hints.values(file).isEmpty())
        }
        assertTrue(record.fields.containsKey("weight"))
        assertEquals("RWStructuredBuffer<Tile>", record.type)
        assertTrue(Files.readString(directory.resolve("fill.comp.slang")).startsWith("Tile", record.offset))
        assertEquals(1, graph.versions(resource).size)
        assertTrue(bufferAccess.partial)
        assertEquals(3, storage.size)
        assertTrue(storage.all { it.version.event == dispatch.id })
        assertEquals("StructuredBuffer<Tile>", fragment.bufferSources.getValue(storage.first().consumer.access).type)
        val diff = records.compare(checkNotNull(page.priorBytes), page.bytes, 0)
        assertEquals(decoded.first(), diff.first().map { it.substringAfter(" → ") })
    }

    @Test
    fun pipelineReportsActiveDescriptorsAndConstants() = withExtendedCapture {
        val detail = runBlocking(Dispatchers.IO) {
            project.service<TexturePreviews>().preview(
                path, fragment.digest, RenderDocOperation.Bindings(dispatch, fragment.frame.shaders),
            )
        }
        assertEquals(dispatch.descriptors, detail.descriptors)
        assertEquals(dispatch.push, detail.push)
        val pipeline = inspect(ReplayQuery(QueryKind.PIPELINE, event = dispatch.id))
        fun property(group: PipelineGroup, label: String, vararg values: String) {
            assertTrue(PipelineProperty(group, label, values.toList()) in pipeline.properties, label)
        }
        property(PipelineGroup.CONSTANTS, "InlineUniform · Compute · material.color", "Float", "1.0, 0.0, 0.0, 1.0")
        assertEquals(Dimensions(1, 1, 1), pipeline.threads)
        assertEquals(pipeline.groups, dispatch.groups)
        assertEquals(pipeline.threads, fragment.frame.shaders.getValue(dispatch.shaders.single()).threads)
        assertTrue(checkNotNull(pipeline.groups?.invocations(pipeline.threads)) > 0)
        property(PipelineGroup.LAYOUT, "PushConstants +0", "8 B", "COMPUTE")
        property(PipelineGroup.CONSTANTS, "PushConstants · Compute · settings.scale", "Float", "0.25")
        property(PipelineGroup.CONSTANTS, "PushConstants · Compute · settings.weight", "Float", "0.5")
        assertTrue(pipeline.properties.any { it.label == "Set 2 · Binding 1" && it.group == PipelineGroup.BINDINGS })
        assertFalse(dispatch.accesses.any { it.slot == 1L })
        val resolve = inspect(ReplayQuery(QueryKind.PIPELINE, event = passes.first { "Drawcall" in it.flags }.id))
        assertTrue(resolve.properties.any { it.label == "Set 2 · Binding 2" && it.group == PipelineGroup.LAYOUT })
        assertFalse(resolve.properties.any { it.group in setOf(PipelineGroup.BINDINGS, PipelineGroup.CONSTANTS) })
        val graphics = inspect(ReplayQuery(QueryKind.PIPELINE, event = output.event))
        assertTrue(graphics.properties.any { it.label == "Viewport[0] · width" && it.group == PipelineGroup.RASTER })
        assertTrue(graphics.properties.any { it.group == PipelineGroup.DEPTH })
        assertTrue(graphics.properties.any { it.group == PipelineGroup.BLEND })
    }

    @Test
    fun textureComparisonMatchesPixelPicksAndHistory() = withExtendedCapture {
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
        assertTrue(history.rows.all { it.event <= output.event })
        val prior = inspect(ReplayQuery(QueryKind.HISTORY, output.copy(before = true), x = 128, y = 128))
        assertTrue(prior.rows.all { it.event < output.event })
    }

    @Test
    fun counterResultsAreEventScoped() = withExtendedCapture {
        val counters = inspect(ReplayQuery(QueryKind.COUNTERS))
        counters.rows.firstOrNull { it.cells.last() == "Seconds" }?.let {
            val times = inspect(ReplayQuery(QueryKind.MEASURE, event = output.event, counter = it.event))
            val result = times.rows.single()
            assertEquals(output.event, result.event)
            assertEquals("3", result.cells[2])
        }
    }
}
