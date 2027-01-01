package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.CaptureDetails
import slanglsp.editor.inspections.UnconsumedInspection
import slanglsp.editor.inspections.unused.observedUses
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.documentation.HoverDocumentationProvider
import slanglsp.editor.navigation.gpu.resourceProperties
import slanglsp.editor.navigation.gpu.routeText
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Origin
import slanglsp.gpu.runtime.CaptureGraph
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.mcp.GpuQuery

@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
@Tag("gpu")
@Tag("renderdoc")
internal class CaptureWorkspaceTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    fun replacementDisablesPreviousCaptureAndPreservesSourceMapping(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val registry = project.service<CaptureRegistry>()
        val next = runBlocking(Dispatchers.IO) {
            val capture = service<CaptureAnalysis>().inspect(Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED")))
            registry.associate(capture, project.shaderConfiguration(), supersedes = path)
            capture
        }
        project.awaitCapture(next.revision.path)
        runInEdtAndWait {
            val output = captureChoices(source, source.text.indexOf("directEmission")).single()
            assertEquals(next.revision.path, output.site.path)
        }
        assertTrue(path in registry.state.disabled)
        assertFalse(registry.state.ready(path, fragment.digest))
        registry.remove(path)
        assertFalse(path in registry.state.captures)
        assertTrue(next.revision.path in registry.state.captures)
    }

    @Test
    fun trustedCapturePublishesLinksAndQueryResults(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val locations = service<CaptureLocations>()
        val root = temp.toRealPath()
        val saved = XmlSerializer.serialize(locations.state)
        val restored = CaptureLocations()
        restored.loadState(XmlSerializer.deserialize(saved, CaptureLocations.State::class.java))
        assertTrue(root in restored.trusted(project))
        val connection = graph.connections.single()
        assertEquals(2, writes.size)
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
            val inspection = LocalInspectionEP.LOCAL_INSPECTION.extensionList.single { it.shortName == "SlangGpuUnconsumed" }
                .instantiateTool() as UnconsumedInspection
            val warnings = inspection.checkFile(source, InspectionManager.getInstance(project), true).orEmpty()
            val unread = warnings.single { it.psiElement?.text == "sky" }
            assertFalse(warnings.any { it.psiElement == output })
            val details = checkNotNull(unread.fixes).single() as CaptureDetails
            val preview = details.generatePreview(project, unread) as IntentionPreviewInfo.Html
            val evidence = preview.content().toString().replace(Regex("<[^>]+>"), "")
            assertTrue("new.rdc" in evidence && "Event: 8" in evidence && "Resolve" in evidence, evidence)
            assertFalse("<table" in preview.content().toString())
            assertEquals(output, verifiedTargets(input).single())
            assertEquals(listOf(input), verifiedTargets(output))
            assertTrue(input.textOffset in observedUses(target))
            val read = captureChoices(target, input.textOffset).single()
            assertTrue(read.before)
            assertEquals(14L, read.site.event)
            assertEquals(read.site, captureChoices(target, target.text.lastIndexOf("gDirectTexture")).single().site)
            val docs = checkNotNull(HoverDocumentationProvider().generateDoc(input, null))
            assertTrue("gDirectTexture" in docs, docs)
            assertTrue("R8G8B8A8_UNORM" in docs && "8 → 14" !in docs, docs)
            assertTrue(read.resourceProperties().any { it.value == "R8G8B8A8_UNORM" })
            val route = project.service<ResourceLinks>().targets(source).getValue(output.textOffset).single()
            assertTrue("new.rdc" in routeText(route) && "8 → 14" in routeText(route))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
            assertEquals(output, markers.single().element)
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
        val query = ReplayQuery(QueryKind.PICK, items.first())
        runBlocking(Dispatchers.IO) {
            assertTrue(previews.inspect(other, fragment.digest, query).rows.isNotEmpty())
        }
        assertTrue(graph === index.snapshot.fragments.getValue(path).versions)
        fun assertPreviewBlocked() = runBlocking {
            val failure = runCatching { previews.load(other, fragment.digest, items) }.exceptionOrNull()
            assertEquals(Failure.CHANGED, (failure as? RenderDocException)?.reason)
            val detail = runCatching { previews.inspect(other, fragment.digest, query) }.exceptionOrNull()
            assertEquals(Failure.CHANGED, (detail as? RenderDocException)?.reason)
        }
        runReadActionBlocking {
            val output = checkNotNull(source.findElementAt(source.text.indexOf("directEmission")))
            val routes = project.service<ResourceLinks>().targets(source).getValue(output.textOffset).map(::routeText)
            assertTrue(routes.any { "new.rdc" in it } && routes.any { "another.rdc" in it })
            assertEquals(1, verifiedTargets(output).size)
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
    fun unrelatedShaderLeavesLiveEvidenceAvailable(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val inventory = project.service<CaptureGraph>().inventory
        val before = index.snapshot
        val file = checkNotNull(index.file(target.virtualFile.path))
        val scans = inventory.discoveries
        val extractions = inventory.extractions
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                source.virtualFile.parent.createChildData(this, "unrelated.slang")
                    .setBinaryContent("float unrelated() { return 1; }".toByteArray())
                assertSame(file, index.file(target.virtualFile.path))
                assertSame(before, index.snapshot)
            }
        }
        checkNotNull(NativeServerSupport.awaitResult { index.snapshot.takeIf { index.settled } })
        assertSame(before, index.snapshot)
        assertEquals(scans, inventory.discoveries)
        assertEquals(extractions + 1, inventory.extractions)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    fun editingOnlyTheExtendedFramePreservesTheBasicCapture(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
        val text = Files.readString(directory.resolve("fill.comp.slang"))
        lateinit var fill: VirtualFile
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                fill = source.virtualFile.parent.createChildData(this, "fill.comp.slang")
                fill.setBinaryContent(text.toByteArray())
            }
        }
        val extended = capture.resolveSibling("extended.rdc")
        Files.copy(Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED")), extended)
        val other = project.awaitCapture(extended.toString())
        assertTrue(fill.path in other.dependencies)
        val original = checkNotNull(index.snapshot.fragments[path])
        runInEdtAndWait {
            val outputs = captureChoices(source, source.text.indexOf("directEmission"))
            assertEquals(listOf(8L, 8L), outputs.map { it.site.event })
            assertEquals(setOf(path, extended.toString()), outputs.map { it.site.path }.toSet())
            assertTrue(outputs.none { it.before })
            assertTrue(outputs.all { "Resolve" in it.label(false) && "Event" !in it.label(false) && "Mip" !in it.label(false) })
            WriteCommandAction.runWriteCommandAction(project) {
                fill.setBinaryContent(" $text".toByteArray())
                assertSame(original, index.snapshot.fragments[path])
                assertFalse(extended.toString() in index.snapshot.fragments)
                assertSame(original.files[target.virtualFile.path], index.file(target.virtualFile.path))
            }
        }
        val updated = project.awaitCapture(extended.toString())
        assertTrue(updated !== other)
        assertSame(original, index.snapshot.fragments[path])
    }

    @Test
    fun externalDuplicateAndEditedCompetitorHideRenamedSourceImmediately(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val inventory = project.service<CaptureGraph>().inventory
        val scans = inventory.discoveries
        val original = source.virtualFile
        val bytes = original.contentsToByteArray()
        val targetPath = target.virtualFile.path
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { original.rename(this, "renamed.slang") }
        }
        assertTrue(project.awaitCapture(path).files.getValue(targetPath).links.isNotEmpty())

        val directory = original.parent
        val duplicate = directory.toNioPath().resolve("external.slang")
        Files.write(duplicate, bytes)
        directory.refresh(false, false)
        val external = checkNotNull(directory.findChild("external.slang"))
        assertTrue(index.file(targetPath)?.links.isNullOrEmpty())
        assertTrue(project.awaitCapture(path).files.values.all { it.links.isEmpty() })
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                external.setBinaryContent("float unrelated;".toByteArray())
            }
        }
        assertTrue(project.awaitCapture(path).files.getValue(targetPath).links.isNotEmpty())
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                external.setBinaryContent(bytes)
                assertTrue(index.file(targetPath)?.links.isNullOrEmpty())
                assertTrue(index.file(original.path)?.links.isNullOrEmpty())
            }
        }
        assertTrue(project.awaitCapture(path).files.values.all { it.links.isEmpty() })
        assertEquals(scans, inventory.discoveries)
    }

    @Test
    fun competingFileInvalidatesBothDirectionsWithoutRediscovery(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val inventory = project.service<CaptureGraph>().inventory
        val scans = inventory.discoveries
        val extractions = inventory.extractions
        lateinit var duplicate: VirtualFile
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                val file = source.virtualFile
                duplicate = file.copy(this, file.parent.parent, file.name)
            }
        }
        assertTrue(index.file(target.virtualFile.path)?.links.isNullOrEmpty())
        val ambiguous = project.awaitCapture(path)
        assertTrue(ambiguous.files.values.all { it.links.isEmpty() })
        assertEquals(extractions + 1, inventory.extractions)
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { duplicate.delete(this) }
        }
        val restored = project.awaitCapture(path)
        assertTrue(restored.files.getValue(source.virtualFile.path).links.isNotEmpty())
        assertEquals(scans, inventory.discoveries)
        assertEquals(extractions + 1, inventory.extractions)
    }

    @Test
    fun traceSurvivesCaptureRemoval(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        // Resource IDs belong to the capture. The preflight compares the exported
        // trace with the checked-in one while preserving resource relationships.
        val exported = Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE")).resolveSibling("frame.slang-gpu.tsv")
        val trace = Files.readAllBytes(exported.takeIf { Files.isRegularFile(it) }
            ?: Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"), "frame.slang-gpu.tsv"))
        val service = project.service<ResourceLinks>()
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) {
                source.virtualFile.parent.createChildData(this, "frame.slang-gpu.tsv").setBinaryContent(trace)
            }
        }
        val row = checkNotNull(NativeServerSupport.awaitResult {
            runReadActionBlocking {
                service.targets(source).values.singleOrNull()?.singleOrNull()?.takeIf { link ->
                    link.runtime != null && link.corroboration.any { it.origin == Origin.TRACE }
                }
            }
        })
        assertTrue(row.verified)
        project.service<CaptureRegistry>().remove(path)
        runReadActionBlocking {
            assertEquals(Origin.TRACE, service.targets(target).values.single().single().evidence.origin)
            assertEquals(Origin.TRACE, service.targets(source).values.single().single().evidence.origin)
        }
    }

    @Test
    fun lostProjectTrustHidesObservations(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val service = project.service<ResourceLinks>()
        runReadActionBlocking { assertTrue(service.targets(source).isNotEmpty()) }
        runInEdtAndWait { TrustedProjects.setProjectTrusted(project, false) }
        assertTrue(index.snapshot.fragments.isEmpty())
        runReadActionBlocking {
            assertTrue(service.targets(source).isEmpty())
            assertTrue(observedUses(target).isEmpty())
        }
    }

    @Test
    fun unsavedShaderInvalidatesNavigationWithoutReplay(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val index = project.service<RuntimeIndex>()
        val inventory = project.service<CaptureGraph>().inventory
        val discoveries = inventory.discoveries
        val extractions = inventory.extractions
        val replay = service<RenderDocRuntime>()
        val requests = replay.requestCount
        val compilerStarts = Compiler.processStarts
        val reader = fragment.versions.matches.entries.single { it.value.source == target.virtualFile.path }
        inventory.releaseCachedSources()
        runInEdtAndWait {
            val document = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(source))
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// changed\n") }
            assertTrue(captureChoices(source, source.text.indexOf("directEmission")).isEmpty())
            assertTrue(index.file(target.virtualFile.path)?.links.isNullOrEmpty())
        }
        val updated = project.awaitCapture(path)
        assertEquals(discoveries, inventory.discoveries)
        assertEquals(extractions + 1, inventory.extractions)
        assertEquals(requests, replay.requestCount)
        assertEquals(compilerStarts, Compiler.processStarts)
        assertSame(fragment.versions.history, updated.versions.history)
        assertSame(reader.value, updated.versions.matches.getValue(reader.key))
        val stale = updated.versions.connections.single()
        assertFalse(stale.current)
        assertNotEquals(Confidence.VERIFIED, stale.confidence)
    }
}
