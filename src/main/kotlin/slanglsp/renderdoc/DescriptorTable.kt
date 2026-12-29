package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter

internal class DescriptorSummary(val space: Int?, val active: Int)

/** Keep only integer columns and a local string dictionary until a binding is inspected. */
internal class DescriptorTable(
    private val columns: IntArray,
    private val strings: List<String>,
    val summary: DescriptorSummary,
) : AbstractList<DescriptorSlot>() {
    override val size = columns.size / WIDTH

    fun spaceAt(index: Int) = columns[index * WIDTH]

    fun slotAt(index: Int) = columns[index * WIDTH + 1]

    override fun get(index: Int): DescriptorSlot {
        require(index in indices)
        val start = index * WIDTH
        return DescriptorSlot(
            columns[start], columns[start + 1], columns[start + 2],
            strings[columns[start + 3]], strings[columns[start + 4]], strings[columns[start + 5]],
            strings[columns[start + 6]], strings[columns[start + 7]],
        )
    }
}

private const val WIDTH = 8
private val slotAdapter = Gson().getAdapter(DescriptorSlot::class.java)

/** Used by both worker replies and cached frames. Never perform IO or JSON parsing on popup access. */
internal class DescriptorAdapter : TypeAdapter<List<DescriptorSlot>>() {
    override fun read(reader: JsonReader): List<DescriptorSlot> {
        reader.beginArray()
        if (!reader.hasNext()) {
            reader.endArray()
            return emptyList()
        }
        val ids = linkedMapOf<String, Int>()
        fun id(value: String) = ids.getOrPut(value) { ids.size }
        var columns = IntArray(WIDTH * 8)
        var cursor = 0
        var space: Int? = null
        var active = 0
        while (reader.hasNext()) {
            val slot = slotAdapter.read(reader)
            if (cursor == 0) space = slot.space
            if (space != slot.space) space = null
            if (slot.status == "accessed") active++
            if (cursor == columns.size) columns = columns.copyOf(cursor * 2)
            columns[cursor++] = slot.space
            columns[cursor++] = slot.slot
            columns[cursor++] = slot.count
            columns[cursor++] = id(slot.kind)
            columns[cursor++] = id(slot.status)
            columns[cursor++] = id(slot.category)
            columns[cursor++] = id(slot.address)
            columns[cursor++] = id(slot.sampler)
        }
        reader.endArray()
        return DescriptorTable(columns.copyOf(cursor), ids.keys.toList(), DescriptorSummary(space, active))
    }

    override fun write(writer: JsonWriter, value: List<DescriptorSlot>) {
        writer.beginArray()
        for (slot in value) slotAdapter.write(writer, slot)
        writer.endArray()
    }
}
