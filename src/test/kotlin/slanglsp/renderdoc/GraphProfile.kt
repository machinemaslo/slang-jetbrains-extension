package slanglsp.renderdoc

import com.google.gson.Gson
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.testFramework.runInEdtAndWait
import com.sun.management.ThreadMXBean
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JPanel
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import slanglsp.editor.rendergraph.GraphCanvas
import slanglsp.editor.rendergraph.GraphPreviews
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.editor.rendergraph.ImagePanel
import slanglsp.gpu.graph.NodeId

private fun report(label: String, times: List<Long>) {
    val sorted = times.sorted()
    fun percentile(p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
    println("GraphProfile $label n=${times.size} p50=${percentile(50)} p95=${percentile(95)} ns")
}

/** Opt-in benchmark on the real fixture, using the same snapshot and replay boundary as the editor. */
internal fun profileGraph(project: Project, path: String, capture: CaptureMetadata, scene: GraphScene, temp: Path) {
    val frame = capture.analysis
    val digest = capture.sha256
    val runtime = service<RenderDocRuntime>()
    val installation = runBlocking { runtime.installation() }
    val revision = captureRevision(Path.of(path))
    val source = project.service<TexturePreviews>()
    val cache = service<PreviewCache>().store
    val interpreter = installation.host.executable
    println("GraphProfile sha256=$digest events=${frame.events.size} resources=${frame.resources.size} " +
        "cards=${scene.cards.size} edges=${scene.paths.size} layout=${scene.layout.width}x${scene.layout.height} " +
        "IDE=${ApplicationInfo.getInstance().build} java=${Runtime.version()} RenderDoc=${frame.renderDoc} " +
        "GPU=${installation.localGpus} driver=${capture.replayDriver} worker=$interpreter")
    val width = 2560
    val height = 1800
    val raster = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    lateinit var canvas: GraphCanvas
    lateinit var visible: List<NodeId.Version>
    runInEdtAndWait {
        canvas = GraphCanvas(scene, {}, { _, _ -> }, {})
        canvas.setSize(width, height)
        JPanel(null).apply {
            add(canvas)
            addNotify()
        }
    }
    try {
        runInEdtAndWait {
            canvas.actualSize()
            canvas.zoom(0.8)
            visible = canvas.visibleTextures()
        }
        val requests = visible.map { scene.inspections.cards.getValue(it).request }.distinct()
        check(requests.size in 2..IMAGE_BATCH)
        println("GraphProfile viewport=${width}x$height zoom=80% visible=${visible.size} " +
            "positions=${requests.map { it.event to it.before }.distinct().size}")
        println("GraphProfile requests=${Gson().toJson(requests)}")
        val chosen = requests.first().copy(large = true)
        fun paint() {
            val graphics = raster.createGraphics()
            try {
                canvas.paint(graphics)
            } finally {
                graphics.dispose()
            }
        }
        runBlocking(Dispatchers.IO) {
            val cold = mutableListOf<Long>()
            val selected = mutableListOf<Long>()
            val batch = mutableListOf<Long>()
            val serial = mutableListOf<Long>()
            val warm = mutableListOf<Long>()
            val warmSelection = mutableListOf<Long>()
            val cancel = mutableListOf<Long>()
            val firstPaint = mutableListOf<Long>()
            val warmPaint = mutableListOf<Long>()
            fun verify(images: List<Preview>) = check(images.all { it.image != null })
            suspend fun render(items: List<ImageRequest>) {
                verify(runtime.inspectResource(revision, installation, RenderDocOperation.Images(items), project) {
                    !project.isDisposed
                })
            }
            suspend fun scheduledPaint(): Long = withContext(Dispatchers.EDT) {
                canvas.previews.clear()
                val scheduler = GraphPreviews(source, path, scene, canvas, ImagePanel())
                val start = System.nanoTime()
                val work = launch { scheduler.observe() }
                try {
                    withTimeout(45.seconds) {
                        while (canvas.previews.isEmpty()) delay(2.milliseconds)
                    }
                    verify(canvas.previews.values.toList())
                    paint()
                    System.nanoTime() - start
                } finally {
                    work.cancelAndJoin()
                }
            }
            val fresh = mutableListOf<Long>()
            val freshPaint = mutableListOf<Long>()
            val pipeline = RenderDocOperation.Detail(
                ReplayQuery(QueryKind.PIPELINE, event = frame.events.first { it.shaders.isNotEmpty() }.id),
            )
            val separatePipeline = mutableListOf<Long>()
            val reusedPipeline = mutableListOf<Long>()
            val first = mutableListOf<ReplayTiming>()
            val repeated = mutableListOf<ReplayTiming>()
            repeat(11) { round ->
                runtime.closeSession()
                cache.clear(digest)
                freshPaint += scheduledPaint()
                runtime.closeSession()
                lateinit var reference: ReplayData
                separatePipeline += measureNanoTime {
                    reference = RenderDocWorker.request(installation.host, pipeline, Path.of(path))
                }
                check(reference.properties.isNotEmpty())
                fresh += measureNanoTime { render(requests) }
                first += checkNotNull(runtime.lastTiming)
                cache.clear(digest)
                firstPaint += scheduledPaint()
                warmPaint += scheduledPaint()
                cache.clear(digest)
                cold += measureNanoTime {
                    val previews = source.load(path, digest, requests)
                    verify(previews.values.toList())
                    runInEdtAndWait {
                        for (id in visible) {
                            canvas.showPreview(id, previews.getValue(scene.inspections.cards.getValue(id).request))
                        }
                        paint()
                    }
                }
                selected += measureNanoTime { verify(source.load(path, digest, listOf(chosen)).values.toList()) }
                reusedPipeline += measureNanoTime {
                    val result = runtime.inspectResource(revision, installation, pipeline, project) { !project.isDisposed }
                    check(result.properties == reference.properties)
                    check(result.groups == reference.groups && result.threads == reference.threads)
                }
                repeat(10) {
                    warm += measureNanoTime { verify(source.load(path, digest, requests).values.toList()) }
                    warmSelection += measureNanoTime { verify(source.load(path, digest, listOf(chosen)).values.toList()) }
                    cache.load(digest, "${installation.version}:${installation.host}:${installation.localGpus}",
                        requests, false) { error("Unexpected worker on warm cache hit") }
                }
                if (round % 2 == 0) {
                    batch += measureNanoTime { render(requests) }
                    repeated += checkNotNull(runtime.lastTiming)
                }
                serial += measureNanoTime { requests.forEach { render(listOf(it)) } }
                if (round % 2 != 0) {
                    batch += measureNanoTime { render(requests) }
                    repeated += checkNotNull(runtime.lastTiming)
                }
                runtime.closeSession()
                val job = launch { render(requests) }
                withTimeout(5.seconds) {
                    while (ProcessHandle.current().children().use { children ->
                            children.noneMatch { it.info().commandLine().orElse(null).orEmpty().contains("slang-renderdoc-") }
                        }) {
                        check(job.isActive)
                        delay(2.milliseconds)
                    }
                }
                cancel += measureNanoTime { job.cancelAndJoin() }
            }
            report("fresh-process-batch", fresh)
            report("fresh-process-paint", freshPaint)
            report("separate-pipeline", separatePipeline)
            report("reused-pipeline", reusedPipeline)
            report("startup", first.map { it.startup })
            report("init", first.map { it.initialization })
            report("file", first.map { it.file })
            report("open", first.map { it.open })
            report("fresh-seek", first.map { it.seek })
            report("fresh-readback", first.map { it.readback })
            check(repeated.all { it.open == 0L && it.startup == 0L && it.file == 0L })
            report("reused-seek", repeated.map { it.seek })
            report("reused-readback", repeated.map { it.readback })
            report("cold-to-paint first=${cold.first()}", cold)
            report("scheduled-cold first=${firstPaint.first()}", firstPaint)
            report("scheduled-warm", warmPaint)
            report("selected", selected)
            report("batch", batch)
            report("serial", serial)
            report("warm", warm)
            report("selected-warm", warmSelection)
            report("cancel", cancel)
            val previews = source.load(path, digest, requests)
            val files = previews.values.mapIndexed { i, image ->
                temp.resolve("$i.rgb").also { image.writeThumbnail(it) }
            }
            val pixels = previews.values.sumOf { checkNotNull(it.image).let { image -> image.width * image.height } }
            println("GraphProfile pixels=$pixels bytes=${files.sumOf(Files::size)} decodedBytes=${4 * pixels}")
            repeat(10) { files.forEach { readPreview(it, false) } }
            report("read-decode", List(101) { measureNanoTime { files.forEach { readPreview(it, false) } } })
            report("raw-read", List(101) { measureNanoTime { files.forEach { Files.readAllBytes(it) } } })
        }
        runInEdtAndWait {
            fun mouse(type: Int, x: Int) = MouseEvent(canvas, type, 0L, 0, x, 20, x, 20, 1, false, MouseEvent.BUTTON2)
            canvas.dispatchEvent(mouse(MouseEvent.MOUSE_PRESSED, 20))
            val drag = List(2) { mouse(MouseEvent.MOUSE_DRAGGED, 20 + 4 * it) }
            val pan = mutableListOf<Long>()
            val paints = mutableListOf<Long>()
            val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
            repeat(40) { paint() }
            val start = threads.currentThreadAllocatedBytes
            repeat(201) {
                pan += measureNanoTime { canvas.dispatchEvent(drag[it % 2]) }
                paints += measureNanoTime { paint() }
            }
            println("GraphProfile allocatedPerPanAndPaint=${(threads.currentThreadAllocatedBytes - start) / 201}")
            report("pan", pan)
            report("paint", paints)
            report("pan+paint", pan.indices.map { pan[it] + paints[it] })
        }
    } finally {
        runInEdtAndWait { canvas.parent.removeNotify() }
    }
}
