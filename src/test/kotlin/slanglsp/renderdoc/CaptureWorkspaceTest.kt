package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle.message
import slanglsp.editor.inspections.unused.observedUses
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.editor.rendergraph.CaptureBrowser
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphEditor
import slanglsp.editor.rendergraph.GraphEditors
import slanglsp.editor.rendergraph.GraphFile
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphModel
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.InspectorView
import slanglsp.editor.rendergraph.ShaderReviewModel
import slanglsp.gpu.CaptureGraph
import slanglsp.gpu.Confidence
import slanglsp.gpu.ResourceLinks
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.frameGraph
import slanglsp.mcp.GpuQuery

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
internal class CaptureWorkspaceTest {
    @Test
    fun trustedCapturePublishesLinksAndQueryResults(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val locations = service<CaptureLocations>()
        val index = project.service<RuntimeIndex>()
        val root = temp.toRealPath()
        val saved = XmlSerializer.serialize(locations.state)
        val restored = CaptureLocations()
        restored.loadState(XmlSerializer.deserialize(saved, CaptureLocations.State::class.java))
        assertTrue(root in restored.trusted(project))
        val connection = graph.connections.single()
        assertEquals(2, writes.size)
        assertEquals(NodeId.Operation(14), diagram.outgoing.getValue(emission).single().to)
        assertFalse(NodeId.Operation(10) in diagram.nodes)
        assertEquals(Confidence.VERIFIED, connection.confidence)
        assertTrue(connection.current)
        assertEquals(8L, connection.version.writer?.event)
        assertEquals(14L, connection.consumer.event)
        assertEquals(2L, connection.consumer.access.space)
        assertEquals(1L, connection.consumer.access.slot)
        assertTrue(graph.versions(connection.version.resource).none { it.event == 10L })
        val query = GpuQuery(fragment, true)
        assertTrue(query.edges(14, true).toString().contains("writer=8"))
        assertTrue(query.edges(8, false).toString().contains("reader=14"))
        assertTrue(query.downstream(8).toString().contains("event=14"))
        assertEquals(14L, query.info(connection.version.resource)["last"])
        assertTrue(query.pipelineAt(14).toString().contains("tonemap.frag.slang"))
        runReadActionBlocking {
            val input = checkNotNull(target.findElementAt(target.text.indexOf("gDirectTexture")))
            val output = checkNotNull(source.findElementAt(source.text.indexOf("directEmission")))
            val handler = SymbolDeclarationHandler()
            assertEquals(output, handler.getGotoDeclarationTargets(input, input.textOffset, null)?.singleOrNull())
            assertEquals(listOf(input), verifiedTargets(output, producer = false))
            assertTrue(input.textOffset in observedUses(target))
            val docs = resourceDocumentation(target, input.textOffset)
            assertTrue("R8G8B8A8_UNORM" in docs && "8 → 14" in docs, docs)
            val markers = mutableListOf<LineMarkerInfo<*>>()
            ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
            assertTrue(checkNotNull(markers.single().lineMarkerTooltip).contains("new.rdc"))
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
    }

    @Test
    fun independentCapturesRecheckTrustBeforeServingCachedPreviews(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val locations = service<CaptureLocations>()
        val registry = project.service<CaptureRegistry>()
        val index = project.service<RuntimeIndex>()
        val root = temp.toRealPath()
        loadImages()
        val other = Files.copy(capture, root.resolve("another.rdc")).toString()
        project.awaitCapture(other)
        assertTrue(graph === index.snapshot.fragments.getValue(path).versions)
        lateinit var browser: CaptureBrowser
        runInEdtAndWait { browser = CaptureBrowser(project) }
        try {
            awaitCaptureUi {
                val model = browser.list.model
                val rows = List(model.size) { model.getElementAt(it) }
                rows.any { it.path == path && it.ready } && rows.any { it.path == other && it.ready }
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
            val output = checkNotNull(source.findElementAt(source.text.indexOf("directEmission")))
            val docs = resourceDocumentation(source, output.textOffset)
            assertTrue("new.rdc" in docs && "another.rdc" in docs, docs)
            assertEquals(1, verifiedTargets(output, producer = false).size)
        }
        registry.enable(other, false)
        assertPreviewBlocked()
        project.awaitCapture(path)
        assertEquals(setOf(path), index.snapshot.fragments.keys)
        assertTrue(other in registry.state.captures)
        registry.enable(other, true)
        project.awaitCapture(other)
        // Even a fully cached batch must be reauthorized against the current file revision.
        locations.set(project, root, false)
        Files.writeString(Path.of(other), "replaced")
        assertPreviewBlocked()
        registry.remove(other)
        project.awaitCapture(path)
        registry.remove(path)
        assertTrue(Files.exists(capture))
        assertTrue(registry.state.captures.isEmpty())
        Files.list(root).use { files ->
            assertEquals(setOf("new.rdc", "another.rdc"), files.map { it.fileName.toString() }.toList().toSet())
        }
    }

    @Test
    fun unsavedShaderInvalidatesNavigationAndShowsCapturedSource(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        runInEdtAndWait {
            val inspector = GraphInspector(project, path, scene.model)
            val writer = inspector.rows(emission, null).firstNotNullOf { it.jump }
            assertTrue(inspector.navigation.descriptor(writer) != null)
            val document = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(source))
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// changed\n") }
            assertTrue(index.file(target.virtualFile.path)?.links.isNullOrEmpty())
            assertEquals(null, inspector.navigation.descriptor(writer))
        }
        val stale = runBlocking { checkNotNull(project.service<CaptureGraph>().resolve(path)) }.connections.single()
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
        val changedScene = GraphScene(GraphModel(changedGraph, updated))
        runInEdtAndWait {
            val comparison = changed.comparison(project)
            assertEquals(listOf(message("graph.capturedSource"), source.virtualFile.path), comparison.contentTitles)
            assertEquals(listOf(changed.captured, changed.current), comparison.contents.map {
                (it as com.intellij.diff.contents.DocumentContent).document.text
            })
            val details = GraphInspector(project, path, changedScene.model)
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
    }
}
