package slanglsp.renderdoc

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.testFramework.runInEdtAndWait
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.gpu.EventVision
import slanglsp.editor.navigation.gpu.ResourceMarkers
import slanglsp.editor.navigation.gpu.bindingPopup
import slanglsp.editor.navigation.gpu.bindingRows
import slanglsp.editor.navigation.gpu.captureChoices
import slanglsp.editor.navigation.gpu.previewTargets
import slanglsp.editor.navigation.gpu.sample
import slanglsp.editor.navigation.gpu.verifiedTargets
import slanglsp.gpu.connections.query.ResourceLinks
import slanglsp.gpu.runtime.CaptureGraph
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.compilePreview

@Tag("gpuValidation")
internal class GpuEditorValidationTest {
    @Test
    @Tag("gpuIdePerformanceTest")
    fun editorLatencyAndEditInvalidation(@TempDir temp: Path) = withDiscoveredCapture(temp) {
        val links = project.service<ResourceLinks>()
        checkNotNull(NativeServerSupport.awaitResult { links.indexForTests.scans.takeIf { it > 0 } })
        val factory = EditorFactory.getInstance()
        val vision = EventVision()
        val markers = ResourceMarkers()
        metric("ide", "build" to ApplicationInfo.getInstance().build.asString())
        runInEdtAndWait {
            val doc = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(target))
            val editor = factory.createEditor(doc, project)
            try {
                val offset = target.text.indexOf("gDirectTexture")
                val leaf = checkNotNull(target.findElementAt(offset))
                val choice = captureChoices(target, offset).single()
                fun measure(label: String, budget: Long, block: () -> Unit) {
                    repeat(20) { block() }
                    val times = LongArray(101) { measureNanoTime(block) }
                    timings(label, times, budget, checkStalls = true)
                }
                measure("cachedLookup", 10_000) { check(links.targets(target).getValue(offset).size == 1) }
                measure("gutter", 5_000_000) {
                    val result = mutableListOf<LineMarkerInfo<*>>()
                    markers.collectSlowLineMarkers(listOf(leaf), result)
                    check(result.isEmpty())
                }
                measure("codeVision", 5_000_000) { check(vision.computeForEditor(editor, target).isNotEmpty()) }
                measure("bindingPreparation", 10_000_000) { check(choice.bindingRows().isNotEmpty()) }
                measure("navigation", 20_000_000) { check(verifiedTargets(leaf).size == 1) }
            } finally {
                factory.releaseEditor(editor)
            }
        }
        val registry = project.service<CaptureRegistry>()
        val index = project.service<RuntimeIndex>()
        fun commands(): Pair<LongArray, LongArray> {
            val insert = LongArray(101)
            val total = LongArray(101)
            for (i in -20 until insert.size) {
                runInEdtAndWait {
                    val doc = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(source))
                    val elapsed = measureNanoTime {
                        WriteCommandAction.runWriteCommandAction(project) {
                            val time = measureNanoTime { doc.insertString(0, " ") }
                            if (i >= 0) insert[i] = time
                            doc.deleteString(0, 1)
                        }
                    }
                    if (i >= 0) total[i] = elapsed
                }
            }
            return insert to total
        }
        registry.enable(path, false)
        awaitCaptureUi { path !in index.snapshot.fragments && index.settled }
        val (baseline, baselineCommands) = commands()
        registry.enable(path, true)
        val active = project.awaitCapture(path)
        check(active.verifiedCount > 0)
        val replay = service<RenderDocRuntime>()
        val inventory = project.service<CaptureGraph>().inventory
        val requests = replay.requestCount
        val starts = Compiler.processStarts
        val scans = inventory.discoveries
        val (insert, total) = commands()
        val restored = project.awaitCapture(path)
        check(restored.versions.history === active.versions.history && restored.verifiedCount == fragment.verifiedCount)
        check(replay.requestCount == requests && Compiler.processStarts == starts && inventory.discoveries == scans)
        timings("baselineCommand", baselineCommands, 100_000_000, checkStalls = true)
        timings("editAndRestoreCommand", total, 100_000_000, checkStalls = true)
        val control = timings("baselineInsert", baseline, 100_000_000)
        val measured = timings("captureInsert", insert, 100_000_000)
        metric("typingOverhead", "p95DeltaNs" to measured - control, "budgetNs" to 1_000_000)
        check(measured - control <= 1_000_000) { "Capture indexing added over 1 ms to p95 insert latency" }
    }

    @Test
    @Tag("gpuSoakTest")
    fun repeatProjectEditsPopupDisposalAndReplay(@TempDir temp: Path) {
        val duration = (System.getenv("SLANG_GPU_SOAK_SECONDS") ?: "30").toLong().also {
            require(it in 1..86_400)
        }.seconds
        val compiler = System.getenv("SLANG_PREVIEW_COMPILER")?.let { Path.of(it) }
        val start = TimeSource.Monotonic.markNow()
        var projects = 0
        var edits = 0
        var replacements = 0
        var popups = 0
        val samples = mutableListOf<Footprint>()
        var next = 0.seconds
        do {
            val root = Files.createTempDirectory(temp, "session")
            try {
                withDiscoveredCapture(root) {
                    val index = project.service<RuntimeIndex>()
                    repeat(10) {
                        runInEdtAndWait {
                            val doc = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(source))
                            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "// edit\n") }
                            check(index.file(target.virtualFile.path)?.links.isNullOrEmpty())
                        }
                        check(project.awaitCapture(path).verifiedCount == 0)
                        runInEdtAndWait {
                            val doc = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(source))
                            WriteCommandAction.runWriteCommandAction(project) { doc.deleteString(0, 8) }
                        }
                        val restored = project.awaitCapture(path)
                        check(restored.versions.history === graph.history && restored.verifiedCount > 0)
                        edits++
                    }
                    check(loadImages().isNotEmpty())
                    runInEdtAndWait {
                        val factory = EditorFactory.getInstance()
                        val doc = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(target))
                        val editor = factory.createEditor(doc, project)
                        try {
                            repeat(20) {
                                openAndDispose(editor)
                                popups++
                            }
                        } finally {
                            factory.releaseEditor(editor)
                        }
                    }
                }
            } finally {
                root.toFile().deleteRecursively()
            }
            projects++
            if (compiler != null) {
                replacements += replacementBatch(compiler)
                projects++
            }
            if (start.elapsedNow() >= next) {
                samples.add(footprint(start.elapsedNow().inWholeMilliseconds))
                next = start.elapsedNow() + 60.seconds
                if (samples.size >= 12) checkGrowth(samples)
            }
        } while (start.elapsedNow() < duration)
        metric("soak", "elapsedMs" to start.elapsedNow().inWholeMilliseconds, "projects" to projects,
            "editRestoreCycles" to edits, "popups" to popups, "replacements" to replacements,
            "samples" to samples.size, "growthChecked" to (samples.size >= 12))
    }

    private fun DiscoveredCapture.openAndDispose(editor: Editor) {
        val choices = captureChoices(target, target.text.indexOf("gDirectTexture"))
        val popup = checkNotNull(bindingPopup(editor, choices))
        Disposer.dispose(popup)
        check(popup.isDisposed)
    }

    private fun replacementBatch(compiler: Path): Int {
        val count = 5
        withExtendedCapture {
            val fill = fragment.files.values.single { it.file.name == "fill.comp.slang" }
            val offset = fill.invocations.keys.single()
            val choice = runReadActionBlocking {
                val file = checkNotNull(PsiManager.getInstance(project).findFile(fill.file))
                captureChoices(file, offset).single()
            }
            val buffer = choice.at(choice.event.accesses.indexOfFirst { it.evidence == "CS_RWResource" })
            val shader = fragment.frame.shaders.getValue(checkNotNull(buffer.access).shader)
            val recipe = previewTargets(listOf(choice), fill.file.path, offset).first().build
            val changed = fragment.reviewSources.getValue(fill.file.path).replace("settings.scale", "settings.scale * 3.0")
            runBlocking(Dispatchers.IO) {
                val change = ShaderReplacement(choice.event.id, shader.stage, shader.binary, compilePreview(compiler, recipe, changed))
                val before = buffer.sample(project)
                repeat(count) {
                    check("0.75" in buffer.sample(project, change))
                    check(buffer.sample(project) == before)
                }
            }
        }
        return count
    }
}

private class Footprint(val heap: Long, val threads: Int, val descriptors: Long?, val children: Long)

private fun footprint(elapsed: Long): Footprint {
    System.gc()
    val os = ManagementFactory.getOperatingSystemMXBean()
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
    val threads = ManagementFactory.getThreadMXBean().threadCount
    val descriptors = (os as? com.sun.management.UnixOperatingSystemMXBean)?.openFileDescriptorCount
    val children = ProcessHandle.current().descendants().use { it.count() }
    val rss = Path.of("/proc/self/status").takeIf { Files.isRegularFile(it) }?.let { path ->
        Files.readAllLines(path).firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')?.trim()
    }
    metric("footprint", "elapsedMs" to elapsed, "heapBytes" to heap, "threads" to threads,
        "descriptors" to descriptors, "children" to children, "rss" to rss,
        "cpuNs" to (os as? com.sun.management.OperatingSystemMXBean)?.processCpuTime)
    return Footprint(heap, threads, descriptors, children)
}

private fun checkGrowth(samples: List<Footprint>) {
    fun growth(value: (Footprint) -> Long): Long {
        fun median(batch: List<Footprint>) = batch.map(value).sorted()[2]
        return median(samples.takeLast(5)) - median(samples.subList(2, 7))
    }
    check(growth { it.heap } <= 128L * 1024 * 1024) { "Retained heap grew by over 128 MiB" }
    check(growth { it.threads.toLong() } <= 16) { "Thread count grew by over 16" }
    check(growth { it.children } <= 2) { "Child process count grew by over two" }
    if (samples.all { it.descriptors != null }) check(growth { checkNotNull(it.descriptors) } <= 32) {
        "Descriptor count grew by over 32"
    }
}
