package slanglsp.gpu.validation.safety

import com.intellij.openapi.progress.ProgressManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import slanglsp.SlangBundle.message
import slanglsp.build.ShaderVariant

internal class ComputeSafety(val dimensions: GroupSize, val sharedBytes: Long?, val findings: List<Finding>) {
    fun limits(variant: ShaderVariant): List<String> = buildList {
        fun axis(name: String, actual: Int, limit: Int) {
            if (limit in 1 until actual) add(message("safety.axis", name, actual, limit))
        }
        axis("X", dimensions.x, variant.maxGroupX)
        axis("Y", dimensions.y, variant.maxGroupY)
        axis("Z", dimensions.z, variant.maxGroupZ)
        if (variant.maxInvocations > 0 && dimensions.count > variant.maxInvocations) {
            add(message("safety.total", dimensions.count, variant.maxInvocations))
        }
        if (variant.maxSharedBytes > 0 && sharedBytes != null && sharedBytes > variant.maxSharedBytes) {
            add(message("safety.bytes", sharedBytes, variant.maxSharedBytes))
        }
    }
}

private val groupAttributes = mapOf(
    "wgsl" to Regex("""@compute\s+@workgroup_size\((\d+), (\d+), (\d+)\)\s+fn (\w+)\("""),
    "hlsl" to Regex("""\[numthreads\((\d+), (\d+), (\d+)\)]\s+void (\w+)\("""),
    "glsl" to Regex("""layout\(local_size_x = (\d+), local_size_y = (\d+), local_size_z = (\d+)\) in;\s+void (main)\("""),
)
private val glslLine = Regex("""#line \d+(?: (\d+))?""")
private val ptxEntry = Regex("""(?m)^[ \t]*(?:\.visible\s+)?\.entry\s+([\w$]+)\s*(?:\([^(){}]*\))?\s*([^{}()\s][^{}]*)\{""")
private val requiredSize = Regex("""\.reqntid\s+(\d+)(?:\s*,\s*(\d+)(?:\s*,\s*(\d+))?)?""")

/** Only the literal entry declaration in Slang's independently accepted output. */
internal fun generatedGroup(target: String, entry: String, source: String): ComputeSafety? {
    if (source.length > 262144 || "/*" in source || "#define" in source) return null
    val body = source.lineSequence().joinToString("\n") { it.substringBefore("//") }
    if (target == "ptx") {
        // .maxntid is only an upper bound on launch size.
        val kernel = ptxEntry.findAll(body).singleOrNull() ?: return null
        if (kernel.groupValues[1] != entry) return null
        val required = requiredSize.matchEntire(kernel.groupValues[2].trim()) ?: return null
        val axes = required.groupValues.drop(1).map { it.ifEmpty { "1" }.toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: return null }
        return ComputeSafety(GroupSize(axes[0], axes[1], axes[2]), null, emptyList())
    }
    val match = groupAttributes[target]?.findAll(body)?.singleOrNull() ?: return null
    if (match.groupValues[4] != (if (target == "glsl") "main" else entry)) return null
    val axes = (1..3).map { match.groupValues[it].toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: return null }
    return ComputeSafety(GroupSize(axes[0], axes[1], axes[2]), null, emptyList())
}

private class Instruction(val op: Int, val args: IntArray) {
    operator fun get(index: Int) = args.getOrNull(index) ?: throw UnsupportedFlow()

    fun text(start: Int): String {
        val bytes = ByteBuffer.allocate(args.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in start until args.size) bytes.putInt(args[i])
        val end = bytes.array().indexOf(0)
        supported(end >= 0)
        return bytes.array().decodeToString(0, end)
    }
}

/** Input must be the exact module accepted by spirv-val. Unknown execution semantics invalidate the proof. */
internal fun computeSafety(
    bytes: ByteArray, entry: String, path: String, inputs: Map<String, SourceLines> = emptyMap(),
    generatedGlsl: String? = null,
): ComputeSafety? = try {
    ProgressManager.checkCanceled()
    supported(bytes.size in 20..262144 && bytes.size % 4 == 0)
    val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    supported(words.get() == 0x07230203 && words.get() in 0x10000..0x10600)
    words.position(4)
    supported(words.get() == 0)
    val code = mutableListOf<Instruction>()
    while (words.hasRemaining()) {
        val header = words.get()
        val count = (header ushr 16) - 1
        supported(code.size < 4096 && count in 0..words.remaining())
        val args = IntArray(count)
        words.get(args)
        code.add(Instruction(header and 65535, args))
    }
    Module(code).analyze(entry, path, inputs, generatedGlsl)
} catch (_: UnsupportedFlow) {
    null
}

private class Module(private val code: List<Instruction>) {
    private val zeroArrays = mutableMapOf<Int, Int>()
    private val budget = AnalysisBudget()
    private val constants = mutableMapOf<Int, Long>()
    private val unsigned = mutableSetOf<Int>()
    private val pointers = mutableMapOf<Int, Int>()
    private val arrays = mutableMapOf<Int, Int>()
    private val storage = mutableMapOf<Int, Int>()
    private val lengths = mutableMapOf<Int, Int>()
    private val labels = mutableMapOf<Int, Int>()
    private class Site(val path: String, val row: Long, val column: Long, val embedded: Boolean)
    private val locations = mutableMapOf<Int, Site>()
    private var debug: Int? = null
    private var localIndex: Int? = null

    fun analyze(entry: String, path: String, inputs: Map<String, SourceLines>, generatedGlsl: String?): ComputeSafety {
        val main = code.singleOrNull { it.op == 15 } ?: throw UnsupportedFlow()
        supported(main[0] == 5 && main.text(2) in setOf(entry, "main"))
        val mode = code.singleOrNull { it.op == 16 && it[0] == main[1] && it[1] == 17 } ?: throw UnsupportedFlow()
        supported((2..4).all { mode[it] in 1..65535 })
        val size = GroupSize(mode[2], mode[3], mode[4])
        val strings = mutableMapOf<Int, String>()
        val files = mutableMapOf<Int, String>()
        // glslang reports logical rows but often zero columns. Only one numeric file ID can
        // correspond to a self-contained source. The editor still requires a unique independent witness.
        val glslFile = if (path in inputs && generatedGlsl != null && generatedGlsl.length <= 262144 &&
            generatedGlsl.lineSequence().filter { it.startsWith("#line") }.map {
                glslLine.matchEntire(it)?.groupValues?.get(1)
            }.filter { it != "" }.toSet() == setOf("0")
        ) code.singleOrNull { it.op == 3 && it[0] == 2 && it.args.size > 3 && it.text(3) == generatedGlsl }?.get(2)
        else null
        var logicalRow: Int? = null
        val rows = mutableMapOf<Int, Int>()
        val names = mutableMapOf<Int, String>()
        var location: Site? = null
        var groupSize: Int? = null
        fun site(file: String?, row: Long?, column: Long?, embedded: Boolean): Site? {
            if (file == null || file !in inputs || row == null || column == null) return null
            return Site(file, row, column, embedded)
        }
        for ((pc, inst) in code.withIndex()) {
            budget.step()
            when (inst.op) {
                5 -> names[inst[0]] = inst.text(1)
                7 -> strings[inst[0]] = inst.text(1)
                8 -> {
                    logicalRow = inst[1].takeIf { inst[0] == glslFile && it > 0 }
                    location = site(strings[inst[0]], inst[1].toLong(), inst[2].toLong(), false)
                }
                317 -> {
                    location = null
                    logicalRow = null
                }
                11 -> if (inst.text(1) == "NonSemantic.Shader.DebugInfo.100") debug = inst[0]
                12 -> if (inst[2] == debug) {
                    location = null
                    if (inst[3] == 35 && inst.args.size == 6) {
                        val file = strings[inst[4]]
                        val content = strings[inst[5]]?.replace("\r\n", "\n")
                        if (file != null && content != null && content == inputs[file]?.text) files[inst[1]] = file
                    }
                    if (inst[3] == 103 && constants[inst[5]] == constants[inst[6]]) {
                        location = site(files[inst[4]], constants[inst[5]], constants[inst[7]], true)
                    }
                }
                21 -> if (inst[1] == 32 && inst[2] == 0) unsigned.add(inst[0])
                28 -> if (inst[1] in unsigned) {
                    val length = constants[inst[2]]
                    if (length != null && length in 1..Int.MAX_VALUE.toLong()) arrays[inst[0]] = length.toInt()
                }
                32 -> pointers[inst[0]] = inst[2]
                43 -> if (inst.args.size == 3) constants[inst[1]] = inst[2].toLong() and 0xffffffffL
                46 -> if (inst[0] in arrays) zeroArrays[inst[1]] = inst[0]
                48, 49, 50, 51, 52, 73, 74, 75, 331, 332 -> throw UnsupportedFlow()
                59 -> {
                    storage[inst[1]] = inst[2]
                    if (inst[2] == 4) arrays[pointers[inst[0]]]?.let { lengths[inst[1]] = it }
                }
                71 -> if (inst[1] == 11) {
                    if (inst[2] == 25) {
                        supported(groupSize == null)
                        groupSize = inst[0]
                    }
                    if (inst[2] == 29) localIndex = inst[0]
                }
                248 -> {
                    labels[inst[0]] = pc
                    location = null
                    logicalRow = null
                }
                61, 62, 65, 134, 137, 194, 196, 224 -> {
                    location?.let { locations[pc] = it }
                    logicalRow?.let { rows[pc] = it }
                }
            }
        }
        // glslang emits both forms. WorkgroupSize overrides LocalSize, so require exact agreement.
        if (groupSize != null) {
            val composite = code.singleOrNull { it.op == 44 && it[1] == groupSize } ?: throw UnsupportedFlow()
            supported(composite.args.size == 5 && (2..4).all { constants[composite[it]] == mode[it].toLong() })
        }
        // A single statically used uint array needs at least four bytes per element, regardless of padding.
        val allocation = lengths.keys.singleOrNull()
        val bytes = if (allocation != null && storage.values.count { it == 4 } == 1 &&
            code.count { it.op == 54 } == 1 && code.any { it.op == 65 && it[2] == allocation }
        ) lengths.getValue(allocation) * 4L else null
        val findings = try {
            supported(size.count <= 1024 && labels.size <= 128 && code.count { it.op == 54 } == 1)
            val start = code.indexOfFirst { it.op == 54 && it[1] == main[1] }
            supported(start >= 0)
            val group = Workgroup(size.count.toInt())
            group.evaluate { lane -> trace(start + 1, lane, group) }
            group.findings().map { finding ->
                val site = locations[finding.offset] ?: return@map finding.copy(offset = -1, sourceLine = rows[finding.offset])
                // For inlined functions and macro bodies require the exact embedded allocation
                // token. Never guess a macro invocation from its definition.
                val op = code[finding.offset]
                val name = if (op.op == 65) names[op[2]] else null
                val input = inputs.getValue(site.path)
                val offset = input.offset(site.row, site.column) ?: return@map finding.copy(offset = -1)
                val exact = site.embedded && name != null && name.length in 1..256 &&
                    input.text.startsWith("$name[", offset) &&
                    input.text.getOrNull(offset - 1)?.let { it.isLetterOrDigit() || it == '_' || it == '.' } != true &&
                    input.unambiguous
                when {
                    exact -> finding.copy(offset = offset, sourcePath = site.path)
                    site.path == path -> finding.copy(offset = offset)
                    else -> finding.copy(offset = -1)
                }
            }
        } catch (_: UnsupportedFlow) {
            emptyList()
        }
        return ComputeSafety(size, bytes, findings)
    }

    private class Address(val root: Int, val index: Long, val site: Int)

    private fun trace(start: Int, lane: Int, group: Workgroup) {
        val values = mutableMapOf<Int, Long>()
        val locals = mutableMapOf<Int, Long>()
        val addresses = mutableMapOf<Int, Address>()
        fun value(id: Int) = values[id] ?: constants[id] ?: throw UnsupportedFlow()
        var pc = start
        while (true) {
            budget.step()
            val inst = code.getOrNull(pc) ?: throw UnsupportedFlow()
            when (inst.op) {
                8, 59, 247, 248, 317 -> Unit
                12 -> supported(inst[2] == debug)
                61, 62 -> {
                    val write = inst.op == 62
                    supported(inst.args.size == if (write) 2 else 3)
                    val pointer = if (write) inst[0] else inst[2]
                    val address = addresses[pointer]
                    if (address != null) {
                        val length = lengths[address.root] ?: throw UnsupportedFlow()
                        group.access(address.root.toString(), length, address.index, address.site, write, true)
                    } else if (write && pointer in lengths && inst[1] in zeroArrays) {
                        // Naga initializes the entire workgroup array in lane zero before a barrier.
                        val length = lengths.getValue(pointer)
                        supported(arrays[zeroArrays[inst[1]]] == length)
                        for (index in 0 until length) {
                            budget.step()
                            group.access(pointer.toString(), length, index.toLong(), pc, write = true, shared = true)
                        }
                    } else if (!write && pointer == localIndex) {
                        values[inst[1]] = lane.toLong()
                    } else if (storage[pointer] == 7) {
                        if (write) {
                            val stored = values[inst[1]] ?: constants[inst[1]]
                            if (stored == null) locals.remove(pointer) else locals[pointer] = stored
                        } else {
                            locals[pointer]?.let { values[inst[1]] = it }
                        }
                    } else {
                        supported(storage[pointer] == 12)
                    }
                }
                65 -> when (storage[inst[2]]) {
                    4 -> {
                        supported(inst.args.size == 4)
                        addresses[inst[1]] = Address(inst[2], value(inst[3]), pc)
                    }
                    12 -> storage[inst[1]] = 12
                    else -> throw UnsupportedFlow()
                }
                128, 130, 132, 134, 137, 170, 171, 172, 174, 176, 178, 194, 196, 197, 198, 199 -> {
                    val a = value(inst[2])
                    val b = value(inst[3])
                    supported(inst[0] in unsigned || inst.op in 170..178)
                    if ((inst.op == 134 || inst.op == 137) && b == 0L) group.fault(pc, Hazard.DIVISION)
                    if ((inst.op == 194 || inst.op == 196) && b >= 32) group.fault(pc, Hazard.SHIFT)
                    values[inst[1]] = binary(inst.op, a, b) and 0xffffffffL
                }
                224 -> {
                    supported(value(inst[0]) == 2L && value(inst[1]) == 2L && value(inst[2]) == 264L)
                    group.barrier(pc, true)
                }
                249, 250 -> {
                    val id = if (inst.op == 249) inst[0] else if (value(inst[0]) != 0L) inst[1] else inst[2]
                    val destination = labels[id] ?: throw UnsupportedFlow()
                    supported(destination > pc)
                    pc = destination
                    continue
                }
                253 -> return
                else -> throw UnsupportedFlow()
            }
            pc++
        }
    }

    private fun binary(op: Int, a: Long, b: Long): Long = when (op) {
        128 -> a + b
        130 -> a - b
        132 -> a * b
        134 -> a / b
        137 -> a % b
        170 -> if (a == b) 1 else 0
        171 -> if (a != b) 1 else 0
        172 -> if (a > b) 1 else 0
        174 -> if (a >= b) 1 else 0
        176 -> if (a < b) 1 else 0
        178 -> if (a <= b) 1 else 0
        194 -> a ushr b.toInt()
        196 -> a shl b.toInt()
        197 -> a or b
        198 -> a xor b
        199 -> a and b
        else -> throw UnsupportedFlow()
    }
}
