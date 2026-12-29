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

@org.jetbrains.annotations.TestOnly
internal suspend fun CaptureChoice.sample(
    project: Project,
    replacement: ShaderReplacement? = null,
    record: Long = 0,
): String = withContext(Dispatchers.IO) {
    val a = checkNotNull(access)
    val length = a.region.size.takeIf { it > 0 } ?: (checkNotNull(resource).size - a.region.offset)
    val binding = fragment.frame.shaders[a.shader]?.binding(a)
    if (binding?.kind == "constant" && record != 0L) throw IOException()
    val layout = binding.boundLayout(a.stride, length)?.takeIf { binding?.invalidOffset() == null } ?: throw IOException()
    val stride = layout.stride
    if (stride !in 1..65536 || record !in 0 until length / stride) throw IOException()
    val query = ReplayQuery(
        QueryKind.BUFFER, event = event.id, before = before, resource = a.resource,
        offset = a.region.offset + record * stride, count = stride,
    )
    val service = project.service<TexturePreviews>()
    val data = if (replacement == null) service.inspect(site.path, fragment.digest, query)
        else service.preview(site.path, fragment.digest, RenderDocOperation.Detail(query, replacement))
    val page = data.page ?: throw IOException()
    val values = BufferRecords(layout, page.bytes, null, record)
    layout.fieldOrder.joinToString("\n", prefix = message("vision.stride", stride, length / stride) + "\n") { i ->
        val field = layout.fields[i]
        "+${field.offset}   ${field.name}   ${values.field(0, i)}"
    }
}

internal class DescriptorRow(val choice: CaptureChoice?)

internal fun CaptureChoice.synchronizedRanges(): String? {
    val link = fragment.producers[event.id]?.singleOrNull {
        it.consumer.ordinal == site.ordinal && it.synchronizedBytes.isNotEmpty()
    } ?: return null
    val ranges = link.synchronizedBytes.joinToString(", ", limit = 16) { "${it.offset}–${it.offset + it.size - 1}" }
    return message("vision.synchronized", eventLabel(link.version.event), ranges)
}

/** Keep access ordinals in descriptor order, including empty slots and duplicate accesses. */
internal class BindingRows(private val owner: CaptureChoice, private val detail: FrameEvent = owner.event) : AbstractList<DescriptorRow>() {
    private val slots = detail.descriptors
    private var ordinals = IntArray(slots.size + 1)
    private val unmatched: Int
    var selection = -1
        private set
    override var size = 0
        private set

    private fun append(ordinal: Int) {
        if (size == ordinals.size) {
            ordinals = ordinals.copyOf(size * 2)
        }
        val selectFirst = owner.site.ordinal < 0 && detail.push.isEmpty()
        if (selection < 0 && ordinal >= 0 && (ordinal == owner.site.ordinal || selectFirst)) selection = size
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
            appendMatches(heads.get(address), next)
        }
        unmatched = if (owner.access != null && selection < 0) size else -1
        if (unmatched >= 0) append(owner.site.ordinal)
    }

    private fun appendMatches(first: Int, next: IntArray) {
        var ordinal = first
        if (ordinal < 0) append(-1)
        while (ordinal >= 0) {
            append(ordinal)
            ordinal = next[ordinal]
        }
    }

    override fun get(index: Int): DescriptorRow {
        if (index !in indices) throw IndexOutOfBoundsException(index)
        if (index == unmatched) return DescriptorRow(owner)
        return DescriptorRow(ordinals[index].takeIf { it >= 0 }?.let(owner::at))
    }
}

internal fun CaptureChoice.bindingRows() = BindingRows(this)
