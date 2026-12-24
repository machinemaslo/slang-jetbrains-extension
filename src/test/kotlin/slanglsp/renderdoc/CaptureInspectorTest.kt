package slanglsp.renderdoc

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.awt.event.MouseEvent
import javax.swing.JSlider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.SlangBundle.message
import slanglsp.editor.rendergraph.DescriptorPanel
import slanglsp.editor.rendergraph.EventHistory
import slanglsp.editor.rendergraph.FramePanel
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.InspectionSession
import slanglsp.editor.rendergraph.InspectorTree
import slanglsp.editor.rendergraph.InspectorView
import slanglsp.editor.rendergraph.PassPanel
import slanglsp.editor.rendergraph.ShaderReviewModel
import slanglsp.editor.rendergraph.TextureFile
import slanglsp.editor.rendergraph.TextureView
import slanglsp.editor.rendergraph.Thumbnail
import slanglsp.gpu.graph.NodeId

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureInspectorTest {
    @Test
    fun textureWipeAndResetUseTheDisplayedFrame() = withExtendedCapture {
        val selected = scene.inspections.cards.values.single { it.request == output }
        val scope = CoroutineScope(Dispatchers.EDT)
        lateinit var picture: TextureView
        runInEdtAndWait {
            picture = TextureView()
            picture.session = InspectionSession(scope, project.service<TexturePreviews>(), path, fragment.digest)
            picture.reset(selected, output)
            picture.setSize(840, 560)
            picture.addNotify()
        }
        try {
            runInEdtAndWait { picture.compare() }
            awaitCaptureUi { picture.canvas.frame?.rendered?.prior != null }
            runInEdtAndWait {
                renderSidebar(picture, "texture-wipe", 840, 560)
                val canvas = picture.canvas
                val frame = checkNotNull(canvas.frame)
                val slider = UIUtil.findComponentsOfType(picture, JSlider::class.java).single()
                val readout = UIUtil.findComponentsOfType(picture, JBTextArea::class.java)
                    .single { it.accessibleContext.accessibleName == message("graph.pixelValues") }
                fun mouse(id: Int, x: Int) {
                    canvas.dispatchEvent(MouseEvent(canvas, id, 0, 0, x, canvas.height / 2, 0, 0, 0, false, 0))
                }
                mouse(MouseEvent.MOUSE_MOVED, canvas.width / 2)
                assertTrue(readout.text.isNotEmpty())
                mouse(MouseEvent.MOUSE_MOVED, 0)
                assertTrue(canvas.pixel == null && readout.text.isEmpty())
                mouse(MouseEvent.MOUSE_MOVED, canvas.width / 2)
                mouse(MouseEvent.MOUSE_EXITED, -1)
                assertTrue(canvas.pixel == null && readout.text.isEmpty())
                picture.pinPixel(128 to 128)
                mouse(MouseEvent.MOUSE_EXITED, -1)
                assertEquals(128 to 128, canvas.pixel)
                slider.value = 100
                assertEquals(checkNotNull(frame.rendered.prior).getRGB(128, 128), canvas.displayColor())
                val before = checkNotNull(frame.sample(output.copy(before = true), 128, 128))
                assertEquals("${message("graph.before", output.event.toString())}  (128, 128)  $before", readout.text)
                slider.value = 0
                assertEquals(frame.rendered.current.getRGB(128, 128), canvas.displayColor())
                val after = checkNotNull(frame.sample(output, 128, 128))
                assertTrue(before != after)
                assertEquals("${message("graph.after", output.event.toString())}  (128, 128)  $after", readout.text)
                assertTrue(frame === canvas.frame)
                UIUtil.findComponentsOfType(picture, ActionLink::class.java)
                    .single { it.text == message("graph.reset") }.doClick(0)
                assertTrue(canvas.frame == null && canvas.pixel == null)
                assertFalse(slider.isVisible)
            }
        } finally {
            runInEdtAndWait {
                picture.removeNotify()
                scope.cancel()
            }
        }
    }

    @Test
    fun frameScanFindingsNavigateToPassBufferAndTextureDetails() = withExtendedCapture {
        val pipeline = inspect(ReplayQuery(QueryKind.PIPELINE, event = dispatch.event.id))
        val sample = bufferSample()
        val images = loadImages()
        val inspectorScope = CoroutineScope(Dispatchers.EDT)
        lateinit var active: GraphInspector
        lateinit var overviewCanvas: GraphCanvas
        lateinit var framePanel: FramePanel
        try {
            runInEdtAndWait {
                active = GraphInspector(project, path, scene.model)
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
            val review = ShaderReviewModel(fragment)
            checkFrameAnalysis(framePanel, review, images, sample)
            checkPassViews(active, overviewCanvas, sample, pipeline)
            checkBufferFields(active)
            checkTextureHistory(active, review, images.getValue(output))
        } finally {
            runInEdtAndWait {
                if (framePanel.isDisplayable) framePanel.removeNotify()
                active.removeNotify()
                inspectorScope.cancel()
            }
        }
    }

    private fun ExtendedCapture.checkPassViews(
        active: GraphInspector,
        overviewCanvas: GraphCanvas,
        sample: ByteArray,
        pipeline: ReplayData,
    ) {
        val stripped = scene.cards.getValue(NodeId.Operation(39))
        val reflectedType = "Texture2D<float> · ${message("graph.reflected")}"
        fun panels() = UIUtil.findComponentsOfType(active, PassPanel::class.java)
        awaitPanel(active, "draw-inspector", height = 640) {
            panels().single().let { panel ->
                panel.status.text.isEmpty() &&
                    UIUtil.findComponentsOfType(panel, Thumbnail::class.java)
                        .count { it.preview?.image != null } >= 2 &&
                    UIUtil.findComponentsOfType(panel, ActionLink::class.java)
                        .any { it.text == message("graph.stateDetails") }
            }
        }
        runInEdtAndWait {
            val manager = FileEditorManager.getInstance(project)
            UIUtil.findComponentsOfType(active, ActionLink::class.java)
                .single { it.text == message("graph.compareImages") }.doClick(0)
            val comparison = manager.openFiles.filterIsInstance<TextureFile>().single()
            assertTrue(comparison.compare && comparison.selection.comparable)
            assertEquals(output.copy(large = true), comparison.request)
            manager.closeFile(comparison)
            active.select(stripped.node.id, null)
            val overview = panels().single()
            UIUtil.findComponentsOfType(overview, ActionLink::class.java)
                .single { it.text == message("graph.bindings") }.doClick(0)
            assertEquals(InspectorView.BINDINGS, active.views.selector.selectedItem)
            val descriptors = UIUtil.findComponentsOfType(active, DescriptorPanel::class.java).single()
            val tree = descriptors.tree
            assertEquals(4, tree.rowCount)
            UIUtil.findComponentsOfType(descriptors, com.intellij.ui.components.JBCheckBox::class.java)
                .single().doClick(0)
            assertEquals(3, tree.rowCount)
            assertTrue(tree.getPathForRow(1).toString().contains("light"))
            assertTrue(tree.getPathForRow(2).toString().contains("tiles"))
            tree.expandRow(2)
            tree.expandRow(1)
            assertEquals(reflectedType, checkNotNull(tree.getPathForRow(2)).lastPathComponent.toString())
            renderSidebar(active, "draw-39-bindings", 420, 480)
            UIUtil.findComponentsOfType(descriptors, com.intellij.ui.SearchTextField::class.java)
                .single().text = "Texture2D<float>"
            assertEquals(2, tree.rowCount)
            assertTrue(tree.getPathForRow(1).toString().contains("light"))
            active.select(dispatch.id, null)
            assertEquals(InspectorView.OVERVIEW, active.views.selector.selectedItem)
            val available = (0 until active.views.selector.itemCount).map(active.views.selector::getItemAt)
            assertEquals(listOf(InspectorView.OVERVIEW, InspectorView.BINDINGS,
                InspectorView.CONNECTIONS, InspectorView.HISTORY), available)
            assertFalse(active.views.isCreated(InspectorView.CONNECTIONS))
            assertFalse(active.views.isCreated(InspectorView.BINDINGS))
            overviewCanvas.showBuffer(preview.link, sample)
            assertTrue(overviewCanvas.sampleFor(diagram.outgoing.getValue(written).first()).isEmpty())
        }
        val dispatchLabel = message("graph.dispatchSummary", pipeline.groups.toString())
        awaitPanel(active, "compute-inspector", height = 640) {
            UIUtil.findComponentsOfType(active, ActionLink::class.java)
                .any { it.text == dispatchLabel }
        }
        runInEdtAndWait {
            assertInspectorTypography(active, scene.cards.getValue(dispatch.id).title)
            overviewCanvas.setSize(scene.layout.width, scene.layout.height)
            renderRegion(overviewCanvas, cards.map { it.node.id } + dispatch.id, "dispatch")
            val overview = panels().single()
            val fields = UIUtil.findComponentsOfType(overview, javax.swing.JTextArea::class.java)
            val values = fields.map { it.accessibleContext.accessibleName }
            val visible = fields.map { it.text }
            assertTrue(visible.containsAll(listOf("scale", "weight", "[0].scale", "[0].weight", "0.25", "0.5")),
                visible.toString())
            assertTrue(listOf("scale = 0.25", "weight = 0.5", "[0].scale = 0.25", "[0].weight = 0.5")
                .all { it in values }, values.toString())
            val links = UIUtil.findComponentsOfType(overview, ActionLink::class.java)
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
    }

    private fun checkBufferFields(active: GraphInspector) {
        awaitPanel(active, "buffer-fields") {
            UIUtil.findComponentsOfType(active, ActionLink::class.java)
                .any { it.text == "float4 tint;" }
        }
        runInEdtAndWait {
            val records = UIUtil.findComponentsOfType(
                active, com.intellij.ui.components.JBCheckBox::class.java,
            ).single { it.text == message("graph.records") }
            assertFalse(records.font.isBold)
            records.doClick(0)
        }
        awaitPanel(active, "buffer-tree") {
            UIUtil.findComponentsOfType(active, InspectorTree::class.java)
                .singleOrNull()?.rowCount?.let { it > 10 } == true
        }
    }

    private fun ExtendedCapture.checkTextureHistory(active: GraphInspector, review: ShaderReviewModel, preview: Preview) {
        val selected = scene.inspections.cards.entries.single { it.value.request == output }
        runInEdtAndWait {
            active.review = review
            active.select(selected.key, null)
            active.image.display(preview)
            renderSidebar(active, "texture-inspector")
            renderSidebar(active, "texture-inspector-narrow", 260, 640)
            val canvas = active.image.picture.canvas
            for (key in listOf(java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.KeyEvent.VK_ENTER)) {
                val stroke = javax.swing.KeyStroke.getKeyStroke(key, 0)
                canvas.getActionForKeyStroke(stroke).actionPerformed(java.awt.event.ActionEvent(canvas, 0, ""))
            }
        }
        awaitPanel(active, "texture-history") {
            UIUtil.findComponentsOfType(active, EventHistory::class.java)
                .single().events.model.size > 0
        }
        runInEdtAndWait {
            renderNarrowInspector {
                GraphInspector(project, path, scene.model).apply {
                    select(selected.key, null)
                    image.display(preview)
                }
            }
            active.views.display(InspectorView.HISTORY)
            val events = UIUtil.findComponentsOfType(active, EventHistory::class.java).single()
            assertTrue(events.events.model.size > 0)
            renderSidebar(active, "resource-history")
            val manager = FileEditorManager.getInstance(project)
            repeat(2) { checkNotNull(active.image.openEditor).invoke(selected.value, checkNotNull(active.image.request)) }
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
    }

    private fun ExtendedCapture.checkFrameAnalysis(
        framePanel: FramePanel,
        review: ShaderReviewModel,
        images: Map<ImageRequest, Preview>,
        sample: ByteArray,
    ) {
        awaitPanel(framePanel, "frame-overview") {
            UIUtil.findComponentsOfType(framePanel, javax.swing.JTextArea::class.java).size >= 5
        }
        fun frameTree() = UIUtil.findComponentsOfType(framePanel, InspectorTree::class.java)
            .singleOrNull()
        runInEdtAndWait { framePanel.selector.selectedIndex = 1 }
        awaitPanel(framePanel, "frame-events") {
            frameTree()?.apply {
                assertEquals(graph.capture.analysis.events.size, rowCount)
                expandRow(graph.capture.analysis.events.indexOfFirst { it.id == dispatch.event.id })
            } != null
        }
        runInEdtAndWait { framePanel.selector.selectedIndex = 2 }
        awaitPanel(framePanel, "frame-resources") {
            frameTree()?.apply {
                expandRow(0)
                expandRow(1)
            } != null
        }
        runInEdtAndWait { framePanel.selector.selectedIndex = 3 }
        awaitPanel(framePanel, "frame-timeline") { framePanel.table.columnCount == 6 }
        var matchingEvents: Set<Long>? = null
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
            UIUtil.findComponentsOfType(framePanel, ActionLink::class.java).single {
                it.text == message("graph.scan")
            }.doClick(0)
        }
        awaitPanel(framePanel, "frame-matches") { matchingEvents != null }
        runInEdtAndWait {
            assertTrue(checkNotNull(matchingEvents).containsAll(listOf(output.event, overwritten[2].event)))
            assertTrue(review.notes.any { it.pixel == (32 to 48) && it.event == rectangle.id.event })
            assertFalse(review.notes.any { it.rewrite })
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
                    surface.dispatchEvent(MouseEvent(surface, MouseEvent.MOUSE_PRESSED,
                        0, 0, x, y, 1, false, MouseEvent.BUTTON2))
                    surface.dispatchEvent(MouseEvent(surface, MouseEvent.MOUSE_DRAGGED,
                        0, 0, x + 250 + (here.x - other.x) / 2, y + (here.centerY - other.centerY) / 2, 1, false))
                    surface.dispatchEvent(MouseEvent(surface, MouseEvent.MOUSE_RELEASED,
                        0, 0, x, y, 1, false, MouseEvent.BUTTON2))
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
            val badge = MouseEvent(surface, MouseEvent.MOUSE_PRESSED, 0, 0, x, y, 1, false, MouseEvent.BUTTON1)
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
            val scan = UIUtil.findComponentsOfType(framePanel, ActionLink::class.java).single {
                it.text == message("graph.scan")
            }
            scan.doClick(0)
            framePanel.removeNotify()
            assertEquals("", framePanel.status.text)
        }
    }

    private fun awaitPanel(
        panel: javax.swing.JComponent,
        name: String,
        height: Int = 480,
        ready: () -> Boolean,
    ) = awaitCaptureUi {
        if (!ready()) return@awaitCaptureUi false
        renderSidebar(panel, name, height = height)
        if (panel is GraphInspector) renderSidebar(panel, "$name-narrow", 260, 640)
        true
    }
}
