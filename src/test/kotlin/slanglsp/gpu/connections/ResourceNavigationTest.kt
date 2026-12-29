package slanglsp.gpu.connections

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.hints.declarative.InlayHintsProviderExtensionBean
import com.intellij.codeInsight.intention.impl.config.IntentionManagerImpl
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.awt.RelativePoint
import com.intellij.usages.Usage
import java.awt.Point
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.SlangBundle.message
import slanglsp.editor.navigation.gpu.ConnectionUsage
import slanglsp.editor.navigation.gpu.ConnectionUsages
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.Direction
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.ShaderConnections
import slanglsp.editor.navigation.gpu.directionOf
import slanglsp.editor.navigation.gpu.resourceDocumentation
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.RenderDocRuntime

@Tag("platform")
@Tag("gpu")
internal class ResourceNavigationTest : ResourceFixture() {
    @Test
    fun chooserGroupsEventsByShaderDestination() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderChooser")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("shade.slang", producer)
                for (file in listOf("blend.slang", "tonemap.frag.slang")) {
                    fixture.addFileToProject(file, consumer)
                    fixture.addFileToProject("$file.slang-gpu.tsv", trace(c = file))
                }
                fixture.addFileToProject("extra.slang-gpu.tsv", trace(c = "blend.slang"))
            }
            val service = fixture.project.service<ResourceLinks>()
            val links = checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking { service.targets(source).values.singleOrNull()?.takeIf { it.size == 3 } }
            })
            val choices = ShaderConnections(links)
            val pointer = runReadActionBlocking {
                SmartPointerManager.createPointer(checkNotNull(source.findElementAt(producer.indexOf("glow"))))
            }
            val handler = ConnectionUsages(pointer, choices)
            fun results(search: ConnectionUsages) = buildList {
                search.createUsageSearcher().generate { add(it as ConnectionUsage) }
            }
            val rows = results(handler)
            assertEquals(listOf("blend.slang", "tonemap.frag.slang"), rows.map { it.file?.name })
            assertEquals(listOf(2, 1), rows.map { it.routes.size })
            runReadActionBlocking {
                for (row in rows) {
                    assertEquals("bloom", row.element?.text)
                    assertEquals(consumer.indexOf("bloom"), row.navigationOffset)
                    assertEquals("(0; ${consumer.indexOf("bloom")})", row.computeText().first().text)
                    assertTrue(row.isValid)
                    assertTrue(row.tooltipText.contains("image3"))
                }
            }
            val scope = runReadActionBlocking {
                GlobalSearchScope.fileScope(fixture.project, checkNotNull(rows.last().file))
            }
            assertEquals("tonemap.frag.slang", results(handler.withScope(scope)).single().file?.name)
            lateinit var shown: Future<out Collection<Usage>>
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(fixture.project, false)
                val editor = checkNotNull(FileEditorManager.getInstance(fixture.project).openTextEditor(
                    OpenFileDescriptor(fixture.project, source.virtualFile), true,
                ))
                shown = handler.show(editor, RelativePoint(editor.contentComponent, Point()))
            }
            assertEquals(2, shown.get(10, TimeUnit.SECONDS).filterIsInstance<ConnectionUsage>().size)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun gutterClickOpensTheExactDeclarationInBothDirections() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderNavigation")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            lateinit var target: PsiFile
            val project = fixture.project
            val editors = FileEditorManager.getInstance(project)
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(project, false)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("shade.slang", producer)
                target = fixture.addFileToProject("post.slang", consumer)
                fixture.addFileToProject("frame.slang-gpu.tsv", trace())
                fixture.addFileToProject("second.slang-gpu.tsv", trace())
                editors.openTextEditor(OpenFileDescriptor(project, source.virtualFile), true)
            }
            val links = project.service<ResourceLinks>()
            checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking { links.targets(source).values.singleOrNull()?.takeIf { it.size == 2 } }
            })
            fun <T : PsiElement> click(marker: LineMarkerInfo<T>) {
                val editor = checkNotNull(editors.selectedTextEditor)
                val event = MouseEvent(
                    editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
                    0, 0, 0, 1, false, MouseEvent.BUTTON1,
                )
                checkNotNull(marker.navigationHandler).navigate(event, checkNotNull(marker.element))
            }
            fun follow(from: PsiFile, symbol: String, to: PsiFile, expected: Int) {
                runInEdtAndWait {
                    val leaf = checkNotNull(from.findElementAt(from.text.indexOf(symbol)))
                    val markers = mutableListOf<LineMarkerInfo<*>>()
                    ResourceMarkers().collectSlowLineMarkers(listOf(leaf), markers)
                    click(markers.single())
                }
                checkNotNull(NativeServerSupport.awaitResult {
                    var offset: Int? = null
                    runInEdtAndWait {
                        val editor = editors.selectedTextEditor
                        if (editor?.document === to.fileDocument) offset = editor.caretModel.offset
                    }
                    offset?.takeIf { it == expected }
                })
            }
            follow(source, "glow", target, consumer.indexOf("bloom"))
            follow(target, "bloom", source, producer.indexOf("glow"))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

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
                verifiedTargets(checkNotNull(target.findElementAt(consumer.indexOf("bloom")))).map { it.text }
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
                val use = checkNotNull(target.findElementAt(consumer.lastIndexOf("bloom")))
                assertEquals(input.textOffset, service.declarations(target, use.textOffset).single().fact.offset)
                ResourceMarkers().collectSlowLineMarkers(listOf(output), markers)
                val marker = markers.single() as RelatedItemLineMarkerInfo<*>
                assertEquals(message("gpu.nav.readers"), marker.lineMarkerTooltip)
                assertSame(Direction.READERS.icon, marker.icon)
                val incoming = mutableListOf<LineMarkerInfo<*>>()
                ResourceMarkers().collectSlowLineMarkers(listOf(input), incoming)
                assertEquals(message("gpu.nav.writers"), incoming.single().lineMarkerTooltip)
                assertSame(Direction.WRITERS.icon, incoming.single().icon)
                val route = cached.getValue(output.textOffset).single()
                assertEquals(route, ShaderConnections(setOf(route)).direct)
                assertEquals(Direction.BOTH, directionOf(setOf(route, route.copy(outgoing = false))))
                assertEquals(resolutions, service.destinationLookups)
                assertEquals(compilerStarts, Compiler.processStarts)
                assertEquals(requests, replay.requestCount)
                assertEquals(input, marker.createGotoRelatedItems().single().element)
                assertEquals(output, verifiedTargets(input).single())
                assertTrue(verifiedTargets(use).isEmpty())
                assertTrue(resourceDocumentation(target, use.textOffset).isEmpty())
                assertEquals("bloom", verifiedTargets(output).single().text)
                assertTrue(resourceDocumentation(source, output.textOffset).isEmpty())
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
                val intentions = IntentionManagerImpl.EP_INTENTION_ACTIONS
                    .extensionList.filter { it.className.startsWith("slanglsp.editor.navigation.gpu.") }
                assertEquals(
                    listOf("GoToConsumers", "GoToProducer", "InspectBuffer", "InspectTexture"),
                    intentions.map { it.className.substringAfterLast('.') }.sorted(),
                )
                assertTrue(intentions.all { it.language == resolve.language.id })
                assertTrue(intentions.all { it.categories?.single() == message("gpu.links") })
                val values = InlayHintsProviderExtensionBean.EP.extensionList.single {
                    it.providerId == "slang.capture.values"
                }
                assertTrue(values.isEnabledByDefault)
                assertEquals(message("gpu.values.title"), values.getProviderName())
            }
            val offset = runReadActionBlocking { tonemap.text.lastIndexOf("gDirectTexture") }
            checkNotNull(NativeServerSupport.awaitResult {
                runReadActionBlocking { links.declarations(tonemap, offset).singleOrNull() }
            })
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
                assertEquals(output, verifiedTargets(input).single())
                assertEquals(listOf(input), verifiedTargets(output))
                assertTrue(resourceDocumentation(resolve, output.textOffset).isEmpty())
                assertTrue(captureChoices(resolve, output.textOffset).isEmpty())
                val sky = checkNotNull(resolve.findElementAt(resolve.text.indexOf("sky")))
                assertTrue(verifiedTargets(sky).isEmpty())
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
