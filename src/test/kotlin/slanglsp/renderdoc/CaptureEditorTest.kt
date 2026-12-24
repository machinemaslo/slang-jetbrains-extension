package slanglsp.renderdoc

import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.content.ContentFactory
import java.awt.event.MouseWheelEvent
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.editor.rendergraph.CaptureBrowser
import slanglsp.editor.rendergraph.Detail
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphEditor
import slanglsp.editor.rendergraph.GraphEditors
import slanglsp.editor.rendergraph.GraphFile
import slanglsp.editor.rendergraph.GraphFindings
import slanglsp.editor.rendergraph.GraphHitTester
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphPointer
import slanglsp.editor.rendergraph.GraphViewport
import slanglsp.editor.rendergraph.InspectorView
import slanglsp.editor.rendergraph.stageName
import slanglsp.gpu.graph.NodeId
import slanglsp.settings.project.GpuConfigurable

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureEditorTest {
    @Test
    fun toolWindowRetainsEditorSelectionAndPreviewCache(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        runInEdtAndWait {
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
        }
        val resolve = scene.cards.getValue(NodeId.Operation(8))
        assertTrue(resolve.lines.any { "SV_Position" in it && "SV_VertexID" in it })
        assertTrue(resolve.inputs.isEmpty())
        val tonemap = scene.cards.getValue(NodeId.Operation(14))
        assertEquals("gDirectTexture", tonemap.inputs.single().name)
        assertTrue(tonemap.lines.any { "SV_Position" in it })
        val images = loadImages()
        assertEquals(4, images.size)
        assertTrue(images.values.all { it.image != null })
        assertEquals(212, images.getValue(thumbnail).image?.width)
        assertEquals(256, images.getValue(selectedImage).image?.width)
        val warm = loadImages()
        assertTrue(warm.getValue(thumbnail).image === images.getValue(thumbnail).image)
        lateinit var editorTab: GraphEditor
        runInEdtAndWait {
            editorTab = GraphEditor(project, GraphFile(path))
            editorTab.component.addNotify()
            editorTab.selectNotify()
        }
        try {
            awaitCaptureUi {
                val surface = editorTab.preferredFocusedComponent as? GraphCanvas ?: return@awaitCaptureUi false
                if (surface.width == 0) {
                    surface.setSize(1500, 800)
                    surface.fit()
                }
                surface.previews.size == 3
            }
            runInEdtAndWait {
                val surface = editorTab.preferredFocusedComponent as GraphCanvas
                checkToolbar(editorTab)
                assertTrue(surface.previews.getValue(emission).image === images.getValue(thumbnail).image)
                surface.zoom(0.35)
                assertTrue(emission in surface.visibleTextures())
                surface.actualSize()
                surface.thumbnails = false
                assertTrue(surface.visibleTextures().isEmpty())
                checkMountedInspector(editorTab, surface)
            }
        } finally {
            runInEdtAndWait {
                editorTab.component.removeNotify()
                Disposer.dispose(editorTab)
                assertEquals(0, project.service<GraphEditors>().inspectorHost.componentCount)
            }
        }
    }

    private fun checkToolbar(editorTab: GraphEditor) {
        val toolbar = editorTab.component.components.filterIsInstance<ActionToolbar>().single()
        val actions = (toolbar.actionGroup as DefaultActionGroup).childActionsOrStubs
        val more = actions.last() as DefaultActionGroup
        assertTrue(more.isPopup)
        assertEquals(message("graph.moreActions"), more.templateText)
        val secondary = more.childActionsOrStubs.filterNot { it is Separator }.map { it.templateText }
        val expected = listOf(message("graph.events"), message("gpu.project"), message("graph.legend"))
        assertEquals(expected, secondary)
        assertTrue(actions.none { it.templateText in secondary })
    }

    private fun DiscoveredCapture.checkMountedInspector(editorTab: GraphEditor, surface: GraphCanvas) {
        val tonemap = scene.cards.getValue(NodeId.Operation(14))
        val host = project.service<GraphEditors>().inspectorHost
        val panel = host.components.single() as javax.swing.JPanel
        val inspector = panel.components.single() as GraphInspector
        assertFalse(javax.swing.SwingUtilities.isDescendingFrom(inspector, editorTab.component))
        val read = diagram.outgoing.getValue(emission).single()
        surface.select(read.to)
        inspector.views.display(InspectorView.OVERVIEW)
        com.intellij.util.ui.UIUtil.findComponentsOfType(inspector, com.intellij.ui.components.ActionLink::class.java)
            .single { it.text.startsWith("gDirectTexture") }.doClick(0)
        assertEquals(scene.inspections.edges.getValue(read).request.copy(large = true), inspector.image.request)
        assertTrue(inspector.image.request?.before == true)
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

    @Test
    fun canvasRoutesSelectionAndNavigationAtEachZoom(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val images = loadImages()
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
        runInEdtAndWait {
            val inspector = GraphInspector(project, path, scene.model)
            inspector.select(emission, null)
            assertEquals(selectedImage, inspector.image.request)
            inspector.image.display(images.getValue(selectedImage))
            val history = inspector.rows(emission, null)
            assertTrue(history.any { "#10" in it.text && "Barrier" in it.text })
            val targets = history.mapNotNull { it.jump }.map { checkNotNull(inspector.navigation.descriptor(it)) }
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
            val hits = GraphHitTester(scene, GraphFindings(scene, null))
            val pointer = GraphPointer(consumer.box.x + 30.0, port.y.toDouble(), Detail.PORTS, 1.0, null)
            val hit = hits.hit(pointer)
            assertEquals(port, hit.port)
            assertTrue(hit === hits.hit(pointer.copy()))
            assertEquals(null, hits.hit(pointer.copy(detail = Detail.SUMMARY, zoom = 0.5)).port)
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
            assertFalse(inspector.views.isCreated(InspectorView.CONNECTIONS))
            inspector.views.display(InspectorView.CONNECTIONS)
            assertTrue(inspector.views.isCreated(InspectorView.CONNECTIONS))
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
            val layout = canvas.graphLayout
            val box = layout.boxes.getValue(emission)
            val scale = minOf(800.0 / layout.width, 500.0 / layout.height)
            val end = layout.routes.single { it.edge == read.link }.points.last()
            val hover = java.awt.event.MouseEvent(
                canvas, java.awt.event.MouseEvent.MOUSE_MOVED, 0, 0,
                (400 + (end.x - 12 - layout.width / 2) * scale).toInt(),
                (250 + (end.y - layout.height / 2) * scale).toInt(), 0, false,
            )
            val tooltip = checkNotNull(canvas.getToolTipText(hover))
            assertTrue("gDirectTexture" in tooltip && "directEmission" in tooltip, tooltip)
            val x = (400 + (box.x + box.width / 2 - layout.width / 2) * scale).toInt()
            val y = (250 + (box.centerY - layout.height / 2) * scale).toInt()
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
            var viewportChanges = 0
            canvas.viewportChanged = { viewportChanges++ }
            scroll(3, -1.0)
            assertEquals(1, viewportChanges)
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
            // Crossing the detail threshold in either direction keeps this texture under the cursor.
            canvas.zoom(50.0 / zoom, mouse.point)
            for (factor in listOf(2.0, 0.5)) {
                canvas.zoom(factor, mouse.point)
                assertEquals(factor > 1, canvas.graphLayout === scene.layout)
                canvas.select(null)
                canvas.dispatchEvent(mouse)
                assertEquals(emission, selected)
            }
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
    }
}
