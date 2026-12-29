package slanglsp.gpu.runtime

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.analysis.sourceDigest
import slanglsp.gpu.capture.SourceProbe
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.CaptureAccess
import slanglsp.gpu.model.CaptureReference
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.ShaderFact
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature
import slanglsp.renderdoc.TransferArea

@Tag("gpu")
@Tag("platform")
internal class ResourceVersionsTest {
    @Test
    fun packedConnectionsPreserveEvidenceAcrossBlockBoundaries() {
        val version = graph(listOf(write)).versions("a").single()
        val table = RecordedConnections()
        val ranges = listOf(Region(offset = 8, size = 16))
        repeat(2_051) { index ->
            val event = FrameEvent(index + 2L, accesses = listOf(read, modify))
            table.append(version, event, index % 2, index % 3 == 0, if (index % 3 == 0) ranges else emptyList())
        }
        table.seal()
        for ((index, edge) in table.withIndex()) {
            assertSame(version, edge.version)
            assertEquals(index + 2L, edge.consumer.event)
            assertEquals(index % 2, edge.consumer.ordinal)
            assertSame(if (index % 2 == 0) read else modify, edge.consumer.access)
            assertEquals(index % 3 == 0, edge.exactAccess)
            assertEquals(if (index % 3 == 0) ranges else emptyList(), edge.synchronizedBytes)
        }
    }

    @Test
    fun repeatedBindingsRetainEveryVersionAndDistinctWriterEvent() {
        val versions = graph(
            listOf(write), listOf(read), listOf(write), listOf(read), listOf(write), listOf(read),
            listOf(read), listOf(read), listOf(write), listOf(read),
        )
        val history = versions.history
        val recorded = history.observations
        val references = CaptureReferences("frame", 1, history)
        val readers = mutableListOf<Long>()
        val writers = mutableListOf<Long>()
        var runs = 0
        recorded.forEachRun { start, size ->
            runs++
            for (index in start until start + size) {
                readers.add(history.connections.event(index).id)
                writers.add(checkNotNull(history.connections.version(index).writer).event)
            }
        }
        assertTrue(runs < history.connections.size)
        assertEquals(listOf(2L, 4L, 6L, 7L, 8L, 10L), readers)
        assertEquals(listOf(1L, 3L, 5L, 5L, 5L, 9L), writers)
        assertEquals(listOf(1, 2, 3, 3, 3, 4), readers.map { references.reference(it, 0).generation })
    }

    @Test
    fun sourceEditsRetainHistoryAndIndependentShaderMappings() {
        val history = graph(listOf(write), listOf(read)).history
        val writer = ShaderSource("pixel.slang", pixel)
        val reader = ShaderSource("compute.slang", source)
        fun remap(current: ShaderSource, previous: ResourceVersions? = null): ResourceVersions {
            val workspace = ShaderWorkspace(emptyMap(), "config", prepared = listOf(writer, current))
            return ResourceVersions(history, workspace, "config", previous)
        }
        val original = remap(reader)
        val before = CaptureQueries(original)
        val edited = remap(ShaderSource(reader.path, "\n$source"), original)
        val after = CaptureQueries(edited)
        assertSame(original.history.producers, edited.history.producers)
        assertSame(original.history.consumers, edited.history.consumers)
        assertSame(checkNotNull(original.verifiedMatch("p")), edited.verifiedMatch("p"))
        assertEquals(setOf("pixel.slang", "compute.slang"), edited.affectedSources(original))
        assertTrue(remap(reader, original).affectedSources(original).isEmpty())
        assertNull(edited.verifiedMatch("c"))
        assertFalse(after.producers[2]?.single()?.current ?: true)
        assertTrue(before.producers[2]?.single()?.current == true)
        assertTrue(remap(reader, edited).connections.single().current)
    }

    @Test
    fun newShadowingImportInvalidatesAnUnchangedShader() {
        val main = ShaderSource("/src/main.slang", "import lib;\n$source")
        val lib = ShaderSource("lib.slang", "struct Lib {}")
        val shader = compute.copy(sourceIndex = 0, sources = listOf(
            DebugSource(main.path, main.digest), DebugSource(lib.path, lib.digest),
        ))
        val files = listOf(main, lib)
        val original = ShaderWorkspace(emptyMap(), "config", prepared = files).mapping(shader, "config", null)
        assertTrue(original.resolution.current)
        val shadow = ShaderSource("/src/lib.slang", "struct Other {}")
        val changed = ShaderWorkspace(emptyMap(), "config", prepared = files + shadow)
        assertFalse(changed.mapping(shader, "config", original).resolution.current)
    }

    @Test
    fun compactRunsPreserveEveryOrdinalAcrossWordAndBlockBoundaries() {
        val events = Array(514) { if (it == 0) listOf(write) else listOf(read, read) }
        val versions = graph(*events)
        val queries = CaptureQueries(versions)
        val history = versions.history
        var next = 0
        history.observations.forEachRun { start, count ->
            assertEquals(next, start)
            assertEquals(count, (start until start + count).map { history.connections.event(it).id }.distinct().size)
            next += count
        }
        assertEquals(1026, next)
        assertEquals(514, queries.history("a").size)
        assertTrue(queries.history("b").isEmpty())
        assertEquals(versions.connections, queries.consumers[1])
        for (id in 2L..514L) {
            val producers = checkNotNull(queries.producers[id])
            assertEquals(listOf(0, 1), producers.map { it.consumer.ordinal })
            assertTrue(producers.all { it.consumer.event == id && it.version.writer?.event == 1L })
        }
        graph(listOf(write)).history.observations.forEachRun { _, _ -> error("Unexpected empty run") }
    }

    @Test
    fun smallAndWideDrawsAgreeOnDuplicateWritesAndBarriers() {
        val output = EventUses(ignoreBarriers = true)
        val dispatch = EventUses(ignoreBarriers = false)
        for (width in listOf(16, 17, 1024, 17, 2)) {
            val padding = List(width - 2) { read.copy(resource = "other$it") }
            val barrier = write.copy(mode = AccessMode.BARRIER)
            val first = listOf(write, write) + padding
            val second = listOf(write, barrier) + padding
            val duplicate = FrameEvent(1, accesses = first)
            val synchronized = FrameEvent(2, accesses = second)
            assertFalse(output.sole(duplicate, 0))
            assertFalse(dispatch.sole(duplicate, 1))
            assertTrue(output.sole(synchronized, 0))
            assertFalse(dispatch.sole(synchronized, 0))
            val history = graph(first, second).history
            assertEquals(listOf(2L), history.observations.shaders.getValue("p").outputs.map { it.event })
            assertEquals(listOf(1L, 2L), history.events("a").map { it.id })
        }
    }

    @Test
    fun eventIndexesPreserveGapsAndConnectionOrder() {
        val original = graph(listOf(write), listOf(read, read), listOf(write), listOf(read), listOf(read))
        for (gap in listOf(2L, 1_000_000L)) {
            for (padding in listOf(0, 128)) {
                val frame = original.capture.analysis
                val events = frame.events.map { it.copy(id = it.id * gap) } +
                    List(padding) { FrameEvent((it + 6L) * gap) }
                val versions = ResourceVersions(original.capture.copy(analysis = frame.copy(events = events)), workspace, "config")
                val queries = CaptureQueries(versions)
                assertEquals(4, versions.connections.size)
                for (event in events) {
                    assertSame(event, versions.history.byEvent[event.id])
                    assertNull(versions.history.byEvent[event.id - 1])
                    assertEquals(versions.connections.filter { it.consumer.event == event.id }, queries.producers[event.id].orEmpty())
                    assertEquals(versions.connections.filter { it.version.writer?.event == event.id }, queries.consumers[event.id].orEmpty())
                }
                assertNull(queries.producers[Long.MIN_VALUE])
                assertNull(queries.consumers[Long.MAX_VALUE])
            }
        }
    }

    @Test
    fun inMemoryReloadRequiresExecutedShaderAndEverySourceRevision() {
        val primary = DebugSource("main.slang", sourceDigest("main"))
        val shared = DebugSource("shared.slang", sourceDigest("before"))
        val edited = shared.copy(digest = sourceDigest("after"))
        val original = ShaderModule(binary = "a".repeat(64), stage = "Pixel", entry = "main", sources = listOf(primary, shared))
        val expected = original.copy(binary = "b".repeat(64), sources = listOf(primary, edited))
        val probe = SourceProbe(listOf(original), mapOf(shared.path to edited.digest)) { true }
        fun matches(shader: ShaderModule, used: Boolean = true): Boolean {
            val events = if (used) listOf(FrameEvent(1, shaders = listOf("shader"))) else emptyList()
            val frame = FrameAnalysis(shaders = mapOf("shader" to shader), events = events)
            return probe.matches(CaptureMetadata(CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "frame",
                null, null, null, null, false, 2, null, 1, 0, emptySet(), true, frame))
        }
        assertTrue(matches(expected))
        assertFalse(matches(expected, used = false))
        assertFalse(matches(original))
        assertFalse(matches(expected.copy(binary = original.binary)))
        assertFalse(matches(expected.copy(stage = "Compute")))
        assertFalse(matches(expected.copy(sources = listOf(edited))))
        assertFalse(matches(expected.copy(sources = listOf(primary.copy(path = "other.slang"), edited))))
    }

    @Test
    fun strippedBuildRequiresUniqueCurrentInputs() {
        val binary = "a".repeat(64)
        val record = checkNotNull(shaderBuild("""
            {"version":1,"binary":"$binary","source":"pixel.slang","entry":"main","stage":"fragment",
             "inputs":{"pixel.slang":"${sourceDigest(pixel)}","shared.slang":"${sourceDigest(source)}"}}
        """.trimIndent()))
        val stripped = fragment.copy(binary = binary, sources = emptyList())
        val files = mapOf("pixel.slang" to pixel, "shared.slang" to source)
        fun match(inputs: Map<String, String>, builds: Map<String, ShaderBuild>) =
            ShaderWorkspace(inputs, "config", builds = builds).match(stripped, "config")
        val builds = mapOf("pixel.slangbuild" to record)
        val verified = match(files, builds)
        assertEquals(Confidence.VERIFIED, verified.confidence)
        assertEquals("pixel.slang", verified.source)
        assertEquals(files.keys, verified.revisions.keys)
        assertFalse(match(files - "shared.slang", builds).current)
        assertFalse(match(files + ("shared.slang" to "changed"), builds).current)
        assertFalse(match(files, builds + ("other" to record.copy(source = "shared.slang"))).current)
        assertEquals(null, shaderBuild("""{"version":1}"""))
    }

    @Test
    fun fieldVerificationRequiresVisibilityAndAllReadBytes() {
        val stride = 48L
        val scale = Region(offset = 0, size = 4)
        val tint = Region(offset = 16, size = 16)
        val buffer = GpuResource("buffer", "Buffer", size = 480)
        val binding = Binding("storage", "tiles", 2, 2, stride = stride, ranges = listOf(scale, tint))
        val store = ResourceAccess("buffer", AccessMode.WRITE, "CS_RWResource", shader = "c", space = 2,
            slot = 2, partial = true, region = Region(size = buffer.size))
        val load = store.copy(mode = AccessMode.READ, evidence = "PS_RWResource", shader = "p", partial = false)
        fun verify(visible: Long, ranges: List<Region>, offset: Long = 0, barriers: Map<String, List<Region>> = emptyMap()): Confidence {
            val capture = graph().capture
            val frame = FrameAnalysis(
                shaders = mapOf(
                    "c" to compute.copy(encoding = "SPIRV", bindings = listOf(binding)),
                    "p" to fragment.copy(encoding = "SPIRV", bindings = listOf(binding.copy(ranges = ranges))),
                ),
                resources = listOf(buffer),
                events = listOf(
                    FrameEvent(1, accesses = listOf(store), singleGroup = true, bufferBarriers = barriers),
                    FrameEvent(2, accesses = listOf(load.copy(region = Region(offset = offset, size = stride))),
                        visibleDispatch = visible),
                ),
            )
            val link = ResourceVersions(capture.copy(analysis = frame), workspace, "config").connections.single()
            assertEquals(if (link.confidence == Confidence.VERIFIED) ranges else emptyList(), link.synchronizedBytes)
            return link.confidence
        }
        assertEquals(Confidence.VERIFIED, verify(1, listOf(tint)))
        assertEquals(Confidence.VERIFIED, verify(1, listOf(tint), barriers = mapOf("buffer" to listOf(tint))))
        assertEquals(Confidence.PROBABLE, verify(1, listOf(tint), barriers = mapOf("other" to listOf(tint))))
        assertEquals(Confidence.PROBABLE, verify(1, listOf(scale, tint), barriers = mapOf("buffer" to listOf(scale))))
        assertEquals(Confidence.PROBABLE, verify(-1, listOf(tint)))
        assertEquals(Confidence.PROBABLE, verify(1, listOf(scale, Region(offset = 32, size = 4))))
        assertEquals(Confidence.PROBABLE, verify(1, listOf(tint), stride))
        assertEquals(Confidence.PROBABLE, verify(1, emptyList()))
    }

    @Test
    fun completeImageCopyRequiresMatchingExtentsAndWriterCoverage() {
        val area = TransferArea(0, 0, 32, 32)
        val src = ResourceAccess("a", AccessMode.SOURCE, "CopySrc", region = region, area = area)
        val dst = src.copy(resource = "b", mode = AccessMode.DESTINATION, evidence = "CopyDst")
        fun copied(writer: ResourceAccess, target: ResourceAccess): RuntimeConnection {
            val capture = graph(listOf(writer), listOf(src, target), listOf(read.copy(resource = "b"))).capture
            val events = capture.analysis.events.map {
                if (it.id == 2L) it.copy(command = "vkCmdCopyImage") else it
            }
            val resources = capture.analysis.resources.map { it.copy(width = 32, height = 32, layers = 1, mips = 1, format = "RGBA") }
            val frame = capture.analysis.copy(events = events, resources = resources)
            return ResourceVersions(capture.copy(analysis = frame), workspace, "config").connections.single()
        }
        assertEquals(Confidence.VERIFIED, copied(write, dst).confidence)
        assertEquals(Confidence.PROBABLE, copied(write.copy(partial = true, directColor = true), dst).confidence)
        assertEquals(Confidence.PROBABLE, copied(write, dst.copy(area = area.copy(width = 16))).confidence)
    }

    @Test
    fun registerReflectionRequiresTheCorrectClassAndSpace() {
        val source = ShaderSource("pass.slang", "RWStructuredBuffer<uint> output : register(u0, space2);")
        fun matches(kind: String, space: Long) = source.declarations.unique("output")?.address ==
            ShaderModule(encoding = "DXIL").declaredAddress(Binding(kind, "output", space, 0))
        assertTrue(matches("storage", 2))
        assertFalse(matches("read", 2))
        assertFalse(matches("storage", 0))
    }

    private val source = """[shader("compute")] void dispatch() {}"""
    private val pixel = """[shader("fragment")] float4 main() : SV_Target { return 1; }"""
    private val workspace = ShaderWorkspace(mapOf("compute.slang" to source, "pixel.slang" to pixel), "config")
    private val compute = ShaderModule(
        entry = "dispatch", stage = "Compute", sources = listOf(DebugSource("compute.slang", sourceDigest(source))),
        bindings = listOf(Binding("read", "input", 1, 2), Binding("storage", "output", 1, 3)),
    )
    private val fragment = ShaderModule(
        entry = "main", stage = "Pixel", sources = listOf(DebugSource("pixel.slang", sourceDigest(pixel))),
        outputs = listOf(Signature(slot = 0, system = "ColorOutput")),
    )
    private val region = Region(mips = 1, layers = 1)
    private val write = ResourceAccess("a", AccessMode.WRITE, "ColorTarget", region = region, shader = "p", slot = 0)
    private val read = ResourceAccess("a", AccessMode.READ, "CS_Resource", region = region, shader = "c", slot = 2, space = 1)
    private val modify = read.copy(mode = AccessMode.MODIFY, evidence = "CS_RWResource", slot = 3)

    private fun graph(
        vararg events: List<ResourceAccess>,
        resources: List<GpuResource> = listOf(GpuResource("a", "Texture"), GpuResource("b", "Texture")),
    ): ResourceVersions {
        val frame = FrameAnalysis(
            shaders = mapOf("p" to fragment, "c" to compute),
            resources = resources,
            events = events.mapIndexed { i, accesses ->
                val command = if (accesses.any { it.evidence == "Clear" && it.area != null }) "vkCmdClearAttachments" else ""
                FrameEvent(i + 1L, accesses = accesses, command = command)
            },
        )
        return ResourceVersions(
            CaptureMetadata(
                CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
                null, null, 0, 0, emptySet(), false, frame,
            ), workspace, "config",
        )
    }

    @Test
    @Tag("gpuScaleTest")
    fun longCopyChainStoresOneTransferPerCopy() {
        val events = Array(10_001) { index ->
            if (index == 0) listOf(write)
            else listOf(
                read.copy(mode = AccessMode.SOURCE, resource = if (index % 2 == 1) "a" else "b"),
                write.copy(mode = AccessMode.DESTINATION, resource = if (index % 2 == 1) "b" else "a"),
            )
        }
        val history = graph(*events)
        val last = history.versions("a").last()
        assertSame(history.versions("b").last().transfer, last.transfer?.previous)
        assertEquals((2L..10_001L).toList(), last.copies)
        val access = CaptureAccess(1, 0, "a", "", null, "", 0, 1, 0, 1, 0, 0, "")
        var expanded = 0
        val references = (history.versions("a") + history.versions("b")).mapNotNullTo(hashSetOf()) { version ->
            val tail = version.transfer ?: return@mapNotNullTo null
            val details = RecordedTransfers(tail) { event, ordinal ->
                expanded++
                access.copy(event = event, ordinal = ordinal)
            }
            CaptureReference("frame", "", 1, access, version.generation, access, details)
        }
        assertEquals(10_000, references.size)
        assertEquals(0, expanded)
        assertEquals(2L, references.first().transfers.first().first.event)
    }

    @Test
    fun sharedAllocationHistoryStoresOnlyActualWrites() {
        val resources = List(10_000) { GpuResource("$it", "Texture", allocations = listOf("heap")) }
        val events = Array(resources.size) { listOf(write.copy(resource = "$it")) }
        val history = graph(*events, resources = resources)
        assertEquals(resources.size, resources.sumOf { history.versions(it.id).size })
        val query = read.copy(resource = "0")
        assertEquals(1L, history.uniqueBefore(query, 2)?.event)
        assertNull(history.uniqueBefore(query, 3))
    }

    @Test
    fun repeatedUsesShareOneOrderedEventIndex() {
        val fact = ShaderFact("tiles", "main", "compute", "", Address.Vulkan(0, 0, null), 0, "digest")
        val endpoints = setOf(Endpoint("fill.slang", fact))
        val sites = (1L..100_000L).mapTo(linkedSetOf()) { CapturedSite("frame", it, 0) }
        var inspected = 0
        val index = indexSites(mapOf(0 to sites), emptyMap(), (0..100).associateWith { endpoints }) {
            inspected++
            Inspection.BUFFER
        }
        val first = index.getValue(0)
        index.values.forEach { assertSame(first, it) }
        assertEquals(99_999, first.position(CapturedSite("frame", 100_000, -1)))
        assertEquals(100_000, first.events.size)
        val eligible = first.eligible(Inspection.BUFFER) { true }
        assertEquals(100_000, eligible.size)
        assertEquals(99_999, first.position(CapturedSite("frame", 100_000, 0), eligible))
        assertEquals(100_000, inspected)
        assertTrue(first.eligible(Inspection.TEXTURE) { true }.isEmpty())
    }

    @Test
    fun includeMustResolveRelativeToVerifiedInput() {
        val lib = "struct Record {}"
        val main = "#include \"../common/lib.slang\"\n$source"
        fun resolve(path: String): SourceResolution.Verified? {
            val shader = compute.copy(sourceIndex = 0, sources = listOf(
                DebugSource("/remote/src/main.slang", sourceDigest(main)),
                DebugSource("/remote/$path", sourceDigest(lib)),
            ))
            val files = mapOf("/local/src/main.slang" to main, "/local/$path" to lib)
            return ShaderWorkspace(files, "config", roots = SourceRoots("/remote", "/local")).match(shader, "config").verified
        }
        assertNull(resolve("other/common/lib.slang"))
        val resolved = checkNotNull(resolve("common/lib.slang"))
        assertEquals("/remote/common/lib.slang", resolved.recordedPaths["/local/common/lib.slang"])
    }

    @Test
    fun identicalContentsCannotReplaceAnUnmappedSource() {
        val workspace = ShaderWorkspace(mapOf("sample/compute.slang" to source), "config")
        assertNull(workspace.match(compute, "config").verified)
        val original = compute.copy(sources = listOf(DebugSource("/src/compute.slang", sourceDigest(source))))
        val mapped = ShaderWorkspace(mapOf("/local/compute.slang" to source), "config",
            roots = SourceRoots("/src", "/local"))
        assertEquals("/local/compute.slang", mapped.match(original, "config").verified?.source)
    }

    @Test
    @Tag("gpuScaleTest")
    fun indexedPartialWritesAgreeWithIndependentCellHistory() {
        val random = Random(7314)
        for (buffer in listOf(true, false)) {
            fun range(): Region {
                val base = random.nextInt(128)
                val width = random.nextInt(1, 9)
                return if (buffer) Region(offset = base.toLong(), size = width.toLong())
                else Region(random.nextLong(8), random.nextLong(1, 4), base.toLong(), width.toLong())
            }
            fun cells(r: Region): Set<Long> = buildSet {
                if (buffer) {
                    addAll(r.offset until r.offset + r.size)
                } else {
                    for (mip in r.mip until r.mip + r.mips) {
                        for (layer in r.layer until r.layer + r.layers) add(mip * 256 + layer)
                    }
                }
            }
            val writes = List(1025) { write.copy(region = range(), partial = random.nextBoolean()) }
            val coverage = writes.map { cells(it.region) }
            val history = graph(
                *writes.map { listOf(it) }.toTypedArray(),
                resources = listOf(GpuResource("a", if (buffer) "Buffer" else "Texture")),
            )
            for (count in 0..writes.size) {
                val query = read.copy(region = range())
                val remaining = cells(query.region).toMutableSet()
                val expected = mutableListOf<Long>()
                for (i in count - 1 downTo 0) {
                    if (remaining.none { it in coverage[i] }) continue
                    expected.add(i + 1L)
                    if (!writes[i].partial) remaining.removeAll(coverage[i])
                    if (remaining.isEmpty()) break
                }
                val event = count + 1L
                assertEquals(expected, history.reachingBefore(query, event).map { it.event })
                assertEquals(expected.singleOrNull(), history.uniqueBefore(query, event)?.event)
            }
        }
    }

    @Test
    fun overlappingWritesNeverYieldATruncatedProducerList() {
        val writes = List(257) { listOf(write.copy(partial = true, directColor = true)) }
        val read = ResourceAccess("a", AccessMode.READ, "PS_Resource", region = region, shader = "p", slot = 0)
        val versions = graph(*(writes + listOf(listOf(read))).toTypedArray())
        assertTrue(versions.connections.isEmpty())
        assertNull(versions.uniqueBefore(read, 258))
        assertEquals(257, versions.reachingBefore(read, 258).size)
        assertEquals(setOf(0), versions.history.limitedReads(258))
        assertTrue(versions.history.hasLimitedReads(read))
        assertEquals((257L downTo 242L).toList(), versions.history.contributors(258, 0, 16).map { it.event })
        val complete = graph(*(writes.take(256) + listOf(listOf(read))).toTypedArray())
        assertEquals(256, complete.connections.size)
        assertTrue(complete.history.limitedReads(257).isEmpty())
        assertFalse(complete.history.hasLimitedReads(read))
    }

    @Test
    fun indexedHistorySkipsDisjointLayersAndPreservesHistoricalQueries() {
        val writes = List(1024) { listOf(write.copy(region = region.copy(layer = it.toLong()), partial = true)) }
        val history = graph(*writes.toTypedArray())
        for (layer in listOf(0L, 31L, 32L, 795L, 1023L)) {
            val access = write.copy(mode = AccessMode.READ, region = region.copy(layer = layer))
            assertEquals(layer + 1, history.uniqueBefore(access, 1025)?.event)
            assertNull(history.uniqueBefore(access, layer + 1))
        }
    }

    @Test
    fun uniqueHistoryAgreesWithAllContributorsAcrossOverwritesAndSlices() {
        val partial = write.copy(partial = true)
        val other = write.copy(region = region.copy(layer = 1))
        val versions = graph(
            listOf(write), listOf(other), listOf(partial), listOf(partial), listOf(write),
            listOf(write.copy(evidence = "Discard", mode = AccessMode.INVALIDATE)),
            resources = listOf(GpuResource("a", "Texture", width = 256, height = 256, layers = 2, mips = 1)),
        )
        for (access in listOf(write, other, write.copy(region = region.copy(layers = 2)))) {
            for (event in 1L..7L) {
                assertEquals(versions.reachingBefore(access, event).singleOrNull(), versions.uniqueBefore(access, event))
            }
        }
        assertEquals(listOf(4L, 3L, 1L), versions.reachingBefore(write, 5).map { it.event })
        assertEquals(5L, versions.uniqueBefore(write, 6)?.event)
    }

    @Test
    fun unblendedDrawsRetainEarlierWritersWithoutProvingAnOverwrite() {
        val draw = write.copy(partial = true, directColor = true)
        val versions = graph(listOf(draw), listOf(read), listOf(draw), listOf(read))
        assertEquals(Confidence.VERIFIED, versions.connections.first().confidence)
        assertTrue(versions.connections.first().synchronizedBytes.isEmpty())
        val later = versions.connections.filter { it.consumer.event == 4L }
        assertEquals(listOf(3L, 1L), later.map { it.version.event })
        assertTrue(later.all { it.confidence == Confidence.PROBABLE })
        assertEquals(null, versions.uniqueBefore(read, 4))

        val discard = ResourceAccess("a", AccessMode.INVALIDATE, "Discard")
        val reset = graph(listOf(draw), listOf(discard), listOf(draw), listOf(read))
        assertEquals(discard, reset.uniqueBefore(read, 3)?.writeAccess)
        assertEquals(3L, reset.uniqueBefore(read, 4)?.event)
        assertEquals(Confidence.VERIFIED, reset.connections.single().confidence)

        val pending = PendingOutputs()
        pending.visit(1, draw, true)
        pending.visit(2, draw, true)
        assertEquals(listOf(OutputObservation(2, draw)), pending.finish())
        pending.visit(3, read, false)
        assertTrue(pending.finish().isEmpty())
    }

    @Test
    fun partialClearRetainsTheLastVisibleWriteWithoutBecomingAShaderRead() {
        val clear = ResourceAccess("a", AccessMode.INVALIDATE, "Clear", region = region, partial = true,
            area = TransferArea(2, 4, 8, 8), aspect = "color")
        val discard = ResourceAccess("a", AccessMode.INVALIDATE, "Discard")
        val history = graph(listOf(write), listOf(clear), listOf(read), listOf(discard), listOf(read))
        assertTrue(history.connections.none { it.consumer.event == 2L })
        assertTrue(history.connections.none { it.consumer.event == 3L && it.confidence == Confidence.VERIFIED })
        assertTrue(history.connections.none { it.consumer.event == 5L && it.version.event == 1L })
    }

    @Test
    fun multipleTargetsConsumersViewsAndComputeToGraphics() {
        val unused = write.copy(resource = "b", slot = 1)
        val result = graph(
            listOf(write.copy(view = "color"), unused),
            listOf(read.copy(view = "first")), listOf(read.copy(view = "second")),
            listOf(modify), listOf(read.copy(shader = "p", evidence = "PS_Resource")),
        )
        assertEquals(listOf("first", "second"), result.connections.take(2).map { it.consumer.access.view })
        assertEquals(AccessMode.MODIFY, result.connections[2].consumer.access.mode)
        assertTrue(result.connections.none { it.version.resource == "b" })
        assertEquals(4L, result.connections.last().version.writer?.event)
        assertEquals(Confidence.PROBABLE, result.connections.last().confidence)
        val permutation = compute.copy(options = listOf("-DSHADOWS=1"), binary = "changed")
        val missing = permutation.copy(sources = emptyList())
        assertEquals(Confidence.UNKNOWN, workspace.match(missing, "config").confidence)
        assertEquals(Confidence.VERIFIED, workspace.match(compute, "config").confidence)
    }

    @Test
    fun captureDiagnosticsRequirePositiveEvidence() {
        val shader = fragment.copy(outputs = listOf(fragment.outputs.single().copy(type = "UInt")))
        val image = GpuResource("a", "Texture")
        assertEquals(FindingKind.ATTACHMENT, mismatch(shader, write.copy(component = "UNorm"), image, null))
        assertEquals(null, mismatch(shader, write, image, null))
        val buffer = Binding(resourceKind = "Buffer", stride = 16)
        assertEquals(FindingKind.DESCRIPTOR, mismatch(compute, read, image, buffer))
        assertEquals(FindingKind.LAYOUT, mismatch(compute, read.copy(stride = 12), image.copy(kind = "Buffer"), buffer))
        assertEquals(FindingKind.UNBOUND, mismatch(compute, read.copy(evidence = "Unbound"), null, buffer))
        val pending = PendingOutputs()
        pending.visit(1, write, true)
        pending.visit(2, read, false)
        pending.visit(3, write, true)
        pending.visit(4, write.copy(mode = AccessMode.BARRIER), false)
        pending.visit(5, write, true)
        assertEquals(listOf(OutputObservation(3, write, 5), OutputObservation(5, write)), pending.finish())
        pending.visit(6, write.copy(partial = true), true)
        pending.visit(7, write, true)
        pending.visit(8, write.copy(region = Region()), true)
        pending.visit(9, write, true)
        pending.visit(10, write.copy(mode = AccessMode.OTHER, evidence = "Present"), false)
        pending.visit(11, write, false)
        assertEquals(listOf(OutputObservation(3, write, 5)), pending.finish())
    }

    @Test
    fun ignoresTransitionsOtherLayersAndUnusedBindings() {
        val result = graph(
            listOf(write), listOf(write.copy(region = region.copy(layer = 1))),
            listOf(write.copy(region = region.copy(mip = 1))), listOf(read.copy(mode = AccessMode.BARRIER)),
            listOf(read.copy(evidence = "bound")), listOf(read), listOf(write), listOf(read),
            listOf(write.copy(mode = AccessMode.INVALIDATE)), listOf(read),
        )
        assertEquals(listOf(1L, 7L), result.connections.map { it.version.writer?.event })
        assertTrue(result.connections.all { it.confidence == Confidence.VERIFIED })
        assertEquals(5, result.versions("a").size)
    }

    @Test
    fun followsCopiesAndReadModifyWriteWithoutTreatingStorageAsProof() {
        val result = graph(
            listOf(write), listOf(modify), listOf(read),
            listOf(read.copy(mode = AccessMode.SOURCE), write.copy(mode = AccessMode.DESTINATION, resource = "b")),
            listOf(read.copy(resource = "b")),
        )
        assertEquals(listOf(1L, 2L, 2L), result.connections.map { it.version.writer?.event })
        assertEquals(listOf(4L), result.connections.last().version.copies)
        assertTrue(result.connections.all { it.confidence == Confidence.PROBABLE })
    }

    @Test
    @Tag("gpuScaleTest")
    fun partialBufferWritesAndAliasConflicts() {
        val buffers = listOf(GpuResource("a", "Buffer"), GpuResource("b", "Buffer"))
        val whole = Region(size = 128)
        val upper = Region(offset = 64, size = 64)
        val result = graph(
            listOf(modify.copy(region = whole)), listOf(modify.copy(region = upper)),
            listOf(read.copy(region = Region(size = 64))), listOf(read.copy(region = upper)),
            listOf(read.copy(region = whole)), listOf(modify.copy(region = Region(size = 64))),
            listOf(read.copy(region = whole)), resources = buffers,
        )
        fun writers(event: Long) = result.connections.filter { it.consumer.event == event }.map { it.version.writer?.event }
        assertEquals(listOf(1L), writers(3))
        assertEquals(listOf(2L), writers(4))
        assertEquals(listOf(2L, 1L), writers(5))
        assertEquals(listOf(6L, 2L), writers(7))
        val shared = buffers.map { it.copy(allocations = listOf("heap")) }
        val aliased = graph(listOf(modify), listOf(modify.copy(resource = "b")), listOf(read), resources = shared)
        assertTrue(aliased.connections.isEmpty())
    }

    @Test
    fun reflectionWithoutDebugOrBuildNeverIdentifiesSource() {
        val generated = """
            [[vk::binding(2, 1)]] Texture2D<float4> input;
            [shader("compute")] void dispatch() {}
        """.trimIndent()
        val shader = compute.copy(sources = emptyList())
        val one = ShaderWorkspace(mapOf("generated.slang" to generated), "")
        assertEquals(Confidence.UNKNOWN, one.match(shader, "").confidence)
        assertEquals(null, one.match(shader, "").source)
        val ambiguous = ShaderWorkspace(mapOf("a/main.slang" to generated, "b/main.slang" to generated), "")
        assertEquals(Confidence.UNKNOWN, ambiguous.match(shader, "").confidence)
        val differentStage = shader.copy(stage = "Vertex")
        assertEquals(Confidence.UNKNOWN, one.match(differentStage, "").confidence)
        val stale = ShaderWorkspace(mapOf("compute.slang" to "$source ", "copy.slang" to source), "config")
        assertFalse(stale.match(compute, "config").current)
    }

    @Test
    fun requiresUnambiguousMappingAndTracksImportedRevisions() {
        val main = "import lib;\n$source"
        val lib = "struct Record {}"
        val shader = compute.copy(
            sourceIndex = 0,
            sources = listOf(DebugSource("/remote/src/main.slang", sourceDigest(main)), DebugSource("lib.slang", sourceDigest(lib))),
        )
        val files = mapOf("/local/src/main.slang" to main, "lib.slang" to lib)
        assertEquals(null, ShaderWorkspace(files, "current").match(shader, "current").verified)
        fun match(inputs: Map<String, String>, options: String = "current") =
            ShaderWorkspace(inputs, options, roots = SourceRoots("/remote", "/local")).match(shader, "current")
        assertTrue(match(files).current)
        assertFalse(match(files, "new defines").current)
        assertFalse(match(files + ("lib.slang" to "$lib ")).current)
        assertEquals(Confidence.UNKNOWN, match(files + ("/copy/src/main.slang" to main)).confidence)
        assertEquals(Confidence.UNKNOWN, match(mapOf("main.slang" to source)).confidence)
        val artifact = ShaderWorkspace(emptyMap(), "", mapOf("generated.spv" to "exact"))
        val binary = artifact.match(compute.copy(binary = "exact", sources = emptyList()), "")
        assertEquals(Confidence.VERIFIED, binary.confidence)
        assertEquals(null, binary.source)
    }
}
