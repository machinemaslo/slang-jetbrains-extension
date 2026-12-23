package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.content.ContentFactory
import com.intellij.util.xmlb.XmlSerializer
import java.awt.event.MouseWheelEvent
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.unused.observedUses
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.editor.rendergraph.GraphEditor
import slanglsp.editor.rendergraph.bufferLayout
import slanglsp.editor.rendergraph.FrameMemory
import slanglsp.editor.rendergraph.FramePanel
import slanglsp.editor.rendergraph.EventHistory
import slanglsp.editor.rendergraph.pixelEntries
import slanglsp.editor.rendergraph.GraphEditors
import slanglsp.editor.rendergraph.GraphFile
import slanglsp.editor.rendergraph.CaptureBrowser
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphPreviews
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.ImagePanel
import slanglsp.editor.rendergraph.ShaderReviewModel
import slanglsp.editor.rendergraph.GraphViewport
import slanglsp.editor.rendergraph.DescriptorPanel
import slanglsp.editor.rendergraph.InspectionSession
import slanglsp.editor.rendergraph.InspectorTree
import slanglsp.editor.rendergraph.InspectorView
import slanglsp.editor.rendergraph.PassPanel
import slanglsp.editor.rendergraph.TextureFile
import slanglsp.editor.rendergraph.Thumbnail
import slanglsp.editor.rendergraph.stageName
import slanglsp.gpu.CaptureGraph
import slanglsp.gpu.Confidence
import slanglsp.gpu.ResourceLinks
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.binding
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.frameGraph
import slanglsp.gpu.graph.layout
import slanglsp.gpu.graph.project
import slanglsp.mcp.GpuQuery
import slanglsp.settings.project.GpuConfigurable

internal class CaptureDiscoveryTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    fun extendedGraphKeepsStorageAndCopyEvidenceConservative(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ExtendedFrame")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
        try {
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(project, true)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                for (name in listOf("resolve.frag", "tonemap.frag", "fill.comp", "blend.frag")) {
                    fixture.addFileToProject("$name.slang", Files.readString(directory.resolve("$name.slang")))
                }
            }
            val registry = project.service<CaptureRegistry>()
            fun projectFiles() = Files.walk(Path.of(fixture.tempDirPath)).use { it.toList().toSet() }
            val originals = projectFiles()
            val capture = Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED"))
            val path = runBlocking {
                registry.importCapture(capture, project.shaderConfiguration(), refresh = true).revision.path
            }
            val index = project.service<RuntimeIndex>()
            val fragment = runBlocking {
                withTimeout(30.seconds) {
                    while (path !in index.snapshot.fragments) delay(50.milliseconds)
                    index.snapshot.fragments.getValue(path)
                }
            }
            val graph = fragment.versions
            val diagram = frameGraph(graph)
            val passes = diagram.nodes.values.filterIsInstance<FrameNode.Pass>()
            assertEquals(5, passes.count { it.kind == OperationKind.DRAW })
            assertEquals(1, passes.count { it.kind == OperationKind.COMPUTE })
            val transfer = passes.single { it.kind == OperationKind.COPY }
            val scene = GraphScene(diagram, layout(diagram), fragment)
            if (System.getenv("SLANG_GRAPH_PROFILE") == "1") {
                profileGraph(project, path, graph.capture, scene, temp)
            }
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
            val writes = scene.inspections.cards.values.map { it.request }.filterNot { it.before }
            val overwritten = writes.groupBy { it.resource }.values.single { it.size == 4 }.sortedBy { it.event }
            val invalid = copied.copy(mip = 200)
            val images = runBlocking {
                (writes + listOf(source, invalid)).chunked(IMAGE_BATCH).fold(emptyMap<ImageRequest, Preview>()) { result, batch ->
                    result + project.service<TexturePreviews>().load(path, fragment.digest, batch)
                }
            }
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
            fun inspect(query: ReplayQuery) = runBlocking {
                project.service<TexturePreviews>().inspect(path, fragment.digest, query)
            }
            val clears = passes.filter { it.kind == OperationKind.CLEAR }.sortedBy { it.event.id }
            assertEquals(2, clears.size)
            val load = clears.first()
            val rectangle = clears.last()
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
            val dispatch = passes.single { it.kind == OperationKind.COMPUTE }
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
            val written = diagram.outgoing.getValue(dispatch.id).single().to
            assertTrue(record.type in scene.cards.getValue(written).lines)
            assertTrue(Files.readString(directory.resolve("fill.comp.slang")).startsWith("Tile", record.offset))
            assertEquals(1, graph.versions(resource).size)
            val constants = diagram.incoming.getValue(dispatch.id)
            val pushEdge = constants.single { it.access.evidence == "PushConstants" }
            val inline = constants.single { it.access.evidence == "InlineUniform" }
            assertEquals(3L, inline.access.slot)
            assertEquals("material", scene.cards.getValue(inline.from).title)
            val material = checkNotNull((diagram.nodes.getValue(inline.from) as FrameNode.Resource).push)
            assertEquals(16, material.size)
            assertEquals("1.0, 0.0, 0.0, 1.0", material.fields.single().value)
            assertTrue(graph.versions(inline.access.resource).isEmpty())
            val push = checkNotNull((diagram.nodes.getValue(pushEdge.from) as FrameNode.Resource).push)
            assertEquals("settings", scene.cards.getValue(pushEdge.from).title)
            val cards = listOf(pushEdge.from, inline.from, written).map { scene.cards.getValue(it) }
            val presentations = cards.map { checkNotNull(it.binding) }
            assertEquals(listOf("ConstantBuffer<FillSettings>", "ConstantBuffer<Material>", "RWStructuredBuffer<Tile>"),
                presentations.map { it.type.text })
            assertTrue(presentations.all { it.type.jump != null })
            assertEquals(listOf("8 B", "16 B", "480 B"), presentations.map { it.size })
            assertEquals("10 records × 48 B", presentations.last().values.single().text)
            val preview = checkNotNull(presentations.last().preview)
            val sampleQuery = checkNotNull(preview.request)
            assertEquals(48, sampleQuery.count)
            assertEquals(dispatch.event.id, sampleQuery.event)
            assertFalse(sampleQuery.before)
            val sample = checkNotNull(inspect(sampleQuery).page).bytes
            renderGraphSamples(scene, images, preview.link, sample)
            assertEquals(listOf("[0].scale = 0.25", "[0].tint = 1, 0, 0, 1", "[0].weight = 0.5"),
                preview.sample(sample).map { it.text })
            assertEquals(java.awt.Color.RED, preview.sample(sample)[1].color)
            lateinit var canvasHost: javax.swing.JPanel
            lateinit var scheduled: GraphCanvas
            runInEdtAndWait {
                scheduled = GraphCanvas(scene, {}, { _, _ -> }, {})
                scheduled.setSize(600, 400)
                canvasHost = javax.swing.JPanel(null).apply {
                    add(scheduled)
                    addNotify()
                }
            }
            runBlocking {
                withContext(Dispatchers.EDT) {
                    val canvas = scheduled
                    val scheduler = GraphPreviews(project.service<TexturePreviews>(), path, scene, canvas, ImagePanel())
                    val work = launch { scheduler.observe() }
                    try {
                        canvas.zoomTo(75)
                        canvas.reveal(written)
                        assertTrue(canvas.visibleBuffers().isEmpty())
                        canvas.thumbnails = false
                        canvas.actualSize()
                        canvas.reveal(written)
                        assertTrue(canvas.visibleBuffers().isEmpty())
                        canvas.thumbnails = true
                        assertEquals(listOf(preview), canvas.visibleBuffers())
                        withTimeout(10.seconds) {
                            while ("[0].scale = 0.25" !in canvas.accessibleContext.accessibleName) {
                                delay(30.milliseconds)
                            }
                        }
                        canvas.zoomTo(150)
                        canvas.reveal(written)
                        assertTrue(canvas.visibleBuffers().isEmpty())
                        assertTrue("[0].weight = 0.5" in canvas.accessibleContext.accessibleName)
                    } finally {
                        work.cancelAndJoin()
                        canvasHost.removeNotify()
                    }
                }
            }
            assertTrue(presentations.take(2).all { it.preview == null && it.layout.isEmpty() })
            assertEquals(java.awt.Color.RED, presentations[1].values.single().color)
            assertEquals(1, cards.map { it.box.width }.distinct().size)
            assertTrue(cards[1].box.y - cards[0].box.bottom in 24..40)
            for (route in scene.layout.routes.filter { it.edge in constants }) {
                assertTrue(kotlin.math.abs(route.points.first().y - route.points.last().y) <= 10)
            }
            val sockets = scene.layout.routes.filter { it.edge.from == written }.map { it.points.first().y }.sorted()
            assertTrue(sockets.zipWithNext().all { (first, second) -> second - first >= 14 })
            val outputRoute = scene.layout.routes.single { it.edge.to == written }
            assertEquals(outputRoute.points.first().y, outputRoute.points.last().y)
            assertEquals(listOf(0, 4), push.fields.map { it.offset })
            assertEquals(listOf("0.25", "0.5"), push.fields.map { it.value })
            assertEquals(setOf("settings", "material"), scene.cards.getValue(dispatch.id).inputs.map { it.name }.toSet())
            assertEquals(listOf("setBound", "accessed", "accessed"), dispatch.event.descriptors.map { it.status })
            fun projectScene(view: GraphView): GraphScene {
                val visual = diagram.project(view)
                return GraphScene(diagram, layout(visual), fragment, visual)
            }
            val grouped = projectScene(GraphView())
            val group = (grouped.visual.nodes.getValue(dispatch.id) as FrameNode.Pass).groups.values.single()
            assertEquals(2, group.space)
            assertEquals(2, group.accessed)
            assertEquals(listOf(inline), group.bySlot[3])
            assertEquals(diagram.nodes.keys - inline.from, grouped.cards.keys)
            assertEquals(diagram.edges.toSet() - inline, grouped.paths.map { it.edge }.toSet())
            assertFalse(grouped.cards.getValue(dispatch.id).lines.any { "color =" in it })
            val expanded = projectScene(GraphView(expanded = setOf(group.id)))
            val setCard = expanded.cards.getValue(dispatch.id)
            assertTrue(setCard.lines.any { "[2] tiles" in it })
            assertTrue(setCard.lines.any { "[3] material" in it })
            assertTrue("Material" in setCard.lines)
            assertTrue("color = 1.0, 0.0, 0.0, 1.0" in setCard.lines)
            assertFalse(inline.from in expanded.cards)
            assertEquals("settings", setCard.inputs.single().name)
            assertTrue(setCard.lines.any { "RWStructuredBuffer<Tile>" in it })
            assertTrue(setCard.box.height > grouped.cards.getValue(dispatch.id).box.height)
            val port = expanded.layout.routes.single { it.edge.from == dispatch.id }.points.first()
            val hit = checkNotNull(setCard.groupAt(port.y.toDouble()))
            assertEquals(2, hit.slotAt((port.y - setCard.box.y).toDouble()))
            val uniformRow = hit.inline.indexOfFirst { it.slot == 3 }
            val nextRow = hit.rowTop(uniformRow + 1).toDouble()
            assertEquals(3, hit.slotAt(nextRow - 0.5))
            assertEquals(1, hit.slotAt(nextRow))
            assertEquals(1, hit.slotAt(hit.bottom - 1.0))
            val flow = projectScene(GraphView(GraphMode.FLOW))
            assertTrue((flow.visual.nodes.getValue(dispatch.id) as FrameNode.Pass).groups.isEmpty())
            assertFalse(pushEdge.from in flow.cards)
            assertFalse(inline.from in flow.cards)
            val full = projectScene(GraphView(GraphMode.FULL))
            assertTrue(full.visual.nodes.values.filterIsInstance<FrameNode.Pass>().any { pass ->
                pass.groups.values.any { it.accessed == 0 }
            })
            assertEquals(diagram.edges.toSet() - inline, full.paths.map { it.edge }.toSet())
            runInEdtAndWait {
                val inspector = GraphInspector(project, path, fragment, expanded)
                inspector.select(rectangle.id, null)
                renderSidebar(inspector, "clear-inspector", 260, 640)
                val history = GraphCanvas(scene, {}, { id, edge -> inspector.select(id, edge) }, {})
                history.setSize(com.intellij.ui.scale.JBUIScale.scale(scene.layout.width),
                    com.intellij.ui.scale.JBUIScale.scale(scene.layout.height))
                for ((id, card) in scene.inspections.cards) {
                    images[card.request]?.let { history.showPreview(id, it) }
                }
                history.showBuffer(preview.link, sample)
                renderRegion(history, scene, cards.map { it.node.id } + dispatch.id, "bindings")
                history.select(rectangle.id)
                val clearNodes = clears.flatMap { pass -> diagram.outgoing.getValue(pass.id).map { it.to } + pass.id }
                renderRegion(history, scene, clearNodes, "clear-history")
                val prior = diagram.preserved.first().from as NodeId.Version
                val priorCard = scene.cards.getValue(prior)
                val following = diagram.next.getValue(prior)
                assertEquals(following, priorCard.historyAt(priorCard.box.right - 18.0, priorCard.box.bottom - 12.0))
                history.select(prior)
                for ((key, id) in listOf("alt RIGHT" to following, "alt LEFT" to prior)) {
                    val action = checkNotNull(history.getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke(key)))
                    action.actionPerformed(java.awt.event.ActionEvent(history, 0, ""))
                    assertEquals(id.event, inspector.image.request?.event)
                }
                var inspected = 0
                var zoom = 100
                val canvas = GraphCanvas(expanded, { zoom = it }, { _, _ -> inspected++ }, {})
                var inspectedSlot: Int? = null
                canvas.inspectGroup = { _, slot -> inspectedSlot = slot }
                canvas.select(written)
                var toggled = false
                canvas.toggleGroup = { toggled = it == group.id }
                val scale = com.intellij.ui.scale.JBUIScale.scale(1f)
                fun press(localY: Int) {
                    val factor = scale * zoom / 100
                    canvas.dispatchEvent(java.awt.event.MouseEvent(
                        canvas, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0,
                        ((setCard.box.x + 32) * factor).toInt(), ((setCard.box.y + localY) * factor).toInt(),
                        1, false, java.awt.event.MouseEvent.BUTTON1,
                    ))
                }
                canvas.zoomTo(50)
                assertEquals(50, zoom)
                press(hit.top + 16)
                assertFalse(toggled)
                assertEquals(2, inspected)
                canvas.actualSize()
                assertEquals(100, zoom)
                press(hit.rowTop(uniformRow) + 12)
                assertEquals(3, inspectedSlot)
                press(hit.top + 16)
                assertTrue(toggled)
                canvas.relayout(grouped)
                assertEquals(2, inspected)
                inspector.select(inline.from, null)
                inspector.selectGroup(group, 2)
                val descriptors = com.intellij.util.ui.UIUtil.findComponentsOfType(
                    inspector, DescriptorPanel::class.java,
                ).single()
                assertTrue(checkNotNull(descriptors.tree.selectionPath).toString().contains("tiles"))
                renderSidebar(inspector, "descriptor-tree")
                val search = com.intellij.util.ui.UIUtil.findComponentsOfType(
                    descriptors, com.intellij.ui.SearchTextField::class.java,
                ).single()
                search.text = "material"
                assertEquals(2, descriptors.tree.rowCount)
                search.text = ""
                val accessed = com.intellij.util.ui.UIUtil.findComponentsOfType(
                    descriptors, com.intellij.ui.components.JBCheckBox::class.java,
                ).single()
                accessed.doClick(0)
                assertEquals(3, descriptors.tree.rowCount)
                descriptors.tree.apply {
                    setSelectionRow(0)
                    val enter = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0)
                    val toggle = checkNotNull(getActionForKeyStroke(enter))
                    val event = java.awt.event.ActionEvent(this, java.awt.event.ActionEvent.ACTION_PERFORMED, "")
                    toggle.actionPerformed(event)
                    assertEquals(1, rowCount)
                    toggle.actionPerformed(event)
                    assertEquals(3, rowCount)
                }
                inspector.select(pushEdge.from, null)
                inspector.setSize(260, 640)
                inspector.doLayout()
                val views = inspector.views
                assertEquals(InspectorView.FIELDS, views.selector.selectedItem)
                assertEquals(2, views.selector.itemCount)
                assertEquals(InspectorView.CONNECTIONS, views.selector.getItemAt(1))
                assertTrue(com.intellij.util.ui.UIUtil.findComponentsOfType(views, javax.swing.JTable::class.java).isEmpty())
                views.doLayout()
                assertTrue(views.width in 1..260)
                renderSidebar(inspector, "push-constants")
                var opened = 0
                val activated = mutableListOf<NodeId>()
                val controls = GraphCanvas(scene, {}, { _, _ -> }, activated::add)
                controls.showInspector = { opened++ }
                controls.showBuffer(preview.link, sample)
                controls.openSource = { error("Resource activation must stay in the inspector") }
                for (card in cards) {
                    fun click(count: Int) = java.awt.event.MouseEvent(controls, java.awt.event.MouseEvent.MOUSE_PRESSED,
                        0, 0, ((card.box.x + 42) * scale).toInt(), ((card.box.y + 12) * scale).toInt(),
                        count, false, java.awt.event.MouseEvent.BUTTON1)
                    controls.dispatchEvent(click(1))
                    controls.dispatchEvent(click(2))
                    assertEquals(card.node.id, activated.last())
                    val enter = checkNotNull(controls.getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke("ENTER")))
                    enter.actionPerformed(java.awt.event.ActionEvent(controls, 0, ""))
                    assertEquals(card.node.id, activated.last())
                    assertTrue(controls.getToolTipText(click(1)).orEmpty().contains(" = "))
                }
                assertEquals(9, opened)
                var declaration: String? = null
                controls.openSource = { declaration = it.label }
                checkNotNull(controls.getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke("F4")))
                    .actionPerformed(java.awt.event.ActionEvent(controls, 0, ""))
                assertEquals("tiles", declaration)
                val fill = scene.cards.getValue(dispatch.id)
                assertEquals("RWStructuredBuffer<Tile>", fill.outputs.single().type)
                assertEquals("ConstantBuffer<FillSettings>", fill.inputs.single { it.name == "settings" }.type)
                val stageY = fill.box.y + dispatch.stageCenter(0)
                assertEquals(null, fill.stageAt(stageY - 12.0))
                controls.dispatchEvent(java.awt.event.MouseEvent(
                    controls, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0,
                    ((fill.box.x + 50) * scale).toInt(), (stageY * scale).toInt(),
                    1, false, java.awt.event.MouseEvent.BUTTON1,
                ))
                assertEquals("main", declaration)
                val stage = stageName(dispatch.shaders.single().stage)
                val accessibleName = controls.accessibleContext.accessibleName
                assertTrue(accessibleName.contains(stage) && accessibleName.contains("fill.comp"), accessibleName)
            }
            assertTrue(bufferAccess.partial)
            assertEquals(3, storage.size)
            assertTrue(storage.all { it.version.event == dispatch.event.id })
            assertEquals("StructuredBuffer<Tile>", fragment.bufferSources.getValue(storage.first().consumer.access).type)
            val diff = records.compare(checkNotNull(page.priorBytes), page.bytes, 0)
            assertEquals(decoded.first(), diff.first().map { it.substringAfter(" → ") })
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
            val output = overwritten[1]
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
            val graphics = inspect(ReplayQuery(QueryKind.PIPELINE, event = output.event))
            assertTrue(graphics.properties.any { it.label == "Viewport[0] · width" && it.group == PipelineGroup.RASTER })
            assertTrue(graphics.properties.any { it.group == PipelineGroup.DEPTH })
            assertTrue(graphics.properties.any { it.group == PipelineGroup.BLEND })
            val inspectorScope = CoroutineScope(Dispatchers.EDT)
            lateinit var active: GraphInspector
            lateinit var overviewCanvas: GraphCanvas
            lateinit var framePanel: FramePanel
            fun awaitPanel(
                name: String,
                panel: javax.swing.JComponent = active,
                height: Int = 480,
                ready: () -> Boolean,
            ) = runBlocking {
                withTimeout(10.seconds) {
                    var displayed = false
                    while (!displayed) {
                        delay(30.milliseconds)
                        runInEdtAndWait {
                            displayed = ready()
                            if (displayed) {
                                renderSidebar(panel, name, height = height)
                                if (panel === active) renderSidebar(panel, "$name-narrow", 260, 640)
                            }
                        }
                    }
                }
            }
            fun panels() = com.intellij.util.ui.UIUtil.findComponentsOfType(active, PassPanel::class.java)
            try {
                runInEdtAndWait {
                    active = GraphInspector(project, path, fragment, scene)
                    active.review = ShaderReviewModel(fragment)
                    overviewCanvas = GraphCanvas(scene, {}, { _, _ -> }, {})
                    framePanel = active.attach(
                        InspectionSession(inspectorScope, project.service<TexturePreviews>(), path, fragment.digest), overviewCanvas,
                    )
                    framePanel.setSize(320, 480)
                    framePanel.addNotify()
                    active.setSize(320, 480)
                    active.addNotify()
                    active.select(dispatch.id, null)
                    active.select(NodeId.Operation(output.event), null)
                    renderSidebar(active, "draw-loading")
                }
                awaitPanel("frame-overview", framePanel) {
                    com.intellij.util.ui.UIUtil.findComponentsOfType(framePanel, javax.swing.JTextArea::class.java).size >= 5
                }
                fun frameTree() = com.intellij.util.ui.UIUtil.findComponentsOfType(framePanel, InspectorTree::class.java)
                    .singleOrNull()
                runInEdtAndWait { framePanel.selector.selectedIndex = 1 }
                awaitPanel("frame-events", framePanel) {
                    frameTree()?.apply {
                        assertEquals(graph.capture.analysis.events.size, rowCount)
                        expandRow(graph.capture.analysis.events.indexOfFirst { it.id == dispatch.event.id })
                    } != null
                }
                runInEdtAndWait { framePanel.selector.selectedIndex = 2 }
                awaitPanel("frame-resources", framePanel) {
                    frameTree()?.apply {
                        expandRow(0)
                        expandRow(1)
                    } != null
                }
                runInEdtAndWait { framePanel.selector.selectedIndex = 3 }
                awaitPanel("frame-timeline", framePanel) { framePanel.table.columnCount == 6 }
                var matchingEvents: Set<Long>? = null
                val review = ShaderReviewModel(fragment)
                runInEdtAndWait {
                    framePanel.table.apply {
                        rowSorter.toggleSortOrder(4)
                        val sizes = (0 until rowCount).map { getValueAt(it, 4).toString().toLong() }
                        assertEquals(sizes.sorted(), sizes)
                    }
                    framePanel.selector.selectedIndex = 4
                    framePanel.reviewMatches = { notes ->
                        review.updateMatches(notes)
                        matchingEvents = notes.filter { it.related is NodeId.Version }.map { it.event }.toSet()
                    }
                    renderSidebar(framePanel, "frame-analysis")
                    com.intellij.util.ui.UIUtil.findComponentsOfType(framePanel,
                        com.intellij.ui.components.ActionLink::class.java).single {
                        it.text == message("graph.scan")
                    }.doClick(0)
                }
                awaitPanel("frame-matches", framePanel) { matchingEvents != null }
                runInEdtAndWait {
                    assertTrue(checkNotNull(matchingEvents).containsAll(listOf(output.event, overwritten[2].event)))
                    assertTrue(review.notes.any { it.pixel == (32 to 48) && it.event == rectangle.id.event })
                    assertTrue(review.notes.any { it.rewrite && it.target is NodeId.Version && it.related is NodeId.Version })
                    val visits = mutableListOf<NodeId>()
                    val surface = GraphCanvas(scene, {}, { id, _ -> id?.let(visits::add) }, {})
                    surface.review = review
                    surface.setSize(1820, 1100)
                    surface.showBuffer(preview.link, sample)
                    for ((id, card) in scene.inspections.cards) {
                        images[card.request]?.let { surface.showPreview(id, it) }
                    }
                    val f2 = javax.swing.KeyStroke.getKeyStroke("F2")
                    val next = checkNotNull(surface.getActionForKeyStroke(f2))
                    for (note in review.notes) {
                        next.actionPerformed(java.awt.event.ActionEvent(surface, 0, ""))
                        assertEquals(note.target, visits.last())
                        assertTrue(surface.accessibleContext.accessibleName.contains(note.description))
                        if (note.pixel == (32 to 48)) {
                            renderSidebar(surface, "invalid-pixel", surface.width, surface.height)
                        }
                        if (!note.rewrite && note.event == overwritten[2].event && note.related is NodeId.Version) {
                            val other = scene.layout.boxes.getValue(note.related)
                            val here = scene.layout.boxes.getValue(note.target)
                            val x = surface.width / 2
                            val y = surface.height / 2
                            surface.dispatchEvent(java.awt.event.MouseEvent(surface, java.awt.event.MouseEvent.MOUSE_PRESSED,
                                0, 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON2))
                            surface.dispatchEvent(java.awt.event.MouseEvent(surface, java.awt.event.MouseEvent.MOUSE_DRAGGED,
                                0, 0, x + 250 + (here.x - other.x) / 2, y + (here.centerY - other.centerY) / 2, 1, false))
                            surface.dispatchEvent(java.awt.event.MouseEvent(surface, java.awt.event.MouseEvent.MOUSE_RELEASED,
                                0, 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON2))
                            renderSidebar(surface, "matched-outputs", surface.width, surface.height)
                        }
                    }
                    surface.moveIssue(-1)
                    assertEquals(review.notes[review.notes.lastIndex - 1].target, visits.last())
                    val match = review.notes.first { !it.rewrite && it.related is NodeId.Version }
                    surface.showIssue(match)
                    val box = scene.layout.boxes.getValue(match.target)
                    val scale = com.intellij.ui.scale.JBUIScale.scale(1f)
                    val x = surface.width / 2 + ((box.width / 2 - 9) * scale).toInt()
                    val y = surface.height / 2 - (box.height / 2 * scale).toInt()
                    val badge = java.awt.event.MouseEvent(surface, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0,
                        x, y, 1, false, java.awt.event.MouseEvent.BUTTON1)
                    assertEquals(match.description, surface.getToolTipText(badge))
                    val count = visits.size
                    surface.dispatchEvent(badge)
                    assertEquals(count + 1, visits.size)
                    assertEquals(match.target, visits.last())
                    val refreshed = ShaderReviewModel(fragment)
                    val evidence = mutableListOf<String?>()
                    surface.focusNote = { evidence.add(it?.description) }
                    refreshed.updateMatches(listOf(match.copy()))
                    surface.review = refreshed
                    assertEquals(match.description, evidence.last())
                    surface.relayout(scene)
                    assertTrue(surface.accessibleContext.accessibleName.contains(match.description))
                    refreshed.updateMatches(emptyList())
                    surface.refreshFindings()
                    assertEquals(null, evidence.last())
                    assertFalse(surface.accessibleContext.accessibleName.contains(match.description))
                    assertEquals(count + 1, visits.size)
                    val scan = com.intellij.util.ui.UIUtil.findComponentsOfType(framePanel,
                        com.intellij.ui.components.ActionLink::class.java).single {
                        it.text == message("graph.scan")
                    }
                    scan.doClick(0)
                    framePanel.removeNotify()
                    assertEquals("", framePanel.status.text)
                }
                awaitPanel("draw-inspector", height = 640) {
                    panels().single().let { panel ->
                        panel.status.text.isEmpty() &&
                            com.intellij.util.ui.UIUtil.findComponentsOfType(panel, Thumbnail::class.java)
                                .count { it.preview?.image != null } >= 2 &&
                            com.intellij.util.ui.UIUtil.findComponentsOfType(panel, com.intellij.ui.components.ActionLink::class.java)
                                .any { it.text == message("graph.stateDetails") }
                    }
                }
                runInEdtAndWait {
                    val manager = FileEditorManager.getInstance(project)
                    com.intellij.util.ui.UIUtil.findComponentsOfType(active, com.intellij.ui.components.ActionLink::class.java)
                        .single { it.text == message("graph.compareImages") }.doClick(0)
                    val comparison = manager.openFiles.filterIsInstance<TextureFile>().single()
                    assertTrue(comparison.compare && comparison.selection.comparable)
                    assertEquals(output.copy(large = true), comparison.request)
                    manager.closeFile(comparison)
                    active.select(dispatch.id, null)
                    assertEquals(InspectorView.OVERVIEW, active.views.selector.selectedItem)
                    val available = (0 until active.views.selector.itemCount).map(active.views.selector::getItemAt)
                    assertEquals(listOf(InspectorView.OVERVIEW, InspectorView.BINDINGS,
                        InspectorView.CONNECTIONS, InspectorView.HISTORY), available)
                    overviewCanvas.showBuffer(preview.link, sample)
                    assertTrue(overviewCanvas.sampleFor(diagram.outgoing.getValue(written).first()).isEmpty())
                }
                val dispatchLabel = message("graph.dispatchSummary", pipeline.groups.toString())
                awaitPanel("compute-inspector", height = 640) {
                    com.intellij.util.ui.UIUtil.findComponentsOfType(active, com.intellij.ui.components.ActionLink::class.java)
                        .any { it.text == dispatchLabel }
                }
                runInEdtAndWait {
                    assertInspectorTypography(active, scene.cards.getValue(dispatch.id).title)
                    overviewCanvas.setSize(scene.layout.width, scene.layout.height)
                    renderRegion(overviewCanvas, scene, cards.map { it.node.id } + dispatch.id, "dispatch")
                    val overview = panels().single()
                    val fields = com.intellij.util.ui.UIUtil.findComponentsOfType(overview, javax.swing.JTextArea::class.java)
                    val values = fields.map { it.accessibleContext.accessibleName }
                    val visible = fields.map { it.text }
                    assertTrue(visible.containsAll(listOf("scale", "weight", "[0].scale", "[0].weight", "0.25", "0.5")),
                        visible.toString())
                    assertTrue(listOf("scale = 0.25", "weight = 0.5", "[0].scale = 0.25", "[0].weight = 0.5")
                        .all { it in values }, values.toString())
                    val links = com.intellij.util.ui.UIUtil.findComponentsOfType(overview, com.intellij.ui.components.ActionLink::class.java)
                    assertTrue(links.any { it.text == "Blend #24" })
                    for (title in listOf(dispatchLabel, message("graph.stateDetails"))) {
                        val toggle = links.single { it.text == title }
                        toggle.doClick(0)
                        assertEquals(2, toggle.parent.componentCount)
                        toggle.doClick(0)
                        assertEquals(1, toggle.parent.componentCount)
                    }
                    active.views.selector.selectedItem = InspectorView.BINDINGS
                    assertFalse(overview.isShowing)
                    active.views.display(InspectorView.OVERVIEW)
                    assertTrue(panels().single() === overview)
                    active.select(written, null)
                    assertEquals(InspectorView.DATA, active.views.selector.selectedItem)
                }
                awaitPanel("buffer-fields") {
                    com.intellij.util.ui.UIUtil.findComponentsOfType(active, com.intellij.ui.components.ActionLink::class.java)
                        .any { it.text == "float4 tint;" }
                }
                runInEdtAndWait {
                    val records = com.intellij.util.ui.UIUtil.findComponentsOfType(
                        active, com.intellij.ui.components.JBCheckBox::class.java,
                    ).single { it.text == message("graph.records") }
                    assertFalse(records.font.isBold)
                    records.doClick(0)
                }
                awaitPanel("buffer-tree") {
                    com.intellij.util.ui.UIUtil.findComponentsOfType(active, InspectorTree::class.java)
                        .singleOrNull()?.rowCount?.let { it > 10 } == true
                }
                runInEdtAndWait {
                    val selected = scene.inspections.cards.entries.single { it.value.request == output }
                    active.review = review
                    active.select(selected.key, null)
                    active.image.display(images.getValue(output))
                    renderSidebar(active, "texture-inspector")
                    renderSidebar(active, "texture-inspector-narrow", 260, 640)
                    val canvas = active.image.picture.canvas
                    for (key in listOf(java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.KeyEvent.VK_ENTER)) {
                        val stroke = javax.swing.KeyStroke.getKeyStroke(key, 0)
                        canvas.getActionForKeyStroke(stroke).actionPerformed(java.awt.event.ActionEvent(canvas, 0, ""))
                    }
                }
                awaitPanel("texture-history") {
                    com.intellij.util.ui.UIUtil.findComponentsOfType(active, EventHistory::class.java)
                        .single().events.model.size > 0
                }
                runInEdtAndWait {
                    val selected = scene.inspections.cards.entries.single { it.value.request == output }
                    renderNarrowInspector {
                        GraphInspector(project, path, fragment, scene).apply {
                            select(selected.key, null)
                            image.display(images.getValue(output))
                        }
                    }
                    active.views.display(InspectorView.HISTORY)
                    val events = com.intellij.util.ui.UIUtil.findComponentsOfType(active, EventHistory::class.java).single()
                    assertTrue(events.events.model.size > 0)
                    renderSidebar(active, "resource-history")
                    val manager = FileEditorManager.getInstance(project)
                    repeat(2) { active.image.openEditor!!.invoke(selected.value, active.image.request!!) }
                    val file = manager.openFiles.filterIsInstance<TextureFile>().single()
                    assertEquals(output.copy(large = true), file.request)
                    val provider = FileEditorProviderManager.getInstance().getProviderList(project, file).single()
                    val editor = provider.createEditor(project, file)
                    try {
                        assertTrue(editor.isValid && !editor.isModified)
                    } finally {
                        Disposer.dispose(editor)
                        manager.closeFile(file)
                    }
                }
            } finally {
                runInEdtAndWait {
                    if (framePanel.isDisplayable) framePanel.removeNotify()
                    active.removeNotify()
                    inspectorScope.cancel()
                }
            }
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
            val memory = FrameMemory(graph.capture.analysis)
            assertEquals(1, memory.intervals.count { it.resource.id == output.resource })
            assertTrue(memory.knownBytes > 0)
            val counters = inspect(ReplayQuery(QueryKind.COUNTERS))
            counters.rows.firstOrNull { it.cells.last() == "Seconds" }?.let {
                val times = inspect(ReplayQuery(QueryKind.MEASURE, counter = it.event))
                assertTrue(times.rows.any { row -> row.event == output.event && row.cells[2] == "3" })
            }
            assertTrue(fragment.verifiedCount >= 2)
            assertEquals(originals, projectFiles())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun coalescesWritesAndTracksRenamesAndDeletion(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val events = Channel<Pair<Path, CaptureRevision?>>(Channel.UNLIMITED)
        val first = Files.writeString(temp.resolve("first.rdc"), "a")
        val watcher = launch { watchCaptures(setOf(temp), emptySet()) { path, rev -> events.send(path to rev) } }
        try {
            withTimeout(15.seconds) {
                assertEquals(first, events.receive().first)
                Files.writeString(temp.resolve("partial.rdc.tmp"), "ignored")
                val second = Files.move(first, temp.resolve("second.RDC"))
                repeat(100) { Files.writeString(second, "version $it") }
                val batch = List(2) { events.receive() }.toMap()
                assertTrue(first in batch && batch[first] == null)
                assertEquals(captureRevision(second), batch[second])
                Files.delete(second)
                assertEquals(second to null, events.receive())
            }
        } finally {
            watcher.cancelAndJoin()
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    fun importsTrustedCaptureAndInvalidatesUnsavedShader(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("CaptureDiscovery")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        val locations = service<CaptureLocations>()
        try {
            lateinit var source: PsiFile
            lateinit var target: PsiFile
            val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(project, true)
                val editors = project.service<GraphEditors>()
                editors.show()
                editors.show()
                val manager = FileEditorManager.getInstance(project)
                assertTrue(manager.openFiles.none { it is GraphFile })
                val contents = ContentFactory.getInstance().createContentManager(false, project)
                try {
                    editors.install(contents)
                    assertEquals(3, contents.contentCount)
                    assertTrue(contents.contents.first().component is CaptureBrowser)
                    assertTrue(contents.contents[1].component === editors.inspectorHost)
                    assertTrue(contents.contents[2].component === editors.frameHost)
                    assertTrue(contents.contents.none { it.isCloseable })
                } finally {
                    Disposer.dispose(contents)
                }
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fun load(name: String) = fixture.addFileToProject("remote/$name", Files.readString(directory.resolve(name)))
                source = load("resolve.frag.slang")
                target = load("tonemap.frag.slang")
            }
            val registry = project.service<CaptureRegistry>()
            val index = project.service<RuntimeIndex>()
            val root = temp.toRealPath()
            val capture = root.resolve("new.rdc")
            val path = capture.toString()
            locations.set(project, root, true)
            val saved = XmlSerializer.serialize(locations.state)
            val restored = CaptureLocations()
            restored.loadState(XmlSerializer.deserialize(saved, CaptureLocations.State::class.java))
            assertTrue(root in restored.trusted(project))
            Files.copy(Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE")), capture)
            runBlocking {
                withTimeout(30.seconds) {
                    while (path !in index.snapshot.fragments) delay(50.milliseconds)
                }
            }
            val service = project.service<CaptureGraph>()
            fun graph() = runBlocking { checkNotNull(service.resolve(path)) }
            val graph = index.snapshot.fragments.getValue(path).versions
            val connection = graph.connections.single()
            val diagram = frameGraph(graph)
            val writes = diagram.outgoing.getValue(NodeId.Operation(8))
            assertEquals(2, writes.size)
            val emission = writes.single { it.confidence == Confidence.VERIFIED }.to
            assertEquals(NodeId.Operation(14), diagram.outgoing.getValue(emission).single().to)
            assertFalse(NodeId.Operation(10) in diagram.nodes)
            assertEquals(Confidence.VERIFIED, connection.confidence)
            assertTrue(connection.current)
            assertEquals(8L, connection.version.writer?.event)
            assertEquals(14L, connection.consumer.event)
            assertEquals(2L, connection.consumer.access.space)
            assertEquals(1L, connection.consumer.access.slot)
            assertTrue(graph.versions(connection.version.resource).none { it.event == 10L })
            val query = GpuQuery(index.snapshot.fragments.getValue(path), true)
            assertTrue(query.edges(14, true).toString().contains("writer=8"))
            assertTrue(query.edges(8, false).toString().contains("reader=14"))
            assertTrue(query.downstream(8).toString().contains("event=14"))
            assertEquals(14L, query.info(connection.version.resource)["last"])
            assertTrue(query.pipelineAt(14).toString().contains("tonemap.frag.slang"))
            val fragment = index.snapshot.fragments.getValue(path)
            val scene = GraphScene(diagram, layout(diagram), fragment)
            val resolve = scene.cards.getValue(NodeId.Operation(8))
            assertTrue(resolve.lines.any { "SV_Position" in it && "SV_VertexID" in it })
            assertTrue(resolve.inputs.isEmpty())
            val tonemap = scene.cards.getValue(NodeId.Operation(14))
            assertEquals("gDirectTexture", tonemap.inputs.single().name)
            assertTrue(tonemap.lines.any { "SV_Position" in it })
            val thumbnail = scene.inspections.cards.getValue(emission as NodeId.Version).request
            val selectedImage = thumbnail.copy(large = true)
            val items = scene.inspections.cards.values.map { it.request } + selectedImage
            val previews = project.service<TexturePreviews>()
            val images = runBlocking { previews.load(path, fragment.digest, items) }
            assertEquals(4, images.size)
            assertTrue(images.values.all { it.image != null })
            assertEquals(212, images.getValue(thumbnail).image?.width)
            assertEquals(256, images.getValue(selectedImage).image?.width)
            val warm = runBlocking { previews.load(path, fragment.digest, items) }
            assertTrue(warm.getValue(thumbnail).image === images.getValue(thumbnail).image)
            lateinit var editorTab: GraphEditor
            runInEdtAndWait {
                editorTab = GraphEditor(project, GraphFile(path))
                editorTab.component.addNotify()
                editorTab.selectNotify()
            }
            try {
                runBlocking {
                    withTimeout(10.seconds) {
                        var loaded = false
                        while (!loaded) {
                            delay(50.milliseconds)
                            runInEdtAndWait {
                                val surface = editorTab.preferredFocusedComponent as? GraphCanvas ?: return@runInEdtAndWait
                                if (surface.width == 0) {
                                    surface.setSize(1500, 800)
                                    surface.fit()
                                }
                                loaded = surface.previews.size == 3
                                if (loaded) {
                                    val toolbar = editorTab.component.components.filterIsInstance<ActionToolbar>().single()
                                    val actions = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs
                                    val more = actions.last() as DefaultActionGroup
                                    assertTrue(more.isPopup)
                                    assertEquals(message("graph.moreActions"), more.templateText)
                                    val secondary = more.childActionsOrStubs.filterNot { it is Separator }.map { it.templateText }
                                    val expected = listOf(message("graph.events"), message("gpu.project"), message("graph.legend"))
                                    assertEquals(expected, secondary)
                                    assertTrue(actions.none { it.templateText in secondary })
                                    assertTrue(surface.previews.getValue(emission).image === images.getValue(thumbnail).image)
                                    surface.zoom(0.35)
                                    assertTrue(emission in surface.visibleTextures())
                                    surface.actualSize()
                                    surface.thumbnails = false
                                    assertTrue(surface.visibleTextures().isEmpty())
                                    val host = project.service<GraphEditors>().inspectorHost
                                    val panel = host.components.single() as javax.swing.JPanel
                                    val inspector = panel.components.single() as GraphInspector
                                    assertFalse(javax.swing.SwingUtilities.isDescendingFrom(inspector, editorTab.component))
                                    val read = diagram.outgoing.getValue(emission).single()
                                    surface.select(emission, read)
                                    assertTrue(com.intellij.util.ui.UIUtil.findComponentsOfType(
                                        editorTab.component, com.intellij.ui.EditorTextField::class.java,
                                    ).isEmpty())
                                    val line = checkNotNull(tonemap.inputs.single().code)
                                    assertEquals("Texture2D<float4> gDirectTexture;", line.text)
                                    assertEquals(fragment.declarations.getValue(read.access).fact.offset, line.jump?.offset)
                                    surface.select(null)
                                    surface.select(emission)
                                    assertEquals(selectedImage, inspector.image.request)
                                    inspector.setSize(260, 640)
                                    inspector.doLayout()
                                    val views = inspector.views
                                    views.doLayout()
                                    assertEquals(InspectorView.IMAGE, views.selector.selectedItem)
                                    assertEquals(message("graph.inspectorView"), views.selector.accessibleContext.accessibleName)
                                    assertTrue(views.width in 1..260)
                                    assertTrue(javax.swing.SwingUtilities.isDescendingFrom(inspector.image, views))
                                    val frame = project.service<GraphEditors>().frameHost
                                    assertEquals(1, frame.componentCount)
                                    editorTab.deselectNotify()
                                    assertEquals(0, host.componentCount)
                                    assertEquals(0, frame.componentCount)
                                    editorTab.selectNotify()
                                    assertTrue(host.components.single() === panel)
                                    assertEquals(selectedImage, inspector.image.request)
                                }
                            }
                        }
                    }
                }
            } finally {
                runInEdtAndWait {
                    editorTab.component.removeNotify()
                    Disposer.dispose(editorTab)
                    assertEquals(0, project.service<GraphEditors>().inspectorHost.componentCount)
                }
            }
            val producer = scene.cards.getValue(NodeId.Operation(8))
            val consumer = scene.cards.getValue(NodeId.Operation(14))
            assertEquals("Resolve", producer.title)
            assertEquals("directEmission", scene.cards.getValue(emission).title)
            assertEquals("gDirectTexture", consumer.inputs.single().name)
            assertEquals("float4 main(float4 position : SV_Position) : SV_Target", consumer.outputs.single().code?.text)
            assertEquals(setOf("sky", "directEmission"), producer.outputs.map { it.name }.toSet())
            assertEquals(2, producer.outputs.map { it.y }.distinct().size)
            val read = consumer.inputs.single()
            val connectionRoute = scene.layout.routes.single { it.edge == read.link }
            assertEquals(read.y, connectionRoute.points.last().y)
            val draw = scene.cards.getValue(NodeId.Operation(8)).lines
            assertTrue(draw.any { it.startsWith("Vertex") }, draw.toString())
            assertTrue(draw.any { it.startsWith("Fragment") && "resolve.frag" in it }, draw.toString())
            assertEquals("Ray Miss", stageName("Miss"))
            assertEquals("Ray Miss", stageName("RayMiss"))
            lateinit var inspector: GraphInspector
            runInEdtAndWait {
                inspector = GraphInspector(project, path, fragment, scene)
                inspector.select(emission, null)
                assertEquals(selectedImage, inspector.image.request)
                inspector.image.display(images.getValue(selectedImage))
                val history = inspector.rows(emission, null)
                assertTrue(history.any { "#10" in it.text && "Barrier" in it.text })
                val targets = history.mapNotNull { it.jump }.map { checkNotNull(inspector.descriptor(it)) }
                assertEquals(listOf(source.virtualFile, target.virtualFile), targets.map { it.file })
                assertEquals(source.text.indexOf("directEmission"), targets.first().offset)
                assertEquals(target.text.indexOf("gDirectTexture"), targets.last().offset)
                var zoom = 0
                var selected: NodeId? = null
                val canvas = GraphCanvas(scene, { zoom = it }, { id, edge ->
                    selected = id
                    inspector.select(id, edge)
                }, inspector::navigate)
                val port = consumer.inputs.single()
                assertEquals(port, consumer.portAt(consumer.box.x + 30.0, port.y.toDouble()))
                val sourceJumps = mutableListOf<Int>()
                canvas.openSource = { sourceJumps.add(it.offset) }
                canvas.select(consumer.node.id)
                for (key in listOf("alt DOWN", "ENTER")) {
                    val action = checkNotNull(canvas.getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke(key)))
                    action.actionPerformed(java.awt.event.ActionEvent(canvas, 0, ""))
                }
                assertEquals(listOf(target.text.indexOf("gDirectTexture")), sourceJumps)
                inspector.image.display(images.getValue(selectedImage))
                renderSidebar(inspector, "connection-narrow", 260, 640)
                assertConnectionSelection(inspector)
                inspector.select(emission, null)
                inspector.views.display(InspectorView.CONNECTIONS)
                assertFalse(javax.swing.SwingUtilities.isDescendingFrom(inspector.image, inspector.views))
                val toggle = com.intellij.util.ui.UIUtil.findComponentsOfType(
                    inspector, com.intellij.ui.components.ActionLink::class.java,
                ).single { it.text.contains("Resource details") }
                val section = toggle.parent
                assertEquals(1, section.componentCount)
                toggle.doClick(0)
                assertEquals(2, section.componentCount)
                renderSidebar(inspector, "resource-details")
                toggle.doClick(0)
                assertEquals(1, section.componentCount)
                canvas.setSize(800, 500)
                for ((id, item) in scene.inspections.cards) canvas.showPreview(id, images.getValue(item.request))
                canvas.select(null)
                canvas.setSize(scene.layout.width, scene.layout.height)
                canvas.fit()
                renderSidebar(canvas, "shader-declarations", scene.layout.width, scene.layout.height)
                canvas.setSize(800, 500)
                canvas.fit()
                assertTrue(zoom in 1..99)
                val box = scene.layout.boxes.getValue(emission)
                val scale = minOf(800.0 / scene.layout.width, 500.0 / scene.layout.height)
                val end = connectionRoute.points.last()
                val hover = java.awt.event.MouseEvent(
                    canvas, java.awt.event.MouseEvent.MOUSE_MOVED, 0, 0,
                    ((end.x - 12) * scale).toInt(), (250 + (end.y - scene.layout.height / 2) * scale).toInt(), 0, false,
                )
                val tooltip = checkNotNull(canvas.getToolTipText(hover))
                assertTrue("gDirectTexture" in tooltip && "directEmission" in tooltip, tooltip)
                val x = ((box.x + box.width / 2) * scale).toInt()
                val y = (250 + (box.centerY - scene.layout.height / 2) * scale).toInt()
                val mouse = java.awt.event.MouseEvent(
                    canvas, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1,
                )
                fun scroll(amount: Int, rotation: Double, modifiers: Int = 0) {
                    canvas.dispatchEvent(MouseWheelEvent(
                        canvas, MouseWheelEvent.MOUSE_WHEEL, 0, modifiers, x, y, x, y, 0, false,
                        MouseWheelEvent.WHEEL_UNIT_SCROLL, amount, rotation.toInt(), rotation,
                    ))
                }
                val initial = zoom
                scroll(1, 0.5)
                scroll(1, -0.5, MouseWheelEvent.SHIFT_DOWN_MASK)
                assertEquals(initial, zoom)
                scroll(3, -1.0)
                assertTrue(zoom > initial)
                canvas.fit()
                val viewport = GraphViewport(canvas)
                viewport.magnificationStarted(mouse.point)
                viewport.magnify(0.25)
                viewport.magnify(0.5)
                viewport.magnificationFinished(0.5)
                assertEquals(initial * 1.5, zoom.toDouble(), 1.0)
                canvas.dispatchEvent(mouse)
                assertEquals(emission, selected)
                val image = java.awt.image.BufferedImage(800, 500, java.awt.image.BufferedImage.TYPE_INT_RGB)
                val graphics = image.createGraphics()
                try {
                    canvas.paint(graphics)
                    assertNotEquals(image.getRGB(0, 0), image.getRGB(x, y))
                } finally {
                    graphics.dispose()
                }
                fun background(type: Int, x: Int) {
                    canvas.dispatchEvent(java.awt.event.MouseEvent(
                        canvas, type, 0, 0, x, 5, 1, false, java.awt.event.MouseEvent.BUTTON1,
                    ))
                }
                background(java.awt.event.MouseEvent.MOUSE_PRESSED, 5)
                background(java.awt.event.MouseEvent.MOUSE_DRAGGED, 25)
                background(java.awt.event.MouseEvent.MOUSE_RELEASED, 25)
                assertEquals(emission, selected)
                background(java.awt.event.MouseEvent.MOUSE_PRESSED, 25)
                background(java.awt.event.MouseEvent.MOUSE_RELEASED, 25)
                assertEquals(null, selected)
                val settings = GpuConfigurable(project)
                try {
                    settings.createComponent()
                    assertFalse(settings.isModified)
                } finally {
                    settings.disposeUIResources()
                }
            }
            runReadActionBlocking {
                val input = target.findElementAt(target.text.indexOf("gDirectTexture"))!!
                val output = source.findElementAt(source.text.indexOf("directEmission"))!!
                val handler = SymbolDeclarationHandler()
                assertEquals(output, handler.getGotoDeclarationTargets(input, input.textOffset, null)?.singleOrNull())
                assertEquals(listOf(input), verifiedTargets(output, producer = false))
                assertTrue(input.textOffset in observedUses(target))
                val docs = resourceDocumentation(target, input.textOffset)
                assertTrue("R8G8B8A8_UNORM" in docs && "8 → 14" in docs, docs)
                val markers = mutableListOf<LineMarkerInfo<*>>()
                ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
                assertTrue(markers.single().lineMarkerTooltip!!.contains("new.rdc"))
                if (System.getenv("SLANG_GPU_BENCH") == "1") {
                    val links = project.service<ResourceLinks>()
                    val offset = input.textOffset
                    val key = target.virtualFile.path
                    fun measure(label: String, expected: Int = 1, query: () -> Int) {
                        var hits = 0
                        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                        val bytes = threads.currentThreadAllocatedBytes
                        val times = LongArray(101) {
                            measureNanoTime { repeat(1000) { hits += query() } } / 1000
                        }.sorted()
                        val allocated = (threads.currentThreadAllocatedBytes - bytes) / 101000
                        assertEquals(101000 * expected, hits)
                        println("GPU runtime $label median=${times[50]} p95=${times[95]} p99=${times[99]} ns bytes=$allocated")
                    }
                    val snapshot = index.snapshot
                    measure("reference") { snapshot.files.getValue(key).links.size }
                    measure("lookup") { index.snapshot.files[key]?.links?.get(offset)?.size ?: 0 }
                    measure("IDE") { links.targets(target)[offset]?.size ?: 0 }
                    measure("reverse") { snapshot.dependencies.getValue(key).size }
                    measure("invalidate", 2) { snapshot.affected(snapshot.dependencies.getValue(key)).size }
                }
            }
            val other = Files.copy(capture, root.resolve("another.rdc")).toString()
            runBlocking {
                withTimeout(15.seconds) {
                    while (other !in index.snapshot.fragments) delay(50.milliseconds)
                }
            }
            assertTrue(graph === index.snapshot.fragments.getValue(path).versions)
            lateinit var browser: CaptureBrowser
            runInEdtAndWait { browser = CaptureBrowser(project) }
            try {
                runBlocking {
                    withTimeout(5.seconds) {
                        var ready = false
                        while (!ready) {
                            delay(20.milliseconds)
                            runInEdtAndWait {
                                val model = browser.list.model
                                val rows = List(model.size) { model.getElementAt(it) }
                                ready = rows.any { it.path == path && it.ready } && rows.any { it.path == other && it.ready }
                            }
                        }
                    }
                }
                runInEdtAndWait {
                    val list = browser.list
                    list.selectedIndex = (0 until list.model.size).first { list.model.getElementAt(it).path == path }
                    list.addNotify()
                    try {
                        renderSidebar(list, "captures")
                    } finally {
                        list.removeNotify()
                    }
                    assertTrue(list.getCellBounds(0, 0).height > list.getFontMetrics(list.font).height)
                    val enter = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0)
                    val activate = checkNotNull(list.getActionForKeyStroke(enter))
                    val event = java.awt.event.ActionEvent(list, 0, "")
                    repeat(2) { activate.actionPerformed(event) }
                    val files = FileEditorManager.getInstance(project).openFiles.filterIsInstance<GraphFile>()
                    assertEquals(list.selectedValue.path, files.single().capture)
                }
            } finally {
                browser.job.cancel()
            }
            fun assertPreviewBlocked() = runBlocking {
                val failure = runCatching { previews.load(other, fragment.digest, items) }.exceptionOrNull()
                assertEquals(Failure.CHANGED, (failure as? RenderDocException)?.reason)
            }
            runInEdtAndWait {
                val editors = project.service<GraphEditors>()
                val manager = FileEditorManager.getInstance(project)
                editors.open(path)
                editors.open(path)
                editors.open(other)
                val tabs = manager.openFiles.filterIsInstance<GraphFile>()
                assertEquals(2, tabs.size)
                assertEquals(setOf(path, other), tabs.map { it.capture }.toSet())
                for (tab in tabs) {
                    val provider = FileEditorProviderManager.getInstance().getProviderList(project, tab).single()
                    assertEquals("slang.renderGraph", provider.editorTypeId)
                    assertFalse(provider.accept(project, LightVirtualFile("ordinary.rdc")))
                    assertFalse(provider.accept(project, source.virtualFile))
                    val editor = provider.createEditor(project, tab)
                    try {
                        assertTrue(editor is GraphEditor && editor.isValid && !editor.isModified)
                    } finally {
                        Disposer.dispose(editor)
                    }
                    manager.closeFile(tab)
                }
            }
            runReadActionBlocking {
                val output = source.findElementAt(source.text.indexOf("directEmission"))!!
                val docs = resourceDocumentation(source, output.textOffset)
                assertTrue("new.rdc" in docs && "another.rdc" in docs, docs)
                assertEquals(1, verifiedTargets(output, producer = false).size)
            }
            registry.enable(other, false)
            assertPreviewBlocked()
            runBlocking {
                withTimeout(10.seconds) {
                    while (path !in index.snapshot.fragments) delay(50.milliseconds)
                }
            }
            assertEquals(setOf(path), index.snapshot.fragments.keys)
            assertTrue(other in registry.state.captures)
            registry.enable(other, true)
            runBlocking {
                withTimeout(10.seconds) {
                    while (other !in index.snapshot.fragments) delay(50.milliseconds)
                }
            }
            // Even a fully cached batch must be reauthorized against the current file revision.
            locations.set(project, root, false)
            Files.writeString(Path.of(other), "replaced")
            assertPreviewBlocked()
            registry.remove(other)
            runBlocking {
                withTimeout(10.seconds) {
                    while (path !in index.snapshot.fragments) delay(50.milliseconds)
                }
            }
            runInEdtAndWait {
                val document = PsiDocumentManager.getInstance(project).getDocument(source)!!
                WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// changed\n") }
                assertTrue(index.file(target.virtualFile.path)?.links.isNullOrEmpty())
                val writer = inspector.rows(emission, null).firstNotNullOf { it.jump }
                assertEquals(null, inspector.descriptor(writer))
            }
            val stale = graph().connections.single()
            assertFalse(stale.current)
            assertNotEquals(Confidence.VERIFIED, stale.confidence)
            val updated = runBlocking { project.service<CaptureGraph>().build(setOf(path)).getValue(path) }
            val review = ShaderReviewModel(updated)
            val changed = review.sources.values.first { it.path == source.virtualFile.path }
            assertTrue(changed.changed)
            assertFalse(changed.verified)
            assertEquals(changed.captured, changed.text)
            assertTrue(checkNotNull(changed.current).startsWith("// changed"))
            assertTrue(review.notes.any { it.shader != null })
            val changedGraph = frameGraph(updated.versions)
            val changedScene = GraphScene(changedGraph, layout(changedGraph), updated)
            runInEdtAndWait {
                val comparison = changed.comparison(project)
                assertEquals(listOf(message("graph.capturedSource"), source.virtualFile.path), comparison.contentTitles)
                assertEquals(listOf(changed.captured, changed.current), comparison.contents.map {
                    (it as com.intellij.diff.contents.DocumentContent).document.text
                })
                val details = GraphInspector(project, path, updated, changedScene)
                details.review = review
                val surface = GraphCanvas(changedScene, {}, details::select, details::navigate)
                surface.review = review
                surface.focusNote = details::refreshEvidence
                val note = review.notes.first { it.shader != null }
                val card = changedScene.cards.getValue(note.target)
                val (_, stageY) = card.findingRows(note).single()
                val scale = com.intellij.ui.scale.JBUIScale.scale(1f)
                val event = java.awt.event.MouseEvent(surface, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0,
                    ((card.box.x + 110) * scale).toInt(), (stageY * scale).toInt(), 1, false, java.awt.event.MouseEvent.BUTTON1)
                assertEquals(note.description, surface.getToolTipText(event))
                surface.setSize(520, 360)
                surface.dispatchEvent(event)
                assertTrue(surface.accessibleContext.accessibleName.contains(note.description))
                assertEquals(InspectorView.CONNECTIONS, details.views.selector.selectedItem)
                assertTrue(com.intellij.util.ui.UIUtil.findComponentsOfType(details, javax.swing.JTextArea::class.java)
                    .any { it.text == message("graph.capturedValues") })
                assertTrue(com.intellij.util.ui.UIUtil.findComponentsOfType(details, com.intellij.ui.components.ActionLink::class.java)
                    .any { it.text == message("graph.compareShader") })
                renderSidebar(surface, "changed-shader", 520, 360)
                renderSidebar(details, "changed-shader-inspector", 260, 640)
            }
            for (note in review.notes.filter { it.shader != null }) {
                assertEquals(1, changedScene.cards.getValue(note.target).findingRows(note).size)
            }
            val fallback = changedScene.cards.getValue(NodeId.Operation(8)).outputs
            assertEquals("Resolve", changedScene.cards.getValue(NodeId.Operation(8)).title)
            assertEquals(setOf("sky", "directEmission"), fallback.map { it.name }.toSet())
            assertTrue(fallback.all { message("graph.reflected") in it.type })
            assertTrue(fallback.all { it.code?.jump == null })
            assertTrue(fallback.any { it.code?.text?.contains(message("graph.reflected")) == true })
            registry.remove(path)
            assertTrue(Files.exists(capture))
            assertTrue(registry.state.captures.isEmpty())
            Files.list(root).use { files ->
                assertEquals(setOf("new.rdc", "another.rdc"), files.map { it.fileName.toString() }.toList().toSet())
            }
        } finally {
            locations.set(project, temp.toRealPath(), false)
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
