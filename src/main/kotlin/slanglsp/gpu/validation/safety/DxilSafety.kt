package slanglsp.gpu.validation.safety

import slanglsp.gpu.validation.directx.computeThreads

private val allocation = Regex("""@([\w.]+) = internal (?:unnamed_addr )?addrspace\(3\) global \[(\d+) x i32] (?:zeroinitializer|undef), align 4""")
private val label = Regex("""; <label>:(\d+)\s+;.*""")
private val assign = Regex("""%([\w.]+) = (.+)""")
private val compare = Regex("""icmp (ult|ule|ugt|uge|eq|ne) i(?:1|32) ([%\w]+), ([%\w]+)""")
private val arithmetic = Regex("""(add|sub|mul|and|or|xor|shl|lshr) i32 ([%\w]+), ([%\w]+)""")
private val jump = Regex("""br (?:i1 (%\w+), )?label %(\d+)(?:, label %(\d+))?""")
private val address = Regex("""getelementptr (?:inbounds )?\[(\d+) x i32], \[\1 x i32] addrspace\(3\)\* @([\w.]+), i32 0, i32 ([%\w]+)""")
private val memory = Regex("""(load i32|store i32 [%\w]+), i32 addrspace\(3\)\* (%\w+), align 4""")
private val location = Regex("""; line:(\d+) col:(\d+)""")
private val lineMarker = Regex("""#line (\d+)(?: "([^"]+)")?""")
private val embeddedSource = Regex("""!(\d+) = !\{!"[^"]+", !"([^"]*)"}""")
private val escape = Regex("""\\([0-9A-Fa-f]{2})""")

/** Resolve only DXC's single embedded, ASCII HLSL translation unit. Columns belong to HLSL. */
private fun generatedLines(lines: List<String>, path: String): Map<Int, Int> {
    val ref = lines.singleOrNull { it.startsWith("!dx.source.contents = !{!") }
        ?.substringAfterLast('!')?.removeSuffix("}")?.toIntOrNull() ?: return emptyMap()
    val text = lines.singleOrNull { it.startsWith("!$ref = ") }?.let(embeddedSource::matchEntire)
        ?.groupValues?.get(2) ?: return emptyMap()
    val source = escape.replace(text) { it.groupValues[1].toInt(16).toChar().toString() }
    if (source.any { it.code > 127 }) return emptyMap()
    var current = false
    var row = 0
    return buildMap {
        for ((index, line) in source.lineSequence().withIndex()) {
            val marker = lineMarker.matchEntire(line)
            if (marker != null) {
                row = marker.groupValues[1].toIntOrNull() ?: return emptyMap()
                if (marker.groupValues[2].isNotEmpty()) current = marker.groupValues[2] == path
            } else {
                if (current && row > 0) put(index + 1, row)
                row++
            }
        }
    }
}

/** Only the matching DXC listing can supply operations. PSV dimensions remain useful if tracing fails. */
internal fun dxilSafety(bytes: ByteArray, entry: String, listing: String?, path: String): ComputeSafety? {
    val (x, y, z) = computeThreads(bytes) ?: return null
    val size = GroupSize(x, y, z)
    val dimensions = ComputeSafety(size, null, emptyList())
    if (listing == null || listing.length > 1048576) return dimensions
    return try {
        val lines = listing.lineSequence().take(8193).toList()
        supported(lines.size <= 8192 && lines.count { it.startsWith("define ") } == 1)
        supported(lines.singleOrNull { it.startsWith("; NumThreads=") } == "; NumThreads=($x,$y,$z)")
        val start = lines.indexOf("define void @$entry() {")
        val end = lines.indexOf("}")
        supported(start >= 0 && end in start + 1..start + 1024)
        val allocations = lines.filter { it.startsWith('@') && "addrspace(3)" in it }
        supported(allocations.size <= 1)
        val shared = allocations.singleOrNull()?.let { allocation.matchEntire(it) ?: throw UnsupportedFlow() }
        val length = if (shared == null) 0 else shared.groupValues[2].toIntOrNull()?.takeIf { it in 1..65536 } ?: return dimensions
        val program = DxilProgram(shared?.groupValues?.get(1), length)
        for (index in start + 1 until end) program.parse(lines[index])
        val group = Workgroup(size.count.toInt())
        group.evaluate { program.run(it, group) }
        val rows = generatedLines(lines, path)
        val findings = group.findings().map {
            // A generated line alone cannot identify a source token. The caller must corroborate it.
            it.copy(offset = -1, sourceLine = rows[program.rows[it.offset]])
        }
        ComputeSafety(size, if (program.accessed) length * 4L else null, findings)
    } catch (_: UnsupportedFlow) {
        dimensions
    }
}

private typealias Step = (DxilLane) -> Unit

private class DxilLane(val id: Int, val group: Workgroup) {
    val values = mutableMapOf<String, Long>()
    val pointers = mutableMapOf<String, Pair<Long, Int>>()
    var next = 0

    fun value(name: String): Long = when (name) {
        "false" -> 0
        "true" -> 1
        else -> values[name] ?: name.toLongOrNull()?.takeIf { it in 0..0xffffffffL } ?: throw UnsupportedFlow()
    }
}

private class DxilProgram(private val shared: String?, private val length: Int) {
    private val budget = AnalysisBudget()
    private val steps = mutableListOf<Step>()
    private val labels = mutableMapOf<String, Int>()
    val rows = mutableMapOf<Int, Int>()
    var accessed = false
        private set

    fun run(id: Int, group: Workgroup) {
        val lane = DxilLane(id, group)
        while (lane.next >= 0) {
            budget.step()
            val step = steps.getOrNull(lane.next++) ?: throw UnsupportedFlow()
            step(lane)
        }
    }

    fun parse(raw: String) {
        budget.step()
        supported(raw.length <= 4096)
        val site = steps.size
        label.matchEntire(raw)?.let {
            supported(labels.put(it.groupValues[1], site) == null)
            return
        }
        val line = raw.substringBefore(';').substringBefore(", !").trim()
        if (line.isEmpty()) return
        val assignment = assign.matchEntire(line)
        val result = assignment?.groupValues?.get(1)?.let { "%$it" }.orEmpty()
        val op = assignment?.groupValues?.get(2) ?: line
        if (op.startsWith("call %dx.types.Handle @dx.op.") || op.startsWith("call void @llvm.dbg.") ||
            op.startsWith("call void @dx.op.rawBufferStore.") || op.startsWith("call void @dx.op.bufferStore.") ||
            op.startsWith("load i32, i32* getelementptr inbounds ([1 x i32], [1 x i32]* @dx.nothing.a,")
        ) return
        location.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { rows[site] = it }
        steps.add(operation(site, result, op))
    }

    private fun operation(site: Int, result: String, op: String): Step {
        if (op == "ret void") return { it.next = -1 }
        if (op == "call i32 @dx.op.flattenedThreadIdInGroup.i32(i32 96)") return { it.values[result] = it.id.toLong() }
        if (op == "call void @dx.op.barrier(i32 80, i32 9)") return { it.group.barrier(site, true) }
        if (op.startsWith("zext i1 ") && op.endsWith(" to i32")) {
            val operand = op.substringAfter("i1 ").substringBefore(" to")
            return { it.values[result] = it.value(operand) }
        }
        jump.matchEntire(op)?.let { match ->
            val (condition, yes, no) = match.destructured
            return {
                val target = if (condition.isEmpty() || it.value(condition) != 0L) yes else no
                it.next = labels[target]?.takeIf { pc -> pc > site } ?: throw UnsupportedFlow()
            }
        }
        address.matchEntire(op)?.let { match ->
            val (count, root, index) = match.destructured
            supported(root == shared && count.toIntOrNull() == length)
            return { it.pointers[result] = it.value(index) to site }
        }
        memory.matchEntire(op)?.let { match ->
            val (kind, pointer) = match.destructured
            val root = shared ?: throw UnsupportedFlow()
            return {
                val (index, origin) = it.pointers[pointer] ?: throw UnsupportedFlow()
                accessed = true
                it.group.access(root, length, index, origin, kind.startsWith("store"), true)
            }
        }
        val (kind, left, right) = (arithmetic.matchEntire(op) ?: compare.matchEntire(op))?.destructured ?: throw UnsupportedFlow()
        return {
            val a = it.value(left)
            val b = it.value(right)
            it.values[result] = when (kind) {
                "add" -> a + b
                "sub" -> a - b
                "mul" -> a * b
                "and" -> a and b
                "or" -> a or b
                "xor" -> a xor b
                "shl", "lshr" -> {
                    supported(b < 32)
                    if (kind == "shl") a shl b.toInt() else a ushr b.toInt()
                }
                "ult" -> if (a < b) 1L else 0L
                "ule" -> if (a <= b) 1L else 0L
                "ugt" -> if (a > b) 1L else 0L
                "uge" -> if (a >= b) 1L else 0L
                "eq" -> if (a == b) 1L else 0L
                "ne" -> if (a != b) 1L else 0L
                else -> throw UnsupportedFlow()
            } and 0xffffffffL
        }
    }
}
