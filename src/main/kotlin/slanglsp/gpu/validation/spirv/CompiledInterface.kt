package slanglsp.gpu.validation.spirv

import com.intellij.openapi.progress.ProgressManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.MAX_INTERFACE_BYTES
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.gpu.validation.buffers.scalarBytes
import slanglsp.gpu.validation.descriptors.uniqueDescriptors
import slanglsp.gpu.validation.interfaces.locations
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature

/** Reuse a build's indices across variants' publication cycles and multiple configured links. */
internal class CompiledInterface(
    module: ShaderModule,
    val pushConstants: PushConstants? = null,
    reserved: Set<Long> = emptySet(),
) {
    val stage = module.stage
    val inputs = module.inputs.locations(if (stage == "Pixel") reserved else emptySet())
    val outputs = module.outputs.locations(if (stage == "Vertex") reserved else emptySet())
    val descriptors = module.uniqueDescriptors(includeArrays = true)
    private val addresses: Map<String, Address.Vulkan?> = buildMap {
        for ((address, binding) in descriptors) {
            if (binding == null || binding.name.isEmpty()) continue
            put(binding.name, address.takeUnless { binding.name in this || binding.count != 1L })
        }
        // A colliding binding is absent from the index but still makes its name ambiguous.
        for (binding in module.bindings) {
            val address = get(binding.name) ?: continue
            if (descriptors[address] !== binding) put(binding.name, null)
        }
    }

    fun bufferAddress(name: String) = addresses[name]

    fun bufferStride(address: Address.Vulkan): Long? {
        val binding = descriptors[address] ?: return null
        if (addresses[binding.name] != address || binding.resourceKind != "Buffer") return null
        if (binding.resourceType != "StructuredBuffer" && binding.resourceType != "RWStructuredBuffer") return null
        return binding.stride.takeIf { it > 0 }
    }

    private val records = buildMap {
        for ((name, address) in addresses) {
            ProgressManager.checkCanceled()
            val binding = descriptors[address ?: continue] ?: continue
            if (binding.resourceKind == "Buffer") put(name, BufferRecord.create(binding, compiled = true))
        }
    }

    val estimatedBytes = 512L * (module.inputs.size + module.outputs.size + descriptors.size) +
        records.values.sumOf { it?.estimatedBytes ?: 0L } +
        module.bindings.sumOf { 2L * it.name.length + 256L * it.fields.size }

    fun record(name: String) = records[name]
}

/** Read only the declarations of one compiler-produced SPIR-V entry. Never infer locations from semantics. */
internal fun compiledInterface(bytes: ByteArray, entry: String, stage: String): CompiledInterface? {
    if (bytes.size !in 20..MAX_INTERFACE_BYTES || bytes.size % 4 != 0) return null
    val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    if (words[0] != 0x07230203 || words[1] !in 0x10000..0x10600 ||
        words[1] and 255 != 0 || words[3] <= 0 || words[4] != 0
    ) return null
    val execution = when (stage) {
        "vertex" -> 0
        "fragment" -> 4
        "compute" -> 5
        else -> return null
    }
    return ModuleDeclarations(words).read(entry, execution)
}

private class ModuleDeclarations(private val words: IntBuffer) {
    private class Decorations {
        var location = -1
        var set = -1
        var slot = -1
        var stride = -1
        var builtIn = false
        var packed = false

        /** A duplicate decoration cannot establish a unique location, binding or stride. */
        fun record(kind: Int, value: Int): Boolean {
            if (value < 0) return false
            when (kind) {
                6 -> if (stride < 0 && value > 0) stride = value else return false
                11 -> builtIn = true
                30 -> if (location < 0) location = value else return false
                31 -> if (!packed && value <= 3) packed = true else return false
                33 -> if (slot < 0) slot = value else return false
                34 -> if (set < 0) set = value else return false
            }
            return true
        }
    }

    private val decorations = hashMapOf<Int, Decorations>()
    private val blocks = hashSetOf<Int>()
    private val decoratedStructs = hashSetOf<Int>()
    private val memberOffsets = hashMapOf<Pair<Int, Int>, Int>()
    private val matrixStrides = hashMapOf<Pair<Int, Int>, Int>()
    private val matrixOrders = hashMapOf<Pair<Int, Int>, Int>()
    // Type DAGs and repeated descriptors can expand far beyond the declaration stream.
    private var remainingMembers = 8192
    private var remainingWords = 65536
    private var remainingLocations = 4096
    private val reserved = hashSetOf<Long>()
    private val names = hashMapOf<Int, String>()
    private val members = hashMapOf<Pair<Int, Int>, String>()
    private val types = hashMapOf<Int, Int>()
    private val constants = hashMapOf<Int, Int>()
    private val variables = mutableListOf<Int>()
    private val active = hashSetOf<Int>()

    private fun name(start: Int, end: Int): String {
        val text = StringBuilder()
        for (index in start until end) {
            val word = words[index]
            for (shift in 0..24 step 8) {
                val char = word ushr shift and 255
                if (char == 0) return text.toString()
                if (char !in 32..126 || text.length >= 256) return ""
                text.append(char.toChar())
            }
        }
        return ""
    }

    fun read(entry: String, execution: Int): CompiledInterface? {
        var cursor = 5
        var matched = false
        val ids = hashSetOf<Int>()
        fun define(id: Int) = id in 1 until words[3] && ids.add(id)
        while (cursor < words.limit()) {
            ProgressManager.checkCanceled()
            val i = cursor
            val size = words[i] ushr 16
            val op = words[i] and 65535
            if (size == 0 || i + size > words.limit()) return null
            cursor += size
            when (op) {
                5 -> {
                    // Slang can repeat OpName for the same local after each assignment.
                    if (size < 3) return null
                    val value = name(i + 2, cursor)
                    val previous = names.put(words[i + 1], value)
                    if (previous != null && (value.isEmpty() || previous != value)) return null
                }
                6 -> if (size < 4 || members.put(words[i + 1] to words[i + 2], name(i + 3, cursor)) != null) return null
                15 -> {
                    if (matched || size < 4 || words[i + 1] != execution || words[i + 2] !in 1 until words[3]) return null
                    // SPIR-V 1.4 and later also list the statically used descriptor variables.
                    val end = (i + 3 until cursor).firstOrNull { words[it] ushr 24 == 0 } ?: return null
                    // Slang normally renames the sole exported entry to main.
                    val exported = name(i + 3, end + 1)
                    if (exported != "main" && exported != entry) return null
                    for (index in end + 1 until cursor) {
                        if (words[index] !in 1 until words[3] || !active.add(words[index])) return null
                    }
                    matched = true
                }
                21, 22, 23, 24, 25, 26, 28, 29, 30, 32 -> {
                    if (size < 2 || !define(words[i + 1])) return null
                    types[words[i + 1]] = i
                }
                43 -> {
                    if (size < 4 || !define(words[i + 2])) return null
                    constants[words[i + 2]] = i
                }
                54 -> return if (matched && size == 5) reflect(entry, execution) else null
                59 -> {
                    if (size !in 4..5 || variables.size >= 1024 || !define(words[i + 2])) return null
                    variables.add(i)
                }
                71 -> {
                    if (size < 3) return null
                    val id = words[i + 1]
                    when (val kind = words[i + 2]) {
                        2 -> if (size != 3 || !blocks.add(id)) return null
                        6, 11, 30, 31, 33, 34 -> {
                            if (size != 4 || !decorations.getOrPut(id) { Decorations() }.record(kind, words[i + 3])) return null
                        }
                    }
                }
                72 -> {
                    if (size < 4) return null
                    val key = words[i + 1] to words[i + 2]
                    decoratedStructs.add(key.first)
                    when (val decoration = words[i + 3]) {
                        4, 5 -> if (size != 4 || matrixOrders.put(key, decoration) != null) return null
                        7 -> if (size != 5 || matrixStrides.put(key, words[i + 4]) != null) return null
                        35 -> if (size != 5 || memberOffsets.put(key, words[i + 4]) != null) return null
                    }
                }
                73, 74, 75 -> return null // Decoration groups
            }
        }
        return null
    }

    private fun type(id: Int, op: Int, size: Int): Int? =
        types[id]?.takeIf { words[it] == (size shl 16 or op) }

    private fun numeric(id: Int, signature: Boolean = false): Pair<String, Int>? {
        val vector = type(id, 23, 4)
        val scalar = if (vector == null) id else words[vector + 2]
        val count = if (vector == null) 1 else words[vector + 3]
        if (vector != null && count !in 2..4) return null
        val integer = type(scalar, 21, 4)
        val floatWidth = type(scalar, 22, 3)?.let { words[it + 2] }
        val kind = when {
            integer != null && words[integer + 2] == 32 && words[integer + 3] in 0..1 ->
                if (words[integer + 3] == 1) "SInt" else "UInt"
            integer != null && words[integer + 2] == 16 && words[integer + 3] in 0..1 ->
                if (words[integer + 3] == 1) "SShort" else "UShort"
            !signature && integer != null && words[integer + 2] == 64 && words[integer + 3] in 0..1 ->
                if (words[integer + 3] == 1) "SLong" else "ULong"
            floatWidth == 32 -> "Float"
            floatWidth == 16 -> "Half"
            floatWidth == 64 -> "Double"
            else -> return null
        }
        return kind to count
    }

    private fun plainOffset(key: Pair<Int, Int>): Int? =
        if (key in matrixOrders || key in matrixStrides) null else memberOffsets[key]

    private class FixedArray(val element: Int, val length: Int, val stride: Int)

    private fun fixedArray(id: Int): FixedArray? {
        // Slang 2026.22 wraps std430 arrays in a single zero-offset "data" member.
        val wrapper = type(id, 30, 3)
        val arrayId = if (wrapper == null) id else {
            if (names[id]?.startsWith("_Array_") != true ||
                members[id to 0] != "data" || memberOffsets[id to 0] != 0
            ) return null
            words[wrapper + 2]
        }
        val array = type(arrayId, 28, 4) ?: return null
        val stride = decorations[arrayId]?.stride ?: return null
        if (stride <= 0 || stride % 2 != 0) return null

        val length = arrayLength(array)?.takeIf { it <= 64 } ?: return null
        val element = words[array + 2]
        if (wrapper != null && plainOffset(id to 0) == null && type(element, 24, 4) == null) return null
        return FixedArray(element, length, stride)
    }

    private fun arrayLength(array: Int): Int? {
        val constant = constants[words[array + 3]] ?: return null
        if (words[constant] ushr 16 != 4) return null
        val integer = type(words[constant + 1], 21, 4) ?: return null
        if (words[integer + 2] != 32 || words[integer + 3] !in 0..1) return null
        return words[constant + 3].takeIf { it > 0 }
    }

    private class StageShape(val scalar: String, val components: Int, val locations: Int)

    /** Count homogeneous locations before expanding. Neither storage strides nor source matrix order apply. */
    private fun stageShape(target: Int): StageShape? {
        var id = target
        var count = 1
        repeat(12) {
            val array = type(id, 28, 4)
            val wrapper = type(id, 30, 3)
            when {
                array != null -> {
                    val length = arrayLength(array) ?: return null
                    if (length > 64 / count) return null
                    count *= length
                    id = words[array + 2]
                }
                wrapper != null -> {
                    // Slang wraps matrix storage and nested arrays in single-member structs.
                    if (id in decoratedStructs || id in blocks) return null
                    id = words[wrapper + 2]
                    if (type(id, 28, 4) == null) return null
                }
                else -> {
                    val matrix = type(id, 24, 4)
                    val vector = if (matrix == null) id else words[matrix + 2]
                    val (kind, lanes) = numeric(vector, signature = true) ?: return null
                    if (matrix != null) {
                        val columns = words[matrix + 3]
                        if (columns !in 2..4 || lanes < 2 || kind != "Float" && kind != "Half" && kind != "Double") return null
                        count *= columns
                    }
                    if (kind == "Double" && lanes > 2) count *= 2
                    if (count > 64) return null
                    return StageShape(kind, lanes, count)
                }
            }
        }
        return null
    }

    private fun appendSignature(list: MutableList<Signature>, name: String, target: Int, attrs: Decorations?) {
        val start = attrs?.location?.toLong() ?: -1
        val shape = stageShape(target)
        if (shape == null || start < 0 || start + shape.locations - 1 > Int.MAX_VALUE ||
            shape.locations - 1 > remainingLocations
        ) {
            list.add(Signature(name, slot = start, system = "Undefined"))
            return
        }
        // Charge only additional locations; the variable limit already bounds singletons.
        remainingLocations -= shape.locations - 1
        repeat(shape.locations) { index ->
            val slot = start + index
            if (attrs?.packed == true || shape.scalar == "Double") {
                reserved.add(slot)
            } else {
                list.add(Signature(name, slot = slot, system = "Undefined", components = shape.components, type = shape.scalar))
            }
        }
    }

    private fun isRecord(id: Int) =
        types[id]?.let { words[it] and 65535 } == 30 && names[id]?.startsWith("_Array_") != true

    private inner class RecordLayout(private val stride: Int) {
        val fields = mutableListOf<BufferField>()

        /** Return the exclusive end, including reserved array and matrix padding. */
        fun append(id: Int, base: Int = 0, prefix: String = "", depth: Int = 0): Int? {
            ProgressManager.checkCanceled()
            val struct = types[id] ?: return null
            val count = (words[struct] ushr 16) - 2
            if (depth >= 8 || words[struct] and 65535 != 30 || count !in 1..128 || count > remainingMembers) return null
            remainingMembers -= count
            val namesSeen = hashSetOf<String>()
            val spans = mutableListOf<IntRange>()
            for (index in 0 until count) {
                val key = id to index
                val member = members[key] ?: return null
                if (member.isBlank() || member.any { it in ".[]" } || !namesSeen.add(member)) return null
                val name = prefix + member
                val relative = memberOffsets[key] ?: return null
                if (name.length > 256 || relative !in 0 until (stride - base) || relative % 2 != 0) return null
                val offset = base + relative
                val target = words[struct + 2 + index]
                val matrix = type(target, 24, 4)
                val array = fixedArray(target)
                val matrixElement = array?.let { type(it.element, 24, 4) }
                val end = when {
                    matrix != null -> appendMatrix(matrix, key, name, offset)
                    array != null && matrixElement != null -> {
                        val wrapper = type(target, 30, 3) != null
                        if (wrapper && plainOffset(key) == null || array.stride > (stride - offset) / array.length) return null
                        val decorations = if (wrapper) target to 0 else key
                        var next = offset
                        for (element in 0 until array.length) {
                            val last = appendMatrix(matrixElement, decorations, "$name[$element]", next) ?: return null
                            next += array.stride
                            if (last > next) return null
                        }
                        next
                    }
                    key in matrixOrders || key in matrixStrides -> null
                    isRecord(target) -> append(target, offset, "$name.", depth + 1)
                    else -> appendField(target, name, offset, depth)
                } ?: return null
                spans.add(offset until end)
            }
            var end = base
            for (span in spans.sortedBy { it.first }) {
                if (span.first < end) return null
                end = span.last + 1
            }
            return end
        }

        private fun appendField(id: Int, name: String, offset: Int, depth: Int): Int? {
            val array = fixedArray(id)
            if (array != null && array.stride > (stride - offset) / array.length) return null
            if (array != null && isRecord(array.element)) {
                // Reserve each element's tail padding without marking it as occupied.
                var base = offset
                for (index in 0 until array.length) {
                    val end = append(array.element, base, "$name[$index].", depth + 1) ?: return null
                    base += array.stride
                    if (end > base) return null
                }
                return base
            }

            val (scalar, columns) = numeric(array?.element ?: id) ?: return null
            val width = scalarBytes(scalar)
            val step = array?.stride ?: (columns * width)
            if (width == 0 || offset % width != 0 || step % width != 0 ||
                step < columns * width || step > stride - offset || fields.size >= 128
            ) return null
            val field = BufferField(
                name, offset, scalar, columns = columns, elements = array?.length ?: 1, arrayStride = array?.stride ?: 0,
            )
            remainingWords -= field.columns * field.elements * maxOf(1, width / 4)
            if (remainingWords < 0) return null
            fields.add(field)
            return offset + step * field.elements
        }

        private fun appendMatrix(matrix: Int, key: Pair<Int, Int>, name: String, offset: Int): Int? {
            val order = matrixOrders[key] ?: return null
            val step = matrixStrides[key] ?: return null
            val (scalar, columns) = numeric(words[matrix + 2]) ?: return null
            val rows = words[matrix + 3]
            if (scalar != "Float" || rows !in 2..4 || columns !in 2..4 || fields.size + rows * columns > 128) return null
            // Slang lowers each logical row to a SPIR-V column. Keep logical coordinates
            // in field names so even a square transpose has a precise offset witness.
            val rowMajor = order == 5
            val vectors = if (rowMajor) rows else columns
            val lanes = if (rowMajor) columns else rows
            if (step < lanes * 4 || step % 4 != 0 || step > (stride - offset) / vectors) return null
            remainingWords -= rows * columns
            if (remainingWords < 0) return null
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    val delta = if (rowMajor) row * step + column * 4 else column * step + row * 4
                    fields.add(BufferField("$name[$row][$column]", offset + delta, scalar))
                }
            }
            return offset + step * vectors
        }
    }

    private fun reflect(entry: String, execution: Int): CompiledInterface? {
        val inputs = mutableListOf<Signature>()
        val outputs = mutableListOf<Signature>()
        val bindings = mutableListOf<Binding>()
        var pushConstants: PushConstants? = null
        var seenPush = false
        for (i in variables) {
            ProgressManager.checkCanceled()
            val storage = words[i + 3]
            val id = words[i + 2]
            if (!active.remove(id)) continue
            val attrs = decorations[id]
            val pointer = type(words[i + 1], 32, 4) ?: return null
            if (words[pointer + 2] != storage) return null
            val target = words[pointer + 3]
            val name = names[id].orEmpty()
            if (storage == 1 && execution == 4 || storage == 3 && execution == 0) {
                if (attrs?.builtIn == true) continue
                appendSignature(if (storage == 1) inputs else outputs, name, target, attrs)
            } else if (storage == 9 && words[1] >= 0x10400) {
                pushConstants = if (seenPush || name.isBlank() || target !in blocks) null else {
                    val layout = RecordLayout(65536)
                    layout.append(target)?.let { PushConstants(name, layout.fields) }
                }
                seenPush = true
            } else if (words[1] >= 0x10400 && attrs != null && attrs.set >= 0 && attrs.slot >= 0) {
                // Preserve unsupported aliases so a second declaration cannot appear unique.
                val binding = descriptor(storage, target) ?: Binding(count = 0)
                bindings.add(binding.copy(name = name, space = attrs.set.toLong(), slot = attrs.slot.toLong()))
            }
        }
        if (active.isNotEmpty()) return null
        val stage = when (execution) {
            0 -> "Vertex"
            4 -> "Pixel"
            else -> "Compute"
        }
        val module = ShaderModule(
            encoding = "SPIRV", stage = stage, entry = entry, inputs = inputs, outputs = outputs, bindings = bindings,
        )
        return CompiledInterface(module, pushConstants, reserved)
    }

    private fun descriptor(storage: Int, target: Int): Binding? {
        val array = type(target, 28, 4) ?: return descriptorElement(storage, target)
        val count = arrayLength(array) ?: return null
        return descriptorElement(storage, words[array + 2])?.copy(count = count.toLong())
    }

    private fun descriptorElement(storage: Int, target: Int): Binding? {
        if (storage == 2 && target in blocks) return Binding(kind = "constant")
        if (storage == 0) {
            if (type(target, 26, 2) != null) return Binding(kind = "sampler")
            val image = type(target, 25, 9) ?: return null
            if (words[image + 3] !in 0..3) return null
            val kind = when (words[image + 7]) {
                1 -> "read"
                2 -> "storage"
                else -> return null
            }
            return Binding(kind = kind, resourceKind = "Texture")
        }
        if (storage != 12) return null
        val block = type(target, 30, 3) ?: return null
        if (plainOffset(target to 0) != 0) return null
        val arrayId = words[block + 2]
        val array = type(arrayId, 29, 3) ?: return null
        val stride = decorations[arrayId]?.stride?.takeIf { it > 0 } ?: return null
        val record = words[array + 2]
        val buffer = Binding(kind = "storage", resourceKind = "Buffer", resourceType = names[target].orEmpty())
        val struct = types[record] ?: return null
        if (words[struct] and 65535 != 30 || stride > 65536 || stride % 2 != 0) return buffer
        val layout = RecordLayout(stride)
        layout.append(record) ?: return null
        val fields = layout.fields
        return buffer.copy(
            record = names[record].orEmpty(), stride = stride.toLong(), fields = fields,
            offsets = fields.associate { it.name to it.offset.toLong() })
    }
}
