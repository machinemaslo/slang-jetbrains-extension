package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager

enum class PackingTarget { VULKAN, SCALAR, C, DIRECTX }

internal enum class BufferLayout(val label: String) {
    STD430("std430"), STD140("std140"), SCALAR("ScalarDataLayout"), C("CDataLayout"), DX("DirectX cbuffer");

    fun start(offset: Long, field: Extent): Long {
        val start = align(offset, field.alignment)
        // A DirectX constant cannot straddle a register unless it starts on a register boundary.
        return if (this == DX && start % 16 + field.size > 16) align(start, 16) else start
    }

    fun record(fields: List<Extent>): RecordLayout {
        val alignment = aggregateAlignment(fields.maxOf { it.alignment })
        var end = 0L
        val offsets = fields.map { field ->
            val start = start(end, field)
            end = start + field.size
            start
        }
        val stride = align(end, alignment)
        val size = if (this == DX || this == SCALAR) end else stride
        return RecordLayout(Extent(size, alignment), offsets, stride, stride - fields.sumOf { it.size })
    }

    private fun aggregateAlignment(alignment: Int): Int =
        if (this == STD140 || this == DX) maxOf(16, alignment) else alignment

    fun array(element: Extent, count: Int): Extent? {
        val alignment = aggregateAlignment(element.alignment)
        val stride = align(element.size, alignment)
        if (stride > Int.MAX_VALUE / count) return null
        val size = if (this == DX || this == SCALAR) stride * (count - 1) + element.size else stride * count
        return Extent(size, alignment)
    }

    fun numeric(name: String, rowMajor: Boolean): Extent? {
        if (name == "int8_t4_packed" || name == "uint8_t4_packed") return Extent(4, 4)
        val match = numericType.matchEntire(name) ?: return null
        val (scalar, first, second) = match.destructured
        val width = when (scalar) {
            "bool" -> if (this == C) 1 else 4
            "int8_t", "uint8_t" -> 1
            "int16_t", "uint16_t", "half", "float16_t" -> 2
            "int64_t", "uint64_t", "double", "float64_t" -> 8
            else -> 4
        }
        val rows = first.toIntOrNull() ?: 1
        val columns = second.toIntOrNull()
        val lanes = if (columns != null && rowMajor) columns else rows
        val alignment = if (this == STD430 || this == STD140) width * (if (lanes == 3) 4 else lanes) else width
        val vector = Extent(width.toLong() * lanes, alignment)
        return if (columns == null) vector else array(vector, if (rowMajor) rows else columns)
    }
}

internal fun align(value: Long, alignment: Int): Long = (value + alignment - 1) and -alignment.toLong()

internal data class Extent(val size: Long, val alignment: Int)
internal data class RecordLayout(
    val extent: Extent,
    val offsets: List<Long>,
    val stride: Long,
    val implicitPadding: Long,
)

private val numericType = Regex(
    """(bool|half|float|double|u?int|u?int(?:8|16|32|64)_t|float(?:16|32|64)_t)([1-4])?(?:x([1-4]))?""",
)

/** Follow known buffer types through aliases and nested members. Never pick a winner for duplicate names. */
internal class PackingTypes(
    files: Collection<PackingFile>,
    target: PackingTarget = PackingTarget.VULKAN,
    private val rowMajor: Boolean = false,
) {
    private val ambiguous = files.flatMap { it.names }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    private val records = files.flatMap { it.records }.associateBy { it.name.text }
    private val aliases = files.flatMap { it.aliases }.toMap()
    private val uses = mutableMapOf<String, MutableSet<BufferLayout?>>()

    init {
        for (file in files) {
            for (use in file.buffers) {
                val layout = when (layoutName(use.layout)) {
                    "Std430DataLayout" -> BufferLayout.STD430
                    "Std140DataLayout" -> BufferLayout.STD140
                    "ScalarDataLayout" -> BufferLayout.SCALAR
                    "CDataLayout" -> BufferLayout.C
                    null, "DefaultDataLayout" -> when (target) {
                        PackingTarget.VULKAN -> if (use.uniform) BufferLayout.STD140 else BufferLayout.STD430
                        PackingTarget.SCALAR -> BufferLayout.SCALAR
                        PackingTarget.C -> BufferLayout.C
                        PackingTarget.DIRECTX -> if (use.uniform) BufferLayout.DX else BufferLayout.SCALAR
                    }
                    else -> null
                }
                val pending = ArrayDeque<String>()
                pending.add(use.name)
                while (pending.isNotEmpty()) {
                    ProgressManager.checkCanceled()
                    val name = pending.removeFirst()
                    if (!uses.getOrPut(name) { mutableSetOf() }.add(layout) || name in ambiguous) continue
                    aliases[name]?.let { pending.add(it.name) }
                    records[name]?.members?.forEach { pending.add(it.type.name) }
                }
            }
        }
    }

    private fun layoutName(layout: String?): String? {
        var name = layout ?: return null
        repeat(64) {
            if (name in ambiguous) return ""
            name = aliases[name]?.name ?: return name
        }
        return ""
    }

    fun layouts(name: String): List<BufferLayout> {
        val layouts = uses[name] ?: return emptyList()
        if (name in ambiguous || null in layouts) return emptyList()
        return layouts.filterNotNull().sorted()
    }

    fun fields(record: Record, layout: BufferLayout): List<Extent>? {
        val resolved = mutableMapOf<MemberType, Extent?>()
        return record.members.map { resolve(it.type, layout, 0, resolved) ?: return null }
    }

    private fun resolve(
        type: MemberType,
        layout: BufferLayout,
        depth: Int,
        resolved: MutableMap<MemberType, Extent?>,
    ): Extent? {
        if (depth > 64 || type.name in ambiguous) return null
        if (type in resolved) return resolved[type]
        resolved[type] = null // Break cycles in incomplete source.
        val alias = aliases[type.name]
        val record = records[type.name]
        var extent = when {
            alias != null -> {
                if (type.shape.isNotEmpty() && (alias.shape.isNotEmpty() || alias.dimensions.isNotEmpty())) return null
                val base = alias.copy(
                    rowMajor = type.rowMajor ?: alias.rowMajor,
                    shape = type.shape.ifEmpty { alias.shape },
                )
                resolve(base, layout, depth + 1, resolved)
            }
            record != null && type.shape.isNotEmpty() -> null
            record != null -> layout.record(record.members.map {
                resolve(it.type, layout, depth + 1, resolved) ?: return null
            }).extent
            else -> layout.numeric(type.name + type.shape, type.rowMajor ?: rowMajor)
        } ?: return null
        for (count in type.dimensions.asReversed()) {
            extent = layout.array(extent, count) ?: return null
        }
        if (extent.size > Int.MAX_VALUE) return null
        resolved[type] = extent
        return extent
    }
}
