package slanglsp.gpu.validation

import com.intellij.openapi.progress.ProgressManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import slanglsp.gpu.runtime.locations
import slanglsp.gpu.runtime.singleDescriptors
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.Signature

internal const val MAX_INTERFACE_BYTES = 4 * 1024 * 1024

/** Reuse a build's indices across variants' publication cycles and multiple configured links. */
internal class CompiledInterface(module: ShaderModule) {
    val stage = module.stage
    val inputs = module.inputs.locations()
    val outputs = module.outputs.locations()
    val descriptors = module.singleDescriptors()
    private val records: Map<String, BufferRecord?> by lazy {
        buildMap {
            for (binding in descriptors.values) {
                if (binding == null || binding.name.isEmpty() || binding.resourceKind != "Buffer") continue
                put(binding.name, if (binding.name in this) null else BufferRecord.create(binding))
            }
        }
    }

    fun record(name: String) = records[name]
}

/** Read only the declarations of one compiler-produced SPIR-V entry. Never infer locations from semantics. */
internal fun compiledInterface(bytes: ByteArray, entry: String, stage: String): CompiledInterface? {
    if (bytes.size !in 20..MAX_INTERFACE_BYTES || bytes.size % 4 != 0) return null
    val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    if (words[0] != 0x07230203 || words[4] != 0) return null
    val execution = when (stage) {
        "vertex" -> 0
        "fragment" -> 4
        "compute" -> 5
        else -> return null
    }
    return ModuleDeclarations(words).read(entry, execution)?.let(::CompiledInterface)
}

private class ModuleDeclarations(private val words: IntBuffer) {
    private class Decorations {
        var location = -1
        var set = -1
        var slot = -1
        var stride = -1
        var builtIn = false
    }

    private val decorations = hashMapOf<Int, Decorations>()
    private val memberOffsets = hashMapOf<Pair<Int, Int>, Int>()
    private val names = hashMapOf<Int, String>()
    private val members = hashMapOf<Pair<Int, Int>, String>()
    private val types = hashMapOf<Int, Int>()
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

    fun read(entry: String, execution: Int): ShaderModule? {
        var cursor = 5
        var matched = false
        while (cursor < words.limit()) {
            ProgressManager.checkCanceled()
            val i = cursor
            val size = words[i] ushr 16
            val op = words[i] and 65535
            if (size == 0 || i + size > words.limit()) return null
            cursor += size
            when (op) {
                5 -> if (size >= 3) names[words[i + 1]] = name(i + 2, cursor)
                6 -> if (size >= 4) members[words[i + 1] to words[i + 2]] = name(i + 3, cursor)
                15 -> {
                    if (matched || size < 4 || words[i + 1] != execution) return null
                    // SPIR-V 1.4 and later also list the statically used descriptor variables.
                    val end = (i + 3 until cursor).firstOrNull { words[it] ushr 24 == 0 } ?: return null
                    for (index in end + 1 until cursor) active.add(words[index])
                    matched = true
                }
                21, 22, 23, 25, 26, 29, 30, 32 -> if (size >= 2) types[words[i + 1]] = i
                54 -> return if (matched) reflect(entry, execution) else null
                59 -> if (size >= 4) {
                    if (variables.size >= 1024) return null
                    variables.add(i)
                }
                71 -> if (size == 4) {
                    val target = decorations.getOrPut(words[i + 1]) { Decorations() }
                    val value = words[i + 3]
                    when (words[i + 2]) {
                        6 -> target.stride = value
                        11 -> target.builtIn = true
                        30 -> target.location = value
                        31 -> return null // Component packing needs component-level matching.
                        33 -> target.slot = value
                        34 -> target.set = value
                    }
                }
                72 -> if (size == 5 && words[i + 3] == 35) {
                    memberOffsets[words[i + 1] to words[i + 2]] = words[i + 4]
                }
                73, 74, 75 -> return null // Decoration groups
            }
        }
        return null
    }

    private fun type(id: Int, op: Int, size: Int): Int? =
        types[id]?.takeIf { words[it] == (size shl 16 or op) }

    private fun numeric(id: Int): Pair<String, Int>? {
        val vector = type(id, 23, 4)
        val scalar = if (vector == null) id else words[vector + 2]
        val count = if (vector == null) 1 else words[vector + 3]
        if (count !in 1..4) return null
        val integer = type(scalar, 21, 4)
        val kind = when {
            integer != null && words[integer + 2] == 32 -> if (words[integer + 3] == 1) "SInt" else "UInt"
            type(scalar, 22, 3)?.let { words[it + 2] } == 32 -> "Float"
            else -> return null
        }
        return kind to count
    }

    private fun reflect(entry: String, execution: Int): ShaderModule? {
        val inputs = mutableListOf<Signature>()
        val outputs = mutableListOf<Signature>()
        val bindings = mutableListOf<Binding>()
        for (i in variables) {
            val storage = words[i + 3]
            val id = words[i + 2]
            if (id !in active) continue
            val attrs = decorations[id]
            val pointer = type(words[i + 1], 32, 4) ?: return null
            val target = words[pointer + 3]
            val name = names[id].orEmpty()
            if (storage == 1 && execution == 4 || storage == 3 && execution == 0) {
                if (attrs?.builtIn == true) continue
                if (attrs == null || attrs.location < 0) return null
                val (kind, count) = numeric(target) ?: return null
                val list = if (storage == 1) inputs else outputs
                list.add(Signature(name, slot = attrs.location.toLong(), system = "Undefined", components = count, type = kind))
            } else if (attrs != null && attrs.set >= 0 && attrs.slot >= 0) {
                // Preserve unsupported aliases so a second declaration cannot appear unique.
                val binding = descriptor(storage, target) ?: Binding(count = 0)
                bindings.add(binding.copy(name = name, space = attrs.set.toLong(), slot = attrs.slot.toLong()))
            }
        }
        val stage = when (execution) {
            0 -> "Vertex"
            4 -> "Pixel"
            else -> "Compute"
        }
        return ShaderModule(encoding = "SPIRV", stage = stage, entry = entry, inputs = inputs, outputs = outputs, bindings = bindings)
    }

    private fun descriptor(storage: Int, target: Int): Binding? {
        if (storage == 2) return Binding(kind = "constant")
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
        if (memberOffsets[target to 0] != 0) return null
        val arrayId = words[block + 2]
        val array = type(arrayId, 29, 3) ?: return null
        val stride = decorations[arrayId]?.stride?.takeIf { it > 0 } ?: return null
        val record = words[array + 2]
        val buffer = Binding(kind = "storage", resourceKind = "Buffer", resourceType = names[target].orEmpty())
        val struct = types[record] ?: return null
        val count = (words[struct] ushr 16) - 2
        if (words[struct] and 65535 != 30 || count !in 1..128) return buffer
        val fields = ArrayList<BufferField>(count)
        for (index in 0 until count) {
            val key = record to index
            val name = members[key]?.takeIf { it.isNotEmpty() } ?: return null
            val offset = memberOffsets[key] ?: return null
            val (scalar, columns) = numeric(words[struct + 2 + index]) ?: return null
            if (offset !in 0..stride - 4 * columns) return null
            fields.add(BufferField(name, offset, scalar, columns = columns))
        }
        return buffer.copy(
            record = names[record].orEmpty(), stride = stride.toLong(), fields = fields,
            offsets = fields.associate { it.name to it.offset.toLong() })
    }
}
