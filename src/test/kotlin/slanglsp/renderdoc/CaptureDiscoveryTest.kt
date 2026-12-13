package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.xmlb.XmlSerializer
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
import slanglsp.gpu.CaptureGraph
import slanglsp.gpu.Confidence
import slanglsp.gpu.ResourceLinks
import slanglsp.gpu.RuntimeIndex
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
            runInEdtAndWait {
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
