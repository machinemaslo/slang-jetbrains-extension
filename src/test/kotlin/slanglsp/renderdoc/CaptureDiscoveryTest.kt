package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.runReadActionBlocking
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
import com.intellij.util.xmlb.XmlSerializer
import java.awt.event.MouseWheelEvent
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.unused.observedUses
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.editor.rendergraph.GraphEditor
import slanglsp.editor.rendergraph.GraphEditors
import slanglsp.editor.rendergraph.GraphFile
import slanglsp.editor.rendergraph.CaptureBrowser
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphInspector
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.GraphViewport
import slanglsp.editor.rendergraph.stageName
import slanglsp.gpu.CaptureGraph
import slanglsp.gpu.Confidence
import slanglsp.gpu.ResourceLinks
import slanglsp.gpu.RuntimeIndex
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.frameGraph
import slanglsp.gpu.graph.layout
import slanglsp.mcp.GpuQuery
import slanglsp.settings.project.GpuConfigurable

internal class CaptureDiscoveryTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    fun extendedGraphKeepsStorageAndCopyEvidenceConservative() {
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
            val capture = Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED"))
            val path = runBlocking {
                registry.importCapture(capture, project.shaderConfiguration(), refresh = true).revision.path
            }
            val fragment = runBlocking { project.service<CaptureGraph>().build(setOf(path)).getValue(path) }
            val graph = fragment.versions
            val diagram = frameGraph(graph)
            val passes = diagram.nodes.values.filterIsInstance<FrameNode.Pass>()
            assertEquals(5, passes.count { it.kind == OperationKind.DRAW })
            assertEquals(1, passes.count { it.kind == OperationKind.COMPUTE })
            val transfer = passes.single { it.kind == OperationKind.COPY }
            val scene = GraphScene(diagram, layout(diagram), fragment)
            val copyLinks = scene.paths.filter { it.edge.from == transfer.id || it.edge.to == transfer.id }
            assertEquals(2, copyLinks.size)
            for (link in copyLinks) {
                val marker = link.chevron.bounds2D
                assertFalse(scene.paths.any { it !== link && it.chevron.bounds2D.intersects(marker) })
            }
            assertEquals(Confidence.PROBABLE, diagram.incoming.getValue(transfer.id).single().confidence)
            val slice = diagram.outgoing.getValue(transfer.id).single().to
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
                val browser = manager.openFiles.filterIsInstance<GraphFile>().single()
                assertEquals(null, browser.capture)
                val provider = FileEditorProviderManager.getInstance().getProviderList(project, browser).single()
                val editor = provider.createEditor(project, browser)
                try {
                    assertTrue(editor.component is CaptureBrowser)
                } finally {
                    Disposer.dispose(editor)
                    manager.closeFile(browser)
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
            val producer = scene.cards.getValue(NodeId.Operation(8))
            val consumer = scene.cards.getValue(NodeId.Operation(14))
            assertEquals("Resolve", producer.title)
            assertEquals("directEmission", scene.cards.getValue(emission).title)
            assertEquals("gDirectTexture", consumer.inputs.single().name)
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
                val toggle = com.intellij.util.ui.UIUtil.findComponentsOfType(
                    inspector, com.intellij.ui.components.ActionLink::class.java,
                ).single { it.text.contains("Event history") }
                val section = toggle.parent
                assertEquals(1, section.componentCount)
                toggle.doClick(0)
                assertEquals(2, section.componentCount)
                toggle.doClick(0)
                assertEquals(1, section.componentCount)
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
            registry.remove(path)
            assertTrue(Files.exists(capture))
            assertTrue(registry.state.captures.isEmpty())
        } finally {
            locations.set(project, temp.toRealPath(), false)
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
