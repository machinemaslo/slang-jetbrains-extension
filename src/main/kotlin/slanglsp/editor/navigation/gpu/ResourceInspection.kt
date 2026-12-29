package slanglsp.editor.navigation.gpu

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.gpu.runtime.binding
import slanglsp.gpu.runtime.invalidOffset
import slanglsp.renderdoc.DescriptorTable
import slanglsp.renderdoc.FrameEvent
import slanglsp.renderdoc.ImageRequest
import slanglsp.renderdoc.QueryKind
import slanglsp.renderdoc.RenderDocOperation
import slanglsp.renderdoc.ReplayQuery
import slanglsp.renderdoc.ShaderReplacement
import slanglsp.renderdoc.TexturePreviews

internal fun CaptureChoice.imageRequest(large: Boolean): ImageRequest {
    val a = checkNotNull(access)
    return ImageRequest(a.resource, event.id, before, a.region.mip, a.region.layer, a.view, a.component, large = large)
}

internal suspend fun CaptureChoice.sample(
    project: Project,
    replacement: ShaderReplacement? = null,
    record: Long = 0,
): String = sampleRecord(project, replacement, record).text

internal class RecordSample(
    val text: String, val fields: Map<String, String>, val count: Long, val tree: RecordTree? = null,
)

internal class RecordWindow(length: Long, stride: Int, record: Long) {
    val records = length / stride
    private val capacity = 65536 / stride
    val first = record / capacity * capacity
    val bytes = minOf(records - first, capacity.toLong()).toInt() * stride
}

internal suspend fun CaptureChoice.sampleRecord(
    project: Project, replacement: ShaderReplacement? = null, record: Long = 0, allowRaw: Boolean = false,
    compare: Boolean = false, changedOnly: Boolean = false,
): RecordSample = withContext(Dispatchers.IO) {
    val a = checkNotNull(access)
    val length = a.region.size.takeIf { it > 0 } ?: (checkNotNull(resource).size - a.region.offset)
    val binding = fragment.frame.shaders[a.shader]?.binding(a)
    if (binding?.kind == "constant" && record != 0L) throw IOException()
    val layout = binding.boundLayout(a.stride, length)?.takeIf { binding?.invalidOffset() == null }
    if (layout == null && (!allowRaw || record != 0L)) throw IOException()
    val stride = layout?.stride ?: minOf(length, 256L).toInt()
    if (stride !in 1..65536 || record !in 0 until length / stride) throw IOException()
    val window = RecordWindow(if (layout == null || binding?.kind == "constant") stride.toLong() else length, stride, record)
    val first = if (replacement == null) window.first else record
    val query = ReplayQuery(QueryKind.BUFFER, event = event.id, before = before, resource = a.resource,
        offset = a.region.offset + first * stride, count = if (replacement == null) window.bytes else stride,
        compare = compare && !before && layout != null)
    val service = project.service<TexturePreviews>()
    val data = if (replacement == null) service.inspect(site.path, fragment.digest, query)
        else service.preview(site.path, fragment.digest, RenderDocOperation.Detail(query, replacement))
    val page = data.page ?: throw IOException()
    val bytes = page.bytes
    if (layout == null) {
        val raw = hexRows(bytes, a.region.offset).joinToString("\n", postfix = "\n") { it.joinToString("   ") }
        return@withContext RecordSample(raw, emptyMap(), 1)
    }
    val values = BufferRecords(layout, bytes, page.priorBytes, first)
    val selected = (record - first).toInt()
    val fields = mutableMapOf<String, String>()
    val duplicates = hashSetOf<String>()
    val count = window.records
    val tree = if (allowRaw) RecordTree(values, selected, changedOnly && query.compare) else null
    val text = buildString {
        appendLine(message("vision.stride", layout.stride, count))
        for (i in layout.fieldOrder) {
            val field = layout.fields[i]
            val value = values.field(selected, i, if (tree == null) -1 else 16)
            if (fields.put(field.name, value) != null) duplicates.add(field.name)
            if (tree == null) appendLine("+${field.offset}   ${field.name}   $value")
            else tree.add(i, field, value)
        }
    }
    RecordSample(text, fields - duplicates, count, tree)
}

internal class DescriptorRow(val cells: Array<String>, val choice: CaptureChoice?)

internal fun CaptureChoice.synchronizedRanges(): String? {
    val link = fragment.producers[event.id]?.singleOrNull {
        it.consumer.ordinal == site.ordinal && it.synchronizedBytes.isNotEmpty()
    } ?: return null
    val ranges = link.synchronizedBytes.joinToString(", ", limit = 16) { "${it.offset}–${it.offset + it.size - 1}" }
    return message("vision.synchronized", link.version.event, ranges)
}

/** Only format visible rows. Access ordinals remain independent of display text and sort order. */
internal class BindingRows(private val owner: CaptureChoice, val detail: FrameEvent = owner.event) : AbstractList<DescriptorRow>() {
    private val slots = detail.descriptors
    private var positions = IntArray(slots.size + 1)
    private var ordinals = IntArray(positions.size)
    var selection = -1
        private set
    override var size = 0
        private set

    private fun append(index: Int, ordinal: Int) {
        if (size == positions.size) {
            positions = positions.copyOf(size * 2)
            ordinals = ordinals.copyOf(positions.size)
        }
        val selectFirst = owner.site.ordinal < 0 && detail.push.isEmpty()
        if (selection < 0 && ordinal >= 0 && (ordinal == owner.site.ordinal || selectFirst)) selection = size
        positions[size] = index
        ordinals[size++] = ordinal
    }

    init {
        fun key(space: Int, slot: Int) = (space.toLong() shl 32) or (slot.toLong() and 0xffffffffL)
        val accesses = owner.event.accesses
        val heads = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
        val next = IntArray(accesses.size)
        // Reverse insertion keeps matching ordinals in their original order, including duplicates.
        for (ordinal in accesses.indices.reversed()) {
            val access = accesses[ordinal]
            if (access.port !in 0..Int.MAX_VALUE.toLong() ||
                access.groupIndex < -1 || access.groupIndex == -1 && access.space !in 0..Int.MAX_VALUE.toLong()
            ) continue
            next[ordinal] = heads.put(key(access.group, access.port.toInt()), ordinal)
        }
        for (index in slots.indices) {
            val address = if (slots is DescriptorTable) key(slots.spaceAt(index), slots.slotAt(index))
                else slots[index].let { key(it.space, it.slot) }
            appendMatches(index, heads.get(address), next)
        }
        if (owner.access != null && selection < 0) append(-1, owner.site.ordinal)
    }

    private fun appendMatches(index: Int, first: Int, next: IntArray) {
        var ordinal = first
        if (ordinal < 0) append(index, -1)
        while (ordinal >= 0) {
            append(index, ordinal)
            ordinal = next[ordinal]
        }
    }

    fun choiceAt(index: Int): CaptureChoice? {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        return ordinals[index].takeIf { it >= 0 }?.let(owner::at)
    }

    override fun get(index: Int): DescriptorRow {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        val slot = slots.getOrNull(positions[index])
        if (slot == null) {
            val access = checkNotNull(owner.access)
            return DescriptorRow(arrayOf(access.address, access.evidence, access.mode.name, access.resource), owner)
        }
        val address = slot.address.ifBlank { "${slot.space}:${slot.slot}" }
        val choice = choiceAt(index)
        if (choice == null) {
            val block = detail.push.singleOrNull {
                if (it.groupIndex >= 0) it.groupIndex == slot.space && it.portIndex == slot.slot
                else it.groupIndex == -1 && it.space == slot.space.toLong() && it.slot == slot.slot.toLong()
            }
            return DescriptorRow(arrayOf(address, slot.typeLabel(), slot.stateLabel(), block?.name.orEmpty()), null)
        }
        val access = checkNotNull(choice.access)
        val text = owner.fragment.declarations[access]?.let {
            val code = owner.fragment.reviewSources[it.path] ?: return@let null
            val start = code.lastIndexOf('\n', it.fact.offset) + 1
            code.substring(start, code.indexOf('\n', it.fact.offset).takeIf { end -> end >= 0 } ?: code.length).trim()
        }
        return DescriptorRow(arrayOf(address, slot.typeLabel(), access.mode.name, text.orEmpty()), choice)
    }
}

internal fun CaptureChoice.bindingRows() = BindingRows(this)
