package slanglsp.gpu.connections

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.SymbolDeclarationHandler
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.RenderDocRuntime

@Tag("platform")
@Tag("gpu")
internal class ResourceNavigationTest : ResourceFixture() {
    @Test
    fun indexedLinksExpireOnUnsavedEdits() {
        val fixture = NativeServerSupport.isolatedFixture("ResourceLinks")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            lateinit var target: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("shade.slang", producer)
                target = fixture.addFileToProject("post.slang", consumer)
                fixture.addFileToProject("frame.slang-gpu.tsv", trace())
            }
            fun links() = runReadActionBlocking {
                verifiedTargets(checkNotNull(target.findElementAt(consumer.indexOf("bloom"))), producer = true).map { it.text }
            }
            assertEquals(listOf("glow"), NativeServerSupport.awaitResult { links().takeIf { it.isNotEmpty() } })
            val service = fixture.project.service<ResourceLinks>()
            val index = service.indexForTests
            val compilerStarts = Compiler.processStarts
            val replay = service<RenderDocRuntime>()
            val requests = replay.requestCount
            val resolutions = service.destinationLookups
            runReadActionBlocking {
                val output = checkNotNull(source.findElementAt(producer.indexOf("glow")))
                val input = checkNotNull(target.findElementAt(consumer.indexOf("bloom")))
                val markers = mutableListOf<LineMarkerInfo<*>>()
                val cached = service.targets(source)
                repeat(100) { assertSame(cached, service.targets(source)) }
                assertEquals(consumer.indexOf("bloom"), service.declaration(target, consumer.lastIndexOf("bloom"))?.fact?.offset)
                ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
                assertTrue(checkNotNull(markers.single().lineMarkerTooltip).contains("image3"))
                assertEquals(resolutions, service.destinationLookups)
                assertEquals(compilerStarts, Compiler.processStarts)
                assertEquals(requests, replay.requestCount)
                val definition = SymbolDeclarationHandler().getGotoDeclarationTargets(input, input.textOffset, null)
                assertEquals(output, definition?.singleOrNull())
                assertEquals("bloom", verifiedTargets(output, producer = false).single().text)
                assertTrue(resourceDocumentation(source, output.textOffset).contains("image3"))
            }
            val beforeIndexing = index.scans
            DumbModeTestUtils.runInDumbModeSynchronously(fixture.project) {
                runReadActionBlocking { assertTrue(service.targets(source).isNotEmpty()) }
            }
            checkNotNull(NativeServerSupport.awaitResult { index.scans.takeIf { it > beforeIndexing } })
            assertEquals(listOf("glow"), links())
            val scans = index.scans
            val extractions = index.extractions
            runInEdtAndWait {
                val manager = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(manager.getDocument(source))
                WriteCommandAction.runWriteCommandAction(fixture.project) { document.insertString(0, " ") }
                manager.commitDocument(document)
            }
            assertTrue(links().isEmpty())
            checkNotNull(NativeServerSupport.awaitResult { index.snapshot.takeIf { it.hidden.isEmpty() } })
            assertEquals(scans, index.scans)
            assertEquals(extractions + 1, index.extractions)
            assertEquals(1, index.snapshot.graph.joins)
            assertTrue(links().isEmpty())
            runInEdtAndWait {
                // A standalone editor supplies document-local undo without starting the LSP client.
                val factory = EditorFactory.getInstance()
                val editor = factory.createEditor(source.fileDocument, fixture.project)
                try {
                    UndoManager.getInstance(fixture.project).undo(TextEditorProvider.getInstance().getTextEditor(editor))
                } finally {
                    factory.releaseEditor(editor)
                }
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            assertEquals(listOf("glow"), NativeServerSupport.awaitResult { links().takeIf { it.isNotEmpty() } })
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { source.virtualFile.rename(this, "renamed.slang") }
            }
            assertTrue(links().isEmpty())
            checkNotNull(NativeServerSupport.awaitResult { index.snapshot.takeIf { it.hidden.isEmpty() } })
            assertTrue(links().isEmpty())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { source.virtualFile.rename(this, "shade.slang") }
            }
            assertEquals(listOf("glow"), NativeServerSupport.awaitResult { links().takeIf { it.isNotEmpty() } })
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) { source.delete() }
            }
            assertTrue(links().isEmpty())
            checkNotNull(NativeServerSupport.awaitResult { index.snapshot.takeIf { it.hidden.isEmpty() } })
            assertTrue(links().isEmpty())
            assertEquals(scans, index.scans)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun navigateCapturedPlayground() {
        val directory = Path.of("dev/playground/renderdoc")
        val files = Files.list(directory).use { paths ->
            paths.filter { it.toString().endsWith(".slang") || it.toString().endsWith(".slang-gpu.tsv") }
                .toList().associate { it.fileName.toString() to Files.readString(it) }
        }
        val fixture = NativeServerSupport.isolatedFixture("RenderDocPlayground")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        val registry = project.service<CaptureRegistry>()
        registry.preferences(discover = false, automatic = false, probable = true)
        val links = project.service<ResourceLinks>()
        val index = links.indexForTests
        try {
            lateinit var resolve: PsiFile
            lateinit var tonemap: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val projectFiles = files.filterKeys { it.endsWith(".slang") }.mapValues { (name, text) ->
                    fixture.addFileToProject("dev/playground/renderdoc/$name", text)
                }
                resolve = projectFiles.getValue("resolve.frag.slang")
                tonemap = projectFiles.getValue("tonemap.frag.slang")
            }
            val offset = runReadActionBlocking { tonemap.text.lastIndexOf("gDirectTexture") }
            checkNotNull(NativeServerSupport.awaitResult { runReadActionBlocking { links.declaration(tonemap, offset) } })
            runReadActionBlocking { assertTrue(links.targets(tonemap).isEmpty()) }
            val host = Files.readString(Path.of("dev/renderdoc/main.cpp"))
            runInEdtAndWait {
                fixture.addFileToProject("dev/renderdoc/main.cpp", host)
            }
            checkNotNull(NativeServerSupport.awaitResult { index.snapshot.takeIf { it.hidden.isEmpty() } })
            runReadActionBlocking {
                for (file in listOf(resolve, tonemap)) {
                    assertTrue(links.targets(file).values.flatten().none { it.verified || it.runtime != null })
                }
            }
            runInEdtAndWait {
                fixture.addFileToProject("dev/playground/renderdoc/frame.slang-gpu.tsv", files.getValue("frame.slang-gpu.tsv"))
            }
            checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking { links.targets(resolve).values.flatten().firstOrNull { it.verified } }
            })
            runReadActionBlocking {
                val input = checkNotNull(tonemap.findElementAt(tonemap.text.indexOf("gDirectTexture")))
                val output = checkNotNull(resolve.findElementAt(resolve.text.indexOf("directEmission")))
                val handler = SymbolDeclarationHandler()
                assertEquals(output, handler.getGotoDeclarationTargets(input, input.textOffset, null)?.singleOrNull())
                assertEquals(listOf(input), verifiedTargets(output, producer = false))
                assertTrue(resourceDocumentation(resolve, output.textOffset).contains("ResourceId::"))
                val sky = checkNotNull(resolve.findElementAt(resolve.text.indexOf("sky")))
                assertTrue(verifiedTargets(sky, producer = false).isEmpty())
            }
            val before = index.scans
            runInEdtAndWait {
                ModuleRootModificationUtil.updateModel(fixture.module) { model ->
                    for (entry in model.contentEntries) model.removeContentEntry(entry)
                }
            }
            runReadActionBlocking { assertTrue(links.targets(resolve).isEmpty()) }
            checkNotNull(NativeServerSupport.awaitResult { index.scans.takeIf { it > before } })
            runReadActionBlocking { assertTrue(links.targets(resolve).isEmpty()) }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
        assertTrue(index.snapshot.files.isEmpty())
    }
}
