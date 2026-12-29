package slanglsp.renderdoc

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiManager
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.UIUtil
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JSpinner
import javax.swing.JTree
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.SlangBundle.message
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.capture.SourceProbe
import slanglsp.gpu.capture.SourceReload
import slanglsp.gpu.capture.containsShaders
import slanglsp.editor.inlay.SelectedEvent
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.EventVision
import slanglsp.editor.navigation.gpu.LivePreview
import slanglsp.editor.navigation.gpu.PreviewTarget
import slanglsp.editor.navigation.gpu.PreviewVision
import slanglsp.editor.navigation.gpu.TextureCanvas
import slanglsp.editor.navigation.gpu.TextureEditorProvider
import slanglsp.editor.navigation.gpu.TextureFile
import slanglsp.editor.navigation.gpu.pipelinePopup
import slanglsp.gpu.runtime.selection
import slanglsp.editor.navigation.gpu.bindingPopup
import slanglsp.editor.navigation.gpu.bindingRows
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.chooseEvent
import slanglsp.editor.navigation.gpu.difference
import slanglsp.editor.navigation.gpu.history
import slanglsp.editor.navigation.gpu.imageRequest
import slanglsp.editor.navigation.gpu.inContext
import slanglsp.editor.navigation.gpu.previewTargets
import slanglsp.editor.navigation.gpu.PreviewInputs
import slanglsp.editor.navigation.gpu.replacementFor
import slanglsp.editor.navigation.gpu.sample
import slanglsp.editor.navigation.gpu.selectEvent
import slanglsp.editor.navigation.gpu.synchronizedRanges
import slanglsp.gpu.runtime.PreviewCompiler
import slanglsp.gpu.runtime.compilePreview
import slanglsp.gpu.runtime.debugBuild

@Tag("gpu")
@Tag("renderdoc")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
internal class LivePreviewTest {
    @Test
    fun savedVerifiedSourceRequestsAProbeAndRejectsStaleResults() = withExtendedCapture {
        val file = fragment.files.values.single { it.file.name == "fill.comp.slang" }.file
        val original = fragment.reviewSources.getValue(file.path)
        val edited = original.replace("settings.scale", "settings.scale * 3.0")
        val shader = fragment.frame.shaders.entries.single { it.value.stage == "Compute" }
        val module = shader.value.copy(binary = "e".repeat(64), sources = shader.value.sources.map {
            it.copy(digest = sourceDigest(edited))
        })
        val updated = fragment.frame.copy(shaders = fragment.frame.shaders + (shader.key to module))
        fun save(text: String) = runInEdtAndWait { runWriteAction { file.setBinaryContent(text.encodeToByteArray()) } }
        runBlocking(Dispatchers.IO) {
            val ready = CompletableDeferred<SourceProbe>()
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                SourceReload(fragment).observe({ true }) { if (it != null) ready.complete(it) }
            }
            try {
                val inputs = readAction { PreviewInputs(fragment.previewFiles) }
                assertTrue(readAction { inputs.current() })
                save(edited)
                assertFalse(readAction { inputs.current() })
                val probe = withTimeout(6.seconds) { ready.await() }
                assertTrue(probe.current())
                assertFalse(probe.matches(graph.capture))
                assertTrue(probe.matches(graph.capture.copy(analysis = updated)))
                save(original)
                assertFalse(probe.current())
            } finally {
                watcher.cancelAndJoin()
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PREVIEW_COMPILER", matches = ".+")
    fun compilesUnsavedIncludesFromTheOverlay() {
        val compiler = Path.of(System.getenv("SLANG_PREVIEW_COMPILER"))
        val root = compiler.parent
        val source = root.resolve("effects/test.slang").toString().replace('\\', '/')
        val shared = root.resolve("shared headers").toString().replace('\\', '/')
        val include = "$shared/value.slangh"
        val command = "@cmdline=-target spirv -I \"$shared\" -D MULTIPLIER=2 -profile spirv_1_5 -stage pixel -entry main"
        val shader = ShaderModule(binary = "a".repeat(64), stage = "Pixel", entry = "main",
            encoding = "SPIRV", compiler = "slangSPIRV", options = listOf(command))
        val inputs = mapOf(source to "", include to "")
        val build = checkNotNull(shader.debugBuild(source, inputs))
        assertEquals(listOf(shared), build.includeRoots)
        for (extra in listOf(" -o other.spv", " -I -target", " -I \"unfinished", " -entry other", " @args")) {
            assertEquals(null, shader.copy(options = listOf(command + extra)).debugBuild(source, inputs))
        }
        fun compile(value: Int, worker: PreviewCompiler? = null) = compilePreview(compiler, build, mapOf(
            source to "#include \"value.slangh\"\n[shader(\"fragment\")] float main():SV_Target {return VALUE*MULTIPLIER;}",
            include to "#define VALUE $value\n",
        ), worker)
        val host = runBlocking(Dispatchers.IO) { service<RenderDocRuntime>().installation().host }
        PreviewCompiler(host).use { worker ->
            val first = compile(1, worker)
            val pid = worker.pid
            val second = compile(2, worker)
            assertTrue(first != second)
            assertEquals(compile(2), second)
            if (java.nio.file.Files.isRegularFile(compiler.resolveSibling(System.mapLibraryName("slang-compiler")))) {
                assertEquals(checkNotNull(pid), worker.pid)
            }
        }
    }

    @Test
    fun editorEventsInspectCapturedRecordsAndTexturesWithoutAGraph() = withExtendedCapture(withBuild = true) {
        val fill = fragment.files.values.single { it.file.name == "fill.comp.slang" }
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        val selection = project.service<SelectedEvent>()
        lateinit var editor: Editor
        lateinit var buffer: CaptureChoice
        lateinit var texture: CaptureChoice
        lateinit var popup: JBPopup
        runInEdtAndWait {
            val document = checkNotNull(FileDocumentManager.getInstance().getDocument(fill.file))
            editor = EditorFactory.getInstance().createEditor(document, project)
        }
        try {
            runInEdtAndWait {
                val file = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
                chooseEvent(editor, captureChoices(file, fill.invocations.keys.single()))
                assertEquals(dispatch.id, selection.eventFor(fragment))
                assertTrue(selection.values(file).values.any { "0.25" in it })
                assertTrue(EventVision().computeForEditor(editor, file).isNotEmpty())
                buffer = captureChoices(file, file.text.indexOf("tiles;")).single()
                val events = buffer.history(0).map { it.event.id }
                assertTrue(events.containsAll(listOf(19L, 24L, 33L, 39L)), events.toString())
                val read = buffer.history(0).single { it.event.id == 24L }
                assertTrue("32–35" in checkNotNull(read.synchronizedRanges()))
                assertEquals(null, buffer.synchronizedRanges())
                popup = checkNotNull(bindingPopup(editor, listOf(buffer)))
            }
            try {
                awaitCaptureUi {
                    val file = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
                    val values = selection.values(file).values
                    "tiles[0]" in values && "= 0.25" in values
                }
                runInEdtAndWait {
                    renderPanel(popup.content, "records", 490, 345)
                    assertTrue(UIUtil.findComponentsOfType(popup.content, JTree::class.java).single().rowCount > 1)
                    val spinner = UIUtil.findComponentsOfType(popup.content, JSpinner::class.java)
                        .single()
                    assertTrue(spinner.isVisible)
                    spinner.value = 1L
                }
                awaitCaptureUi {
                    val file = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
                    val values = selection.values(file).values
                    "tiles[1]" in values && "tiles[0]" !in values && values.none { it.startsWith("[1] = ") }
                }
            } finally {
                runInEdtAndWait { Disposer.dispose(popup) }
            }
            runInEdtAndWait {
                val file = checkNotNull(PsiManager.getInstance(project).findFile(blend.file))
                val choices = captureChoices(file, blend.invocations.keys.single())
                val last = choices.last()
                val obsolete = selection.inspect(fragment, buffer.site)
                selectEvent(editor, last)
                obsolete(mapOf("scale" to "123"), null)
                assertEquals(last.site, choices.inContext(project).single().site)
                selection.measured(fragment, buffer.site, "stale")
                assertEquals(null, selection.timing(fragment, last.event.id))
                selection.measured(fragment, last.site, "time")
                assertEquals("time", selection.timing(fragment, last.event.id))
                texture = captureChoices(file, file.text.indexOf("light;")).inContext(project).single()
                popup = checkNotNull(bindingPopup(editor, listOf(texture)))
            }
            try {
                awaitCaptureUi { selection.thumbnail(fragment, texture.site) != null }
                runInEdtAndWait {
                    renderPanel(popup.content, "texture-popup", 490, 345)
                    selection.clearSelection()
                    assertEquals(null, selection.thumbnail(fragment, texture.site))
                    assertEquals(null, selection.eventFor(fragment))
                }
            } finally {
                runInEdtAndWait { Disposer.dispose(popup) }
            }
        } finally {
            runInEdtAndWait { EditorFactory.getInstance().releaseEditor(editor) }
        }
    }

    @Test
    fun textureEditorAndPipelineUseTheSelectedCapture() = withExtendedCapture(withBuild = true) {
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        lateinit var view: FileEditor
        lateinit var editor: Editor
        lateinit var popup: JBPopup
        runInEdtAndWait {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(blend.file))
            val choice = captureChoices(file, file.text.indexOf("light;")).last()
            val tab = TextureFile("light", fragment.selection(choice.site))
            view = TextureEditorProvider().createEditor(project, tab)
            editor = EditorFactory.getInstance().createEditor(checkNotNull(FileDocumentManager.getInstance().getDocument(blend.file)), project)
            popup = checkNotNull(pipelinePopup(editor, choice))
        }
        try {
            awaitCaptureUi {
                UIUtil.findComponentsOfType(view.component, TextureCanvas::class.java).single().view != null &&
                    UIUtil.findComponentsOfType(popup.content, JTree::class.java).single().rowCount > 0
            }
            runInEdtAndWait {
                val properties = UIUtil.findComponentsOfType(popup.content, JTree::class.java).single()
                // Metal's collapsed icon requires a component, while the platform tree painter passes null.
                for (row in properties.rowCount - 1 downTo 0) properties.expandRow(row)
                renderPanel(popup.content, "pipeline", 640, 400)
                renderPanel(view.component, "texture-fit", 660, 480)
                val canvas = UIUtil.findComponentsOfType(view.component, TextureCanvas::class.java).single()
                val center = checkNotNull(canvas.pixelAt(java.awt.Point(canvas.width / 2, canvas.height / 2)))
                assertTrue(center.x in 127..128 && center.y in 127..128)
                assertEquals(null, canvas.pixelAt(java.awt.Point(0, 0)))
                UIUtil.findComponentsOfType(view.component, JButton::class.java)
                    .single { it.text == message("vision.pick") }.doClick()
            }
            awaitCaptureUi {
                UIUtil.findComponentsOfType(view.component, JLabel::class.java).any {
                    it.text.orEmpty().contains("  ") && it.text.orEmpty().any(Char::isDigit)
                }
            }
            runInEdtAndWait {
                UIUtil.findComponentsOfType(view.component, JButton::class.java)
                    .single { it.text == message("vision.pixelHistory") }.doClick()
            }
            awaitCaptureUi {
                UIUtil.findComponentsOfType(view.component, javax.swing.JTable::class.java).single().rowCount > 0
            }
            runInEdtAndWait {
                renderPanel(view.component, "pixel-history", 800, 600)
                val zoom = UIUtil.findComponentsOfType(view.component, ComboBox::class.java)
                    .single { it.accessibleContext.accessibleName == message("vision.zoom") }
                zoom.selectedIndex = 1
            }
            awaitCaptureUi {
                UIUtil.findComponentsOfType(view.component, TextureCanvas::class.java).single().view?.texels != null
            }
            runInEdtAndWait {
                val canvas = UIUtil.findComponentsOfType(view.component, TextureCanvas::class.java).single()
                val tile = checkNotNull(canvas.view)
                val zoom = UIUtil.findComponentsOfType(view.component, ComboBox::class.java)
                    .single { it.accessibleContext.accessibleName == message("vision.zoom") }
                zoom.selectedIndex = 2
                assertTrue(canvas.view === tile)
                assertEquals(512, canvas.preferredSize.width)
                renderPanel(view.component, "texture-zoom", 430, 350)
            }
        } finally {
            runInEdtAndWait {
                Disposer.dispose(popup)
                Disposer.dispose(view)
                EditorFactory.getInstance().releaseEditor(editor)
            }
        }
    }

    @Test
    fun visionUsesVerifiedEventsAndDescriptors() = withExtendedCapture(withBuild = true) {
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        val fill = fragment.files.values.single { it.file.name == "fill.comp.slang" }
        lateinit var buffer: CaptureChoice
        lateinit var dialog: LivePreview
        lateinit var editor: Editor
        runInEdtAndWait {
            val factory = EditorFactory.getInstance()
            editor = factory.createEditor(checkNotNull(FileDocumentManager.getInstance().getDocument(blend.file)), project)
        }
        try {
            runInEdtAndWait {
                val file = checkNotNull(PsiManager.getInstance(project).findFile(blend.file))
                val hints = EventVision().computeForEditor(editor, file)
                assertTrue(hints.size >= 2)
                assertEquals(hints.size, hints.map { it.first }.distinct().size)
                assertEquals(1, PreviewVision().computeForEditor(editor, file).size)
                val offset = blend.invocations.keys.single()
                val choices = captureChoices(file, offset)
                val first = choices.first()
                assertEquals(3, first.bindingRows().size)
                val pages = List(129) { CaptureChoice(first.fragment, first.site) }
                val paged = checkNotNull(bindingPopup(editor, pages))
                try {
                    val picker = UIUtil.findComponentsOfType(paged.content, ComboBox::class.java).single()
                    val buttons = UIUtil.findComponentsOfType(paged.content, JButton::class.java)
                    val next = buttons.single { it.text == message("vision.next") }
                    val previous = buttons.single { it.text == message("vision.previous") }
                    assertEquals(64, picker.itemCount)
                    assertFalse(previous.isEnabled)
                    next.doClick(0)
                    assertTrue(picker.selectedItem === pages[64])
                    next.doClick(0)
                    assertEquals(1, picker.itemCount)
                    assertTrue(picker.selectedItem === pages.last())
                    assertFalse(next.isEnabled)
                    previous.doClick(0)
                    assertTrue(picker.selectedItem === pages[64])
                } finally {
                    Disposer.dispose(paged)
                }
                for (theme in Islands.entries) theme.withColors {
                    val duplicate = CaptureChoice(first.fragment, first.site)
                    val popup = checkNotNull(bindingPopup(editor, listOf(first, duplicate)))
                    try {
                        val picker = UIUtil.findComponentsOfType(
                            popup.content, ComboBox::class.java,
                        ).single()
                        picker.selectedIndex = 1
                        assertTrue(picker.selectedItem === duplicate)
                        renderPanel(popup.content, "bindings-${theme.name}", 720, 410)
                    } finally {
                        Disposer.dispose(popup)
                    }
                }
                val producer = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
                buffer = captureChoices(producer, producer.text.indexOf("tiles;")).single()
                dialog = LivePreview(project, editor, previewTargets(choices, blend.file.path, offset))
            }
            try {
                awaitCaptureUi {
                    UIUtil.findComponentsOfType(dialog.panel, JLabel::class.java)
                        .any { (it.icon?.iconWidth ?: 0) >= 128 }
                }
                runInEdtAndWait {
                    renderPanel(dialog.panel, "live-preview", 720, 510)
                    val controls = UIUtil.findComponentsOfType(
                        dialog.panel, ComboBox::class.java,
                    )
                    val output = controls.single { it.selectedItem is PreviewTarget }
                    val comparison = controls.single { it.selectedItem is String }
                    val live = UIUtil.findComponentsOfType(
                        dialog.panel, JBCheckBox::class.java,
                    ).single()
                    live.doClick()
                    val displayed = UIUtil.findComponentsOfType(dialog.panel, JLabel::class.java)
                        .single { (it.icon?.iconWidth ?: 0) >= 128 }
                    assertTrue(output.itemCount > 1)
                    output.selectedIndex = 1
                    assertEquals(null, displayed.icon, "A frozen preview must clear the previous target immediately")
                    comparison.selectedIndex = 2
                }
                awaitCaptureUi {
                    UIUtil.findComponentsOfType(dialog.panel, JLabel::class.java)
                        .any { (it.icon?.iconWidth ?: 0) >= 128 }
                }
            } finally {
                runInEdtAndWait { dialog.doCancelAction() }
            }
        } finally {
            runInEdtAndWait { EditorFactory.getInstance().releaseEditor(editor) }
        }
        val text = runBlocking(Dispatchers.IO) { buffer.sample(project) }
        assertTrue("scale" in text && "0.25" in text, text)
        val binary = fragment.frame.shaders.values.single { it.stage == "Compute" }.binary
        assertTrue(graph.capture.containsShaders(setOf(binary)))
        assertFalse(graph.capture.containsShaders(setOf(binary, "0".repeat(64))))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PREVIEW_COMPILER", matches = ".+")
    fun computeReplacementChangesTheRecordAndRejectsLayoutChanges() = withExtendedCapture {
        val fill = fragment.files.values.single { it.file.name == "fill.comp.slang" }
        val source = fragment.reviewSources.getValue(fill.file.path)
        val choice = runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
            captureChoices(file, fill.invocations.keys.single()).single()
        }
        val buffer = choice.at(choice.event.accesses.indexOfFirst { it.evidence == "CS_RWResource" })
        val shader = fragment.frame.shaders.getValue(checkNotNull(buffer.access).shader)
        val targets = previewTargets(listOf(choice), fill.file.path, fill.invocations.keys.single())
        val build = targets.first().build
        assertEquals(shader.binary, build.binary)
        val compiler = Path.of(System.getenv("SLANG_PREVIEW_COMPILER"))
        runBlocking(Dispatchers.IO) {
            val selected = targets.single { it.output.site == buffer.site }
            val replacement = checkNotNull(fragment.replacementFor(selected))
            assertEquals(selected.choice.site, replacement.choice.site)
            assertEquals(selected.output.site, replacement.output.site)
            val binding = checkNotNull(selected.binding)
            val ambiguous = fragment.copy(outputsByBinding = mapOf(binding to listOf(buffer.site, buffer.site)))
            assertEquals(null, ambiguous.replacementFor(selected))
            assertEquals(null, fragment.copy(outputsByBinding = emptyMap()).replacementFor(selected))
            fun change(text: String) = ShaderReplacement(choice.event.id, shader.stage, shader.binary,
                compilePreview(compiler, build, text))
            val before = buffer.sample(project)
            val modified = change(source.replace("settings.scale", "settings.scale * 3.0"))
            val edited = buffer.sample(project, modified)
            assertTrue("0.75" in edited, edited)
            assertEquals(before, buffer.sample(project))
            val incompatible = change(source.replace("binding(2, 2)", "binding(4, 2)"))
            val failure = runCatching { buffer.sample(project, incompatible) }.exceptionOrNull()
            assertEquals(Failure.UNSUPPORTED, (failure as RenderDocException).reason)
            assertEquals(before, buffer.sample(project))
            val draw = targets.first { it.output.event.id == 24L }
            val pixel = checkNotNull(draw.downstream)
            val text = fragment.reviewSources.getValue(pixel.source).replace("tile.tint * tile.scale", "tile.tint * tile.scale * 0.2")
            val second = ShaderReplacement(24, "Pixel", pixel.binary, compilePreview(compiler, pixel, text))
            val request = draw.output.imageRequest(false)
            suspend fun color(replacement: ShaderReplacement?): Int {
                val result = project.service<TexturePreviews>().preview(path, fragment.digest,
                    RenderDocOperation.Images(listOf(request), replacement)).single()
                val image = checkNotNull(result.image)
                return image.getRGB(image.width / 2, image.height / 2)
            }
            val original = color(null)
            val compute = color(modified)
            val both = color(modified.copy(additional = listOf(second)))
            assertEquals(3, setOf(original, compute, both).size)
            assertEquals(original, color(null))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PREVIEW_COMPILER", matches = ".+")
    fun rapidUnsavedEditsUpdatePreviewOnceAndResetRestoresBaseline() = withExtendedCapture(
        withBuild = true, compiler = System.getenv("SLANG_PREVIEW_COMPILER"),
    ) {
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        val original = fragment.reviewSources.getValue(blend.file.path)
        val factory = EditorFactory.getInstance()
        lateinit var editor: Editor
        lateinit var dialog: LivePreview
        runInEdtAndWait {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(blend.file))
            val offset = blend.invocations.keys.single()
            val target = previewTargets(captureChoices(file, offset), blend.file.path, offset).single { it.choice.event.id == 39L }
            editor = factory.createEditor(checkNotNull(FileDocumentManager.getInstance().getDocument(blend.file)), project)
            dialog = LivePreview(project, editor, listOf(target))
        }
        fun pixel(): Int? {
            val label = UIUtil.findComponentsOfType(dialog.panel, JLabel::class.java)
                .singleOrNull { (it.icon?.iconWidth ?: 0) >= 128 } ?: return null
            val image = (label.icon as? ImageIcon)?.image as? BufferedImage ?: return null
            return image.getRGB(image.width / 2, image.height / 2)
        }
        try {
            awaitCaptureUi { pixel() != null }
            val runtime = service<RenderDocRuntime>()
            val requests = runtime.requestCount
            var baseline = 0
            runInEdtAndWait {
                baseline = checkNotNull(pixel())
                WriteCommandAction.runWriteCommandAction(project) {
                    for (factor in listOf("0.1", "0.4", "0.93")) {
                        val text = original.replace("tile.tint * tile.scale", "tile.tint * $factor")
                        editor.document.replaceString(0, editor.document.textLength, text)
                    }
                }
                assertEquals(requests, runtime.requestCount)
            }
            awaitCaptureUi { pixel()?.let { it != baseline } == true }
            assertEquals(requests + 1, runtime.requestCount)
            runInEdtAndWait {
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(editor.document))
                UIUtil.findComponentsOfType(dialog.panel, JButton::class.java)
                    .single { it.text == message("vision.reset") }.doClick()
            }
            awaitCaptureUi { pixel() == baseline }
            assertEquals(requests + 1, runtime.requestCount)
        } finally {
            runInEdtAndWait {
                dialog.doCancelAction()
                WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.replaceString(0, editor.document.textLength, original)
                }
                factory.releaseEditor(editor)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PREVIEW_COMPILER", matches = ".+")
    fun modifiedOutputIsIsolatedAndRestored() = withExtendedCapture(withBuild = true) {
        val blend = fragment.files.values.single { it.file.name == "blend.frag.slang" }
        val target = runReadActionBlocking {
            val file = checkNotNull(PsiManager.getInstance(project).findFile(blend.file))
            val offset = blend.invocations.keys.single()
            previewTargets(captureChoices(file, offset), blend.file.path, offset).single { it.choice.event.id == 39L }
        }
        val text = fragment.reviewSources.getValue(blend.file.path).replace("tile.tint * tile.scale", "tile.tint * 0.93")
        val compiler = Path.of(System.getenv("SLANG_PREVIEW_COMPILER"))
        runBlocking(Dispatchers.IO) {
            val code = compilePreview(compiler, target.build, text)
            val replacement = ShaderReplacement(39, target.stage, target.build.binary, code)
            val request = target.output.imageRequest(false)
            suspend fun load(change: ShaderReplacement?) = checkNotNull(project.service<TexturePreviews>()
                .preview(path, fragment.digest, RenderDocOperation.Images(listOf(request), change)).single().image)
            val first = load(null)
            val modified = load(replacement)
            val restored = load(null)
            val diff = difference(first, modified)
            val x = first.width / 2
            val y = first.height / 2
            assertTrue(diff.getRGB(x, y) and 0xffffff != 0)
            assertEquals(first.getRGB(x, y), restored.getRGB(x, y))
        }
    }
}
