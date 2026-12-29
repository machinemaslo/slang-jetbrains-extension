package slanglsp.gpu.runtime

import com.intellij.testFramework.LightVirtualFile
import com.intellij.mcpserver.McpExpectedError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slanglsp.analysis.sourceDigest
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.bindingRows
import slanglsp.mcp.GpuQuery
import slanglsp.mcp.resolveCapture
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.CaptureHeader
import slanglsp.renderdoc.CaptureMetadata
import slanglsp.renderdoc.DebugSource
import slanglsp.renderdoc.DescriptorSlot
import slanglsp.renderdoc.FrameAnalysis
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.Region
import slanglsp.renderdoc.ReplaySupport
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.ShaderModule

@Tag("gpu")
@Tag("platform")
internal class RuntimeBufferTest {
    private val source = """
        struct Tile { float scale; float4 tint; float weight; };
        [[vk::binding(1, 0)]] StructuredBuffer<Tile> records;
        [shader("compute")] void dispatch() { let x = records[0].tint; }
    """.trimIndent()

    private val binding = Binding(
        "read", "records", 0, 1, record = "Tile", stride = 48,
        offsets = mapOf("scale" to 0L, "tint" to 16L, "weight" to 32L),
    )
    private val read = ResourceAccess(
        "buffer", AccessMode.READ, "CS_Resource", shader = "shader", slot = 1, space = 0,
        region = Region(offset = 96, size = 480), stride = 48,
    )

    private fun fragment(access: ResourceAccess, current: Boolean = true, copies: Int = 1): RuntimeFragment {
        val file = LightVirtualFile("tiles.slang", source)
        val shader = ShaderModule(
            stage = "Compute", entry = "dispatch", sources = listOf(DebugSource(file.path, sourceDigest(source))),
            bindings = listOf(binding),
        )
        val frame = FrameAnalysis(
            shaders = mapOf("shader" to shader), resources = listOf(GpuResource("buffer", "Buffer", size = 960)),
            events = listOf(FrameEvent(5, accesses = List(copies) { access }, shaders = listOf("shader"))),
        )
        val capture = CaptureMetadata(
            CaptureHeader("Vulkan", "", ReplaySupport.SUPPORTED), "capture", null, null, null, null, false,
            null, null, 0, 1, setOf("Compute"), true, frame,
        )
        val workspace = ShaderWorkspace(mapOf(file.path to source), if (current) "config" else "new")
        val versions = ResourceVersions(capture, workspace, "config")
        return runtimeFragment(
            "frame.rdc", 0, versions, mapOf(file.path to RuntimeSource(file, ShaderSource(file.path, source))),
        )
    }

    @Test
    fun editingAnIndependentEntryPreservesTheOtherFileAndItsChoices() {
        val frame = fragment(read)
        val first = frame.files.values.single().file
        val second = LightVirtualFile("other.slang", "$source\n// other")
        val shader = frame.frame.shaders.getValue("shader").copy(
            sources = listOf(DebugSource(second.path, sourceDigest("$source\n// other"))),
        )
        val analysis = frame.frame.copy(
            shaders = frame.frame.shaders + ("other" to shader),
            events = frame.frame.events + FrameEvent(6, shaders = listOf("other")),
        )
        val history = CaptureHistory(frame.versions.capture.copy(analysis = analysis))
        val stable = RuntimeSource(first, ShaderSource(first.path, source))
        fun map(text: String, previous: RuntimeFragment? = null): RuntimeFragment {
            val changed = RuntimeSource(second, ShaderSource(second.path, text))
            val workspace = ShaderWorkspace(emptyMap(), "config", prepared = listOf(stable.source, changed.source))
            val versions = ResourceVersions(history, workspace, "config", previous?.versions)
            return runtimeFragment("frame", 0, versions, mapOf(first.path to stable, second.path to changed), previous = previous)
        }
        val original = map("$source\n// other")
        assertEquals(2, original.files.size)
        val edited = map("$source\n// changed", original)
        assertEquals(setOf(first.path), edited.files.keys)
        assertSame(original.declarations, edited.declarations)
        assertSame(original.bufferSources, edited.bufferSources)
        assertEquals(original.entries["shader"], edited.entries["shader"])
        assertEquals(null, edited.entries["other"])
        assertTrue(edited.files[first.path] === original.files[first.path])
        val restored = map("$source\n// other", edited)
        assertEquals(2, restored.files.size)
        assertTrue(restored.files[first.path] === original.files[first.path])
        assertTrue(restored.files[second.path] !== original.files[second.path])
        val old = RuntimeSnapshot(mapOf("frame" to original))
        assertEquals(setOf(second.path), old.changedFiles(mapOf("frame" to edited)))
        val requested = mutableSetOf<String>()
        val hidden = old.retaining(emptyMap(), requested)
        assertTrue(requested.isEmpty())
        assertEquals(null, hidden.files[first.path])
        assertEquals(setOf(first.path), requested)
    }

    @Test
    fun mergingCapturesSharesSitesAndKeepsOriginalAccessOrdinals() {
        val frame = fragment(read)
        val files = listOf("b", "a", "c").associateWith { path ->
            val row = frame.files.values.single()
            runtimeFragment(path, 0, frame.versions, mapOf(row.file.path to RuntimeSource(
                row.file, ShaderSource(row.file.path, source),
            )))
        }
        val merged = RuntimeSnapshot(files).files.values.single()
        val offset = source.indexOf("records")
        val sites = merged.sites.getValue(offset) as OrderedSites
        assertEquals(listOf("a", "b", "c"), sites.map { it.path })
        for (part in sites.parts) {
            assertTrue(part === files.getValue(part.path).files.values.single().sites[offset])
        }
        val choices = merged.choices.getValue(offset)
        val eligible = choices.eligible(Inspection.BUFFER) { it != "b" }
        assertEquals(listOf(CapturedSite("a", 5, 0), CapturedSite("c", 5, 0)), eligible)
        assertEquals(1, choices.position(CapturedSite("c", 5, 0), eligible))
        val snapshot = RuntimeSnapshot(files)
        val other = files.getValue("b").copy(files = files.getValue("b").files + ("extra" to frame.files.values.single()))
        val next = files + ("b" to other)
        val changed = snapshot.changedFiles(next)
        assertEquals(setOf("extra"), changed)
        val updated = snapshot.updated(next, 2, SourceRoots(), changed)
        assertSame(snapshot.files.values.single(), updated.files[frame.files.keys.single()])
        assertSame(frame.files.values.single(), updated.files["extra"])
    }

    @Test
    fun overlappingBindingsMergeWithoutLosingOrdinalsOrCaptureContext() {
        val events = List(1025) { FrameEvent(it * 3L + 1) }
        fun sites(path: String, ordinal: Int): RecordedSiteSet {
            val recorded = RecordedSites(events)
            for (index in events.indices) recorded.append(index, ordinal)
            return RecordedSiteSet(path, recorded, Inspection.BUFFER)
        }
        val buckets = SiteBuckets()
        val zero = sites("a", 0)
        for (part in listOf(sites("a", 1), zero, zero, sites("b", 2))) {
            for (offset in 1..32) buckets.add(offset, part)
        }
        buckets.add(33, zero)
        val merged = buckets.build()
        val choices = indexSites(merged, emptyMap(), emptyMap()) { Inspection.BUFFER }
        val rows = choices.getValue(1)
        for (offset in 2..32) {
            assertSame(merged.getValue(1), merged.getValue(offset))
            assertSame(rows, choices.getValue(offset))
        }
        assertEquals(1025, choices.getValue(33).size)
        assertEquals(3075, rows.size)
        assertEquals(2050, rows.events.size)
        assertEquals(1025, rows.eligible(Inspection.BUFFER) { it == "b" }.size)
        val exact = CapturedSite("a", 3073, 1)
        assertEquals(2049, rows.position(exact))
        assertEquals(listOf(exact), rows.context(exact))
        assertEquals(listOf(exact.copy(ordinal = 0), exact), rows.context(exact.copy(ordinal = -1)))
        assertEquals(2050, rows.context(exact.copy(event = 2))?.size)
        assertEquals(null, rows.context(exact.copy(path = "unknown")))
        val routes = RouteRows()
        routes.add(null, listOf(4, 2, 7))
        routes.add(null, listOf(2, 6, 4))
        assertEquals(listOf(4L, 2L, 7L, 6L), routes.groups("a").single().events)
    }

    @Test
    fun onlyReadModifyWriteSamplesCanSwitchPhase() {
        val site = CapturedSite("frame.rdc", 5, 0)
        val frame = fragment(read.copy(mode = AccessMode.MODIFY))
        val before = frame.selection(site, beforeModification = true)
        val after = frame.selection(site)
        assertTrue(before.beforeModification)
        assertFalse(after.beforeModification)
        assertEquals(before.copy(beforeModification = false), after)
        assertTrue(CaptureChoice(frame, site, before.beforeModification).before)
        assertFalse(CaptureChoice(frame, site, after.beforeModification).before)
        val input = fragment(read)
        assertFalse(input.selection(site, beforeModification = true).beforeModification)
        assertTrue(CaptureChoice(input, site).before)
    }

    @Test
    fun mergedRoutesCountDistinctCaptureEventsAcrossDirections() {
        val routes = RouteRows()
        routes.add(null, listOf(5L, 5L, 6L))
        routes.add(null, listOf(5L), outgoing = true)
        val groups = routes.groups("a") + routes.groups("b")
        assertEquals(listOf(5L, 6L), groups.first().events)
        assertEquals(listOf(false, true, false, true), groups.map { it.outgoing })
        val rows = RuntimeFile(
            LightVirtualFile("test.slang"), emptyMap(), emptySet(), emptyMap(), emptyMap(),
            routes = mapOf(0 to groups),
        ) { null }
        assertEquals(4, rows.eventCounts[0])
    }

    @Test
    fun identicalCapturesRequireAnInstanceAndCursorsExpireOnRemap() {
        val first = fragment(read, copies = 101)
        val second = first.copy(refresh = 1)
        val captures = listOf(first, second)
        assertThrows(McpExpectedError::class.java) { resolveCapture(captures, first.digest) }
        assertSame(second, resolveCapture(captures, second.instance))
        assertSame(first, resolveCapture(listOf(first), first.digest))
        val page = GpuQuery(first, true).layouts("buffer")
        val cursor = page.getValue("cursor") as String
        val last = GpuQuery(first, true).layouts("buffer", cursor)
        assertEquals(false, last["truncated"])
        assertEquals(100, ((last["items"] as List<*>).single() as Map<*, *>)["ordinal"])
        assertThrows(McpExpectedError::class.java) { GpuQuery(second, true).layouts("buffer", cursor) }
    }

    @Test
    fun heapAccessUsesItsDisplayPortWithoutInventingARegister() {
        val access = read.copy(slot = -1, space = -1, groupIndex = 65, portIndex = 3)
        val frame = fragment(access, copies = 2)
        val event = frame.frame.events.single().copy(descriptors = listOf(DescriptorSlot(65, 3)))
        val capture = frame.versions.capture.copy(analysis = frame.frame.copy(events = listOf(event)))
        val updated = frame.copy(versions = ResourceVersions(capture, ShaderWorkspace(emptyMap(), ""), ""))
        val rows = CaptureChoice(updated, CapturedSite("frame.rdc", event.id, -1)).bindingRows()
        assertEquals(listOf(0, 1), rows.map { it.choice?.site?.ordinal })
        assertTrue(updated.declarations.isEmpty())
    }

    @Test
    fun expandedBindingRowsKeepEveryOrdinalAndUnmatchedSelection() {
        val frame = fragment(read)
        val event = frame.frame.events.single().copy(
            accesses = List(4) { read } + read.copy(slot = 1L shl 32),
            descriptors = listOf(DescriptorSlot(slot = 1), DescriptorSlot(slot = 0)),
        )
        val capture = frame.versions.capture.copy(analysis = frame.frame.copy(events = listOf(event)))
        val updated = frame.copy(versions = ResourceVersions(capture, ShaderWorkspace(emptyMap(), ""), ""))
        val rows = CaptureChoice(updated, CapturedSite("frame.rdc", event.id, 4)).bindingRows()
        assertEquals(listOf(0, 1, 2, 3, null, 4), rows.map { it.choice?.site?.ordinal })
        assertEquals(5, rows.selection)
    }

    @Test
    fun invalidatingOneOfFiveCapturesDoesNotEnumeratePreparedFiles() {
        val frame = fragment(read)
        val row = frame.files.values.single()
        val captures = (1..5).associate { id ->
            "frame$id" to frame.copy(files = mapOf("file$id" to row, "shared" to row))
        }
        val prepared = object : AbstractMap<String, RuntimeFile>() {
            override val entries: Set<Map.Entry<String, RuntimeFile>>
                get() = error("Invalidation must not copy or scan the file map")

            override fun get(key: String) = row.takeIf { key.startsWith("file") || key == "shared" }
        }
        val snapshot = RuntimeSnapshot(captures, preparedFiles = prepared)
        val visible = snapshot.retaining(captures - "frame1")
        assertEquals(null, visible.files["file1"])
        assertEquals(null, visible.files["shared"])
        assertTrue(visible.files["file2"] === row)
        assertTrue(snapshot.files["file1"] === row)
    }

    @Test
    fun inspectionUsesTheRecordedSideOfEachAccess() {
        val site = CapturedSite("frame.rdc", 5, 0)
        fun choice(mode: AccessMode, before: Boolean = false) =
            CaptureChoice(fragment(read.copy(mode = mode)), site, before)

        assertTrue(choice(AccessMode.READ).before)
        assertTrue(choice(AccessMode.SOURCE).before)
        assertFalse(choice(AccessMode.WRITE, true).before)
        assertFalse(choice(AccessMode.DESTINATION, true).before)
        assertFalse(choice(AccessMode.MODIFY).before)
        assertTrue(choice(AccessMode.MODIFY, true).before)
    }

    @Test
    fun identicalAccessesKeepEventLocalOrdinalsForLayoutsAndFindings() {
        val observations = fragment(read, copies = 2).files.values.single().buffers.getValue(source.indexOf("Tile"))
        assertEquals(setOf(0, 1), observations.map { it.reference.access.ordinal }.toSet())
        assertTrue(observations.all { it.reference.access.offset == 96L && it.reference.access.size == 480L })
        val invalid = fragment(read.copy(stride = 64), copies = 2).files.values.single()
        assertEquals(setOf(0, 1), invalid.findings.values.single().map { it.reference.access.ordinal }.toSet())
    }

    @Test
    fun derivesCountsFromAccessedRangeAndProtectsObservedFields() {
        val fragment = fragment(read)
        assertEquals(5L, fragment.queries.history("buffer").single().id)
        val file = fragment.files.values.single()
        val record = file.buffers.getValue(source.indexOf("Tile")).single()
        assertEquals(10L, record.count)
        assertEquals(96L, record.offset)
        assertEquals(32L, record.offsets["weight"])
        assertTrue(source.indexOf("records") in file.used)
        assertTrue(source.indexOf("tint") in file.used)
        assertFalse(source.indexOf("float4") in file.used)
        assertEquals(null, record.copy(bytes = 481).count)
    }

    @Test
    fun withholdsLayoutForStaleBoundOnlyOrConflictingEvidence() {
        assertTrue(fragment(read, current = false).files.isEmpty())
        val bound = fragment(read.copy(evidence = "bound")).files.values.single()
        assertTrue(bound.buffers.isEmpty())
        assertFalse(source.indexOf("records") in bound.used)
        assertTrue(fragment(read.copy(stride = 64)).files.values.single().buffers.isEmpty())
    }
}
