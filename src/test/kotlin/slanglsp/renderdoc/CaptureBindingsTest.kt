package slanglsp.renderdoc

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.editor.rendergraph.DescriptorPanel
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphPreviews
import slanglsp.editor.rendergraph.ImagePanel
import slanglsp.editor.rendergraph.InspectorNode
import slanglsp.editor.rendergraph.InspectorView
import slanglsp.editor.rendergraph.ShaderReviewModel
import slanglsp.editor.rendergraph.operation
import slanglsp.editor.rendergraph.stageName
import slanglsp.editor.rendergraph.version
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.graph.FrameEdge
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureBindingsTest {
    @Test
    fun constantAndBufferCardsShowReflectedTypesAndSamples() = withExtendedCapture {
        val images = loadImages()
        assertEquals(3L, inline.access.slot)
        assertEquals("material", scene.cards.getValue(inline.from).title)
        val material = checkNotNull((diagram.nodes.getValue(inline.from) as FrameNode.Resource).push)
        assertEquals(16, material.size)
        assertEquals("1.0, 0.0, 0.0, 1.0", material.fields.single().value)
        assertTrue(graph.versions(inline.access.resource).isEmpty())
        val push = checkNotNull((diagram.nodes.getValue(pushEdge.from) as FrameNode.Resource).push)
        assertEquals("settings", scene.cards.getValue(pushEdge.from).title)
        val presentations = cards.map { checkNotNull(it.binding) }
        assertEquals(listOf("ConstantBuffer<FillSettings>", "ConstantBuffer<Material>", "RWStructuredBuffer<Tile>"),
            presentations.map { it.type.text })
        assertTrue(presentations.all { it.type.jump != null })
        assertEquals("float4", presentations.last().fieldTypes.getValue("tint").text)
        assertEquals("float", presentations.first().fieldTypes.getValue("scale").text)
        assertEquals("float4", presentations[1].fieldTypes.getValue("color").text)
        assertEquals(listOf("8 B", "16 B", "480 B"), presentations.map { it.size })
        assertEquals("10 records × 48 B", presentations.last().values.single().text)
        val sampleQuery = checkNotNull(preview.request)
        assertEquals(48, sampleQuery.count)
        assertEquals(dispatch.event.id, sampleQuery.event)
        assertFalse(sampleQuery.before)
        val sample = checkNotNull(inspect(sampleQuery).page).bytes
        renderGraphSamples(scene, images, preview.link, sample, ShaderReviewModel(fragment, diagram))
        assertEquals(listOf("[0].scale = 0.25", "[0].tint = 1, 0, 0, 1", "[0].weight = 0.5"),
            preview.sample(sample).map { it.text })
        assertEquals(java.awt.Color.RED, preview.sample(sample)[1].color)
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
    }

    @Test
    fun bufferSamplesFollowZoomAndThumbnailVisibility() = withExtendedCapture {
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
    }

    @Test
    fun inspectorRetainsBufferReadsAndGroupedInlineBindings() = withExtendedCapture {
        val grouped = scene.model.project(GraphView())
        val read = diagram.outgoing.getValue(written).first()
        val group = (grouped.visual.nodes.getValue(dispatch.id) as FrameNode.Pass).groups.values.single()
        runInEdtAndWait {
            val inspector = GraphInspector(project, path, grouped.model)
            var selected: FrameEdge? = null
            val canvas = GraphCanvas(grouped, {}, { id, edge ->
                assertEquals(id, edge?.version)
                selected = edge
            }, {})
            inspector.navigation.onReveal = canvas::reveal
            inspector.select(read.operation, null)
            inspector.views.display(InspectorView.CONNECTIONS)
            UIUtil.findComponentsOfType(inspector, ActionLink::class.java)
                .single { it.text == scene.labels.names.getValue(written) }.doClick(0)
            assertEquals(read, selected)
            val node = diagram.nodes.getValue(written) as FrameNode.Resource
            val view = checkNotNull(scene.labels.bindingCard(node, selected)?.preview)
            val request = checkNotNull(view.request)
            assertTrue(request.before)
            assertEquals(read.operation.event, request.event)
            assertEquals(read.access.region.offset, request.offset)
            assertEquals(read.access.region.size, view.length)
            val shader = fragment.frame.shaders.getValue(read.access.shader)
            assertSame(checkNotNull(shader.binding(read.access)), view.binding)

            assertFalse(canvas.containsCard(inline.version))
            inspector.selectGroup(group, 3)
            val tree = UIUtil.findComponentsOfType(inspector, DescriptorPanel::class.java).single().tree
            checkNotNull((tree.lastSelectedPathComponent as InspectorNode).activate).invoke()
            assertEquals(inline, selected)
        }
    }

    @Test
    fun descriptorGroupsPreserveRoutingAndNavigation() = withExtendedCapture {
        val images = loadImages()
        val sample = bufferSample()
        val grouped = scene.model.project(GraphView())
        assertTrue(grouped.labels === scene.labels)
        assertTrue(grouped.inspections === scene.inspections)
        val group = (grouped.visual.nodes.getValue(dispatch.id) as FrameNode.Pass).groups.values.single()
        assertEquals(2, group.space)
        assertEquals(2, group.accessed)
        assertEquals(listOf(inline), group.bySlot[3])
        assertEquals(diagram.nodes.keys - inline.from, grouped.cards.keys)
        assertEquals(diagram.edges.toSet() - inline, grouped.paths.map { it.edge }.toSet())
        assertFalse(grouped.cards.getValue(dispatch.id).lines.any { "color =" in it })
        val expanded = scene.model.project(GraphView(expanded = setOf(group.id)))
        val setCard = expanded.cards.getValue(dispatch.id)
        assertTrue(setCard.lines.any { "[2] tiles" in it })
        assertTrue(setCard.lines.any { "[3] material" in it })
        assertTrue("ConstantBuffer<Material>" in setCard.lines)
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
        val flow = scene.model.project(GraphView(GraphMode.FLOW))
        assertTrue((flow.visual.nodes.getValue(dispatch.id) as FrameNode.Pass).groups.isEmpty())
        assertFalse(pushEdge.from in flow.cards)
        assertFalse(inline.from in flow.cards)
        val full = scene.model.project(GraphView(GraphMode.FULL))
        assertTrue(full.visual.nodes.values.filterIsInstance<FrameNode.Pass>().any { pass ->
            pass.groups.values.any { it.accessed == 0 }
        })
        assertEquals(diagram.edges.toSet() - inline, full.paths.map { it.edge }.toSet())
        runInEdtAndWait {
            val inspector = GraphInspector(project, path, expanded.model)
            checkClearHistory(inspector, images, sample)
            var inspected = 0
            var zoom = 100
            val canvas = GraphCanvas(expanded, { zoom = it }, { _, _ -> inspected++ }, {})
            val descriptorCanvas = GraphCanvas(expanded, {}, { _, _ -> }, {})
            descriptorCanvas.setSize(expanded.layout.width, expanded.layout.height)
            descriptorCanvas.showBuffer(preview.link, sample)
            renderRegion(descriptorCanvas, listOf(dispatch.id, written), "descriptor-types")
            var inspectedSlot: Int? = null
            canvas.inspectGroup = { _, slot -> inspectedSlot = slot }
            canvas.select(written)
            var toggled = false
            canvas.toggleGroup = { toggled = it == group.id }
            val scale = com.intellij.ui.scale.JBUIScale.scale(1f)
            fun press(localY: Int) {
                val factor = scale * zoom / 100
                val bounds = canvas.graphLayout.boxes.getValue(dispatch.id)
                canvas.dispatchEvent(java.awt.event.MouseEvent(
                    canvas, java.awt.event.MouseEvent.MOUSE_PRESSED, 0, 0,
                    ((bounds.x + 32) * factor).toInt(), ((bounds.y + localY) * factor).toInt(),
                    1, false, java.awt.event.MouseEvent.BUTTON1,
                ))
            }
            canvas.zoomTo(50)
            assertEquals(50, zoom)
            press(canvas.graphLayout.boxes.getValue(dispatch.id).height / 2)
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
            val descriptors = UIUtil.findComponentsOfType(
                inspector, DescriptorPanel::class.java,
            ).single()
            assertTrue(checkNotNull(descriptors.tree.selectionPath).toString().contains("tiles"))
            renderSidebar(inspector, "descriptor-tree")
            val search = UIUtil.findComponentsOfType(
                descriptors, com.intellij.ui.SearchTextField::class.java,
            ).single()
            search.text = "material"
            assertEquals(2, descriptors.tree.rowCount)
            search.text = ""
            val accessed = UIUtil.findComponentsOfType(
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
            assertTrue(UIUtil.findComponentsOfType(views, javax.swing.JTable::class.java).isEmpty())
            views.doLayout()
            assertTrue(views.width in 1..260)
            renderSidebar(inspector, "push-constants")
            checkActivation(sample)
        }
    }

    private fun ExtendedCapture.checkClearHistory(
        inspector: GraphInspector,
        images: Map<ImageRequest, Preview>,
        sample: ByteArray,
    ) {
        inspector.select(rectangle.id, null)
        renderSidebar(inspector, "clear-inspector", 260, 640)
        val history = GraphCanvas(scene, {}, { id, edge -> inspector.select(id, edge) }, {})
        history.setSize(com.intellij.ui.scale.JBUIScale.scale(scene.layout.width),
            com.intellij.ui.scale.JBUIScale.scale(scene.layout.height))
        for ((id, card) in scene.inspections.cards) {
            images[card.request]?.let { history.showPreview(id, it) }
        }
        history.showBuffer(preview.link, sample)
        renderRegion(history, cards.map { it.node.id } + dispatch.id, "bindings")
        history.select(rectangle.id)
        val clearNodes = clears.flatMap { pass -> diagram.outgoing.getValue(pass.id).map { it.to } + pass.id }
        renderRegion(history, clearNodes, "clear-history")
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
    }

    private fun ExtendedCapture.checkActivation(sample: ByteArray) {
        val scale = com.intellij.ui.scale.JBUIScale.scale(1f)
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
}
