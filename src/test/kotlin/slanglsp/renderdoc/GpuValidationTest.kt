package slanglsp.renderdoc

import com.intellij.openapi.components.service
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.capture.CaptureEffect
import slanglsp.gpu.capture.CaptureEvent
import slanglsp.gpu.capture.CaptureReason
import slanglsp.gpu.capture.CaptureRetention
import slanglsp.gpu.capture.CaptureState
import slanglsp.gpu.capture.reduce
import slanglsp.gpu.connections.ResourceFixture
import slanglsp.gpu.runtime.CaptureHistory
import slanglsp.gpu.runtime.CaptureQueries
import slanglsp.gpu.runtime.ResourceVersions
import slanglsp.gpu.runtime.RuntimeSnapshot
import slanglsp.gpu.runtime.RuntimeSource
import slanglsp.gpu.runtime.ShaderSource
import slanglsp.gpu.runtime.ShaderWorkspace
import slanglsp.gpu.runtime.runtimeFragment

private enum class Tier(val files: Int, val events: Int, val resources: Int, val captures: Int) {
    SMALL(100, 1_000, 100, 1),
    MEDIUM(1_000, 10_000, 1_000, 3),
    LARGE(10_000, 100_000, 10_000, 5),
    EXTREME(100_000, 1_000_000, 100_000, 10),
}

private val tier get() = Tier.valueOf((System.getenv("SLANG_GPU_TIER") ?: "small").uppercase())

private fun metadata(frame: FrameAnalysis) = CaptureMetadata(
    CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "synthetic", null, null, null, null,
    false, 1, null, frame.events.size.toLong(), 0, emptySet(), true, frame,
)

@Tag("gpuValidation")
internal class GpuValidationTest : ResourceFixture() {
    @Test
    @Tag("gpuScaleTest")
    fun mergedNavigationPreservesEveryCaptureAndDestination() {
        val load = tier
        val destinations = minOf(load.files, 512)
        val output = LightVirtualFile("draw.slang", producer)
        val inputs = List(destinations) { LightVirtualFile("post$it.slang", "$consumer\n// variant $it") }
        val sources = (inputs + output).associate { file ->
            file.path to RuntimeSource(file, ShaderSource(file.path, file.content.toString()))
        }
        val workspace = ShaderWorkspace(emptyMap(), "config", prepared = sources.values.map { it.source })
        fun debug(file: LightVirtualFile) = listOf(DebugSource(file.path, sources.getValue(file.path).source.digest))
        val modules = inputs.associate { file ->
            file.path to ShaderModule(
                stage = "Pixel", entry = "post", sources = debug(file),
                bindings = listOf(Binding("read", "bloom", 2, 1)),
            )
        } + ("writer" to ShaderModule(
            stage = "Pixel", entry = "draw", sources = debug(output),
            outputs = listOf(Signature(slot = 1, system = "ColorOutput")),
        ))
        val region = Region(mips = 1, layers = 1)
        val write = ResourceAccess("image", AccessMode.WRITE, "ColorTarget", shader = "writer", region = region, slot = 1)
        val events = List(destinations * 4 + 1) { index ->
            val access = if (index == 0) write else ResourceAccess(
                "image", AccessMode.READ, "PS_Resource", shader = inputs[index % destinations].path,
                region = region, slot = 1, space = 2,
            )
            FrameEvent(index + 1L, accesses = listOf(access), shaders = listOf(access.shader))
        }
        val frame = FrameAnalysis(shaders = modules, events = events, resources = listOf(GpuResource("image", "Texture")))
        val captures = (1..load.captures).associate { id ->
            val versions = ResourceVersions(metadata(frame).copy(sha256 = "capture$id"), workspace, "config")
            "frame$id" to runtimeFragment("frame$id", 0, versions, sources)
        }
        val expected = captures.keys.flatMap { path -> inputs.map { path to it.path } }.toSet()
        val elapsed = measureNanoTime {
            val links = RuntimeSnapshot(captures).files.getValue(output.path).links.values.single()
            check(links.size == expected.size * 4)
            val examples = links.representatives().map {
                check(it.verified && it.outgoing)
                it.evidence.path to it.target.path
            }
            check(examples.size == expected.size && examples.toSet() == expected)
        }
        metric("mergedNavigation", "captures" to captures.size, "destinations" to destinations,
            "representatives" to expected.size, "mergeAndVerifyNs" to elapsed)
    }

    @Test
    @Tag("gpuScaleTest")
    fun mixedDrawsAgreeWithLastWriterOracle() {
        val load = tier
        val random = Random(571)
        val region = Region(mips = 1, layers = 1)
        val resources = List(load.resources) { GpuResource("r$it", "Texture", width = 64, height = 64, mips = 1, layers = 1) }
        val writes = resources.map { ResourceAccess(it.id, AccessMode.WRITE, "ColorTarget", region = region, shader = "a", slot = 0) }
        val reads = resources.map { ResourceAccess(it.id, AccessMode.READ, "PS_Resource", region = region, shader = "b", slot = 0) }
        val events = List(load.events) { index ->
            val accesses = if (index == 0) writes else buildList {
                // Include a hot resource, unrelated reads and writes to the same resource in a single draw.
                add(reads.first())
                add(reads[index % reads.size])
                repeat(if (index == 1) 8 else 3) { add(reads[random.nextInt(reads.size)]) }
                add(writes[index % writes.size])
            }
            FrameEvent(index * 3L + 1, accesses = accesses)
        }
        val capture = metadata(FrameAnalysis(events = events, resources = resources))
        val history: CaptureHistory
        val before = allocatedBytes()
        val elapsed = measureNanoTime {
            history = CaptureHistory(capture)
            history.producers
            history.consumers
            history.observations
        }
        val allocated = before?.let { start -> allocatedBytes()?.minus(start) }
        val latest = hashMapOf<String, Long>()
        var index = 0
        for ((id, _, accesses) in events) {
            for ((ordinal, access) in accesses.withIndex()) {
                if (access.mode != AccessMode.READ) continue
                val edge = history.connections[index++]
                check(edge.consumer.event == id && edge.consumer.ordinal == ordinal)
                check(edge.version.resource == access.resource && edge.version.writer?.event == latest.getValue(access.resource))
            }
            for ((resource, mode) in accesses) if (mode == AccessMode.WRITE) latest[resource] = id
        }
        check(index == load.events * 5 && index == history.connections.size)
        metric("mixedDraws", "tier" to load, "events" to events.size, "connections" to index,
            "resources" to resources.size, "buildNs" to elapsed, "allocatedBytes" to allocated)
    }

    @Test
    @Tag("gpuScaleTest")
    fun sharedIncludeInvalidatesOnlyDependentPermutations() {
        val load = tier
        val shared = ShaderSource("shared.slang", "struct Data { float x; };")
        val sources = List(load.files) { i ->
            val prefix = if (i % 2 == 0) "#include \"shared.slang\"\n" else ""
            ShaderSource("pass$i.slang", "$prefix[shader(\"compute\")] void run$i() {}")
        }
        val modules = sources.indices.associate { i ->
            val file = sources[i]
            val inputs = buildList {
                add(DebugSource(file.path, file.digest))
                if (i % 2 == 0) add(DebugSource(shared.path, shared.digest))
            }
            "shader$i" to ShaderModule(stage = "Compute", entry = "run$i", sourceIndex = 0, sources = inputs)
        }
        val history = CaptureHistory(metadata(FrameAnalysis(shaders = modules)))
        fun workspace(header: ShaderSource) = ShaderWorkspace(emptyMap(), "config", prepared = sources + header)
        val original = ResourceVersions(history, workspace(shared), "config")
        check(original.matches.values.all { it.current })
        val changed: ResourceVersions
        val elapsed = measureNanoTime {
            changed = ResourceVersions(history, workspace(ShaderSource(shared.path, "// changed")), "config", original)
        }
        for (i in sources.indices) {
            val id = "shader$i"
            if (i % 2 == 0) check(changed.verifiedMatch(id) == null)
            else check(changed.verifiedMatch(id) === original.verifiedMatch(id))
        }
        metric("sharedInclude", "tier" to load, "shaders" to load.files, "remapNs" to elapsed)
    }

    @Test
    @Tag("gpuStressTest")
    fun boundedCaptureRotation(@TempDir temp: Path) {
        val fixture = NativeServerSupport.isolatedFixture("CaptureRotation")
        runInEdtAndWait { fixture.setUp() }
        try {
            rotate(temp.toRealPath(), fixture.project.service<CaptureRegistry>())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun rotate(root: Path, registry: CaptureRegistry) {
        val retention = CaptureRetention(root, 5)
        val template = metadata(FrameAnalysis())
        repeat(1_000) { i ->
            val file = Files.writeString(root.resolve("frame$i.rdc"), "revision $i")
            val revision = captureRevision(file)
            val capture = ImportedCapture(revision, template.copy(sha256 = revision.sha256()))
            registry.associate(capture, supersedes = retention.latest?.path)
            retention.record(revision, registry)
            check(registry.state.captures.size == minOf(i + 1, 5))
            check(registry.state.captures.keys - registry.state.disabled.toSet() == setOf(revision.path))
            if (i >= 5) check(!Files.exists(root.resolve("frame${i - 5}.rdc")))
        }
        check(Files.list(root).use { it.count() } == 5L)
        metric("rotation", "replacements" to 1_000, "retained" to 5)
    }

    @Test
    @Tag("gpuStressTest")
    fun concurrentRequestStreamsRejectStaleCompletions() {
        val states = Array(tier.captures) { CaptureState() }
        val random = Random(971)
        var accepted = 0
        repeat(100_000) { i ->
            val slot = random.nextInt(states.size)
            var state = states[slot]
            fun apply(event: CaptureEvent, expected: CaptureEffect) {
                val next = state.reduce(event)
                check(next.effect == expected) { "Unexpected transition at $i: $event -> $next" }
                if (expected == CaptureEffect.NONE) check(next.state == state)
                state = next.state
            }
            apply(CaptureEvent.Change(CaptureReason.BUILD), CaptureEffect.WAIT)
            val request = state.request
            apply(CaptureEvent.Submitted(request), CaptureEffect.TRIGGER)
            apply(CaptureEvent.Result(request - 1, i.toLong(), true), CaptureEffect.NONE)
            apply(CaptureEvent.Frame(request, i.toLong()), CaptureEffect.IMPORT)
            apply(CaptureEvent.Result(request, i + 1L, true), CaptureEffect.NONE)
            if (random.nextBoolean()) {
                apply(CaptureEvent.Result(request, i.toLong(), true), CaptureEffect.ACCEPT)
                accepted++
            } else {
                state = state.reduce(CaptureEvent.Cancel).state
            }
            apply(CaptureEvent.Result(request, i.toLong(), true), CaptureEffect.NONE)
            states[slot] = state
        }
        check(states.all { it.reason == null && it.importing == null })
        metric("requestStreams", "streams" to states.size, "iterations" to 100_000, "accepted" to accepted)
    }

    @Test
    @Tag("gpuEngineTest")
    fun inspectTrustedEngineFrames() = runBlocking(Dispatchers.IO) {
        val configured = requireNotNull(System.getenv("SLANG_GPU_ENGINE_CAPTURES")) {
            "Set SLANG_GPU_ENGINE_CAPTURES to a path list of trusted .rdc files"
        }
        val paths = configured.split(java.io.File.pathSeparator).map { Path.of(it).toRealPath() }
        require(paths.isNotEmpty() && paths.distinct().size == paths.size)
        val runtime = RenderDocRuntime()
        try {
            for (path in paths) {
                require(path.fileName.toString().endsWith(".rdc") && Files.isRegularFile(path))
                val capture: CaptureMetadata
                val replay = measureNanoTime { capture = runtime.inspect(path) }
                val frame = capture.analysis
                check(!capture.degraded && frame.events.isNotEmpty() && frame.shaders.isNotEmpty())
                val versions = ResourceVersions(capture, ShaderWorkspace(emptyMap(), ""), "")
                val queries = CaptureQueries(versions)
                check(versions.matches.values.none { it.current })
                var forward = 0L
                var reverse = 0L
                for (event in frame.events) {
                    check(versions.history.byEvent[event.id] === event)
                    for (edge in queries.producers[event.id].orEmpty()) {
                        check(!edge.current && edge.consumer.event == event.id && edge.version.event < event.id)
                        forward++
                    }
                    for (edge in queries.consumers[event.id].orEmpty()) {
                        check(edge.version.writer?.event == event.id)
                        reverse++
                    }
                }
                check(forward == reverse && forward == versions.connections.size.toLong())
                metric("engineFrame", "digest" to capture.sha256, "api" to capture.header.api,
                    "gpu" to capture.recordedGpu, "replayDriver" to capture.replayDriver, "renderdoc" to frame.renderDoc,
                    "events" to frame.events.size, "connections" to forward, "shaders" to frame.shaders.size,
                    "resources" to frame.resources.size, "bytes" to Files.size(path), "replayNs" to replay)
            }
        } finally {
            runtime.dispose()
        }
    }
}
