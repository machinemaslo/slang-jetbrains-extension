package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager

enum class PackingTarget { AUTO, VULKAN, SCALAR, C, DIRECTX }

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

    fun end(order: List<Int>, fields: List<Extent>): Long {
        var end = 0L
        for (index in order) {
            val field = fields[index]
            end = start(end, field) + field.size
        }
        return end
    }

    fun aggregateAlignment(alignment: Int): Int =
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
    graph: PackingGraph? = null,
    defaultsFor: (PackingFile) -> PackingDefaults,
) {
    constructor(files: Collection<PackingFile>, target: PackingTarget = PackingTarget.VULKAN, rowMajor: Boolean = false) :
        this(files, defaultsFor = { PackingDefaults(setOf(target), rowMajor) })

    private val symbols = PackingSymbols(files, graph)
    private val records = symbols.records
    private val aliases = symbols.aliases
    private val uses = mutableMapOf<String, MutableSet<BufferLayout?>>()
    private val uncertain = mutableSetOf<String>()
    private val matrixOrders = mutableMapOf<String, Boolean?>()
    private val positional = mutableSetOf<String>()
    private val nested = mutableSetOf<String>()

    init {
        // A nested list can initialize a field through an outer aggregate or a type alias.
        val initialized = ArrayDeque(symbols.positional)
        while (initialized.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val name = initialized.removeFirst()
            if (!positional.add(name)) continue
            aliases[name]?.let { initialized.add(it.name) }
            records[name]?.members?.forEach { initialized.add(it.type.name) }
        }
        for (file in files) {
            if (file.buffers.isEmpty()) continue
            val (targets, rowMajor, unsupported) = defaultsFor(file)
            val unknown = targets.isEmpty() || PackingTarget.AUTO in targets
            val defaults = if (unknown) PackingTarget.entries - PackingTarget.AUTO else targets
            val uniform = defaults.mapTo(mutableSetOf()) { it.defaultLayout(true) }
            val storage = defaults.mapTo(mutableSetOf()) { it.defaultLayout(false) }
            // vk::push_constant changes Vulkan packing only. DXIL still uses a constant buffer.
            val push = defaults.mapTo(mutableSetOf()) { it.defaultLayout(it != PackingTarget.VULKAN) }
            for ((typeName, isUniform, layout, namespace, pushConstant) in file.buffers) {
                val name = layoutName(layout?.let { symbols.resolve(file, namespace, it) })
                val implicit = name == null || name == "DefaultDataLayout"
                val layouts = when {
                    unsupported -> setOf(null)
                    implicit && pushConstant -> push
                    implicit -> if (isUniform) uniform else storage
                    name == "Std430DataLayout" -> setOf(BufferLayout.STD430)
                    name == "Std140DataLayout" -> setOf(BufferLayout.STD140)
                    name == "ScalarDataLayout" -> setOf(BufferLayout.SCALAR)
                    name == "CDataLayout" -> setOf(BufferLayout.C)
                    else -> setOf(null)
                }
                val pending = ArrayDeque<String>()
                pending.add(symbols.resolve(file, namespace, typeName))
                while (pending.isNotEmpty()) {
                    ProgressManager.checkCanceled()
                    val type = pending.removeFirst()
                    val newlyUncertain = unknown && implicit && uncertain.add(type)
                    val conflict = matrixOrders[type]?.let { it != rowMajor } == true
                    if (type !in matrixOrders) matrixOrders[type] = rowMajor
                    if (conflict) matrixOrders[type] = null
                    if (!uses.getOrPut(type) { mutableSetOf() }.addAll(layouts) && !newlyUncertain && !conflict) continue
                    aliases[type]?.let { pending.add(it.name) }
                    records[type]?.members?.forEach {
                        markNested(it.type.name)
                        pending.add(it.type.name)
                    }
                }
            }
        }
    }

    private tailrec fun markNested(name: String) {
        val alias = aliases[name]
        if (alias == null) {
            if (name in records) nested.add(name)
        } else if (nested.add(name)) {
            markNested(alias.name)
        }
    }

    fun key(record: Record): String = symbols.key(record)

    /** Compare resolved identities, not just spellings: a new import can rebind an unchanged alias.
     * Propagate changes back from nested members to the records whose stride depends on them. */
    fun changedFrom(old: PackingTypes): Set<String> {
        val reverse = mutableMapOf<String, MutableSet<String>>()
        val changed = mutableSetOf<String>()
        for ((key, record) in records) {
            ProgressManager.checkCanceled()
            if (record != old.records[key] || matrixOrders[key] != old.matrixOrders[key] ||
                uses[key] != old.uses[key] || (key in uncertain) != (key in old.uncertain) ||
                (key in positional) != (key in old.positional) || (key in nested) != (key in old.nested)
            ) changed.add(key)
            for (field in record.members) {
                val type = field.type.name
                if (type in aliases || type in records || type in old.aliases || type in old.records) {
                    reverse.getOrPut(type) { mutableSetOf() }.add(key)
                }
            }
        }
        for ((key, alias) in aliases) {
            if (alias != old.aliases[key]) changed.add(key)
            reverse.getOrPut(alias.name) { mutableSetOf() }.add(key)
        }
        old.aliases.keys.filterTo(changed) { it !in aliases }
        old.records.keys.filterTo(changed) { it !in records }
        val pending = ArrayDeque(changed)
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            for (owner in reverse[name].orEmpty()) {
                if (changed.add(owner)) pending.add(owner)
            }
        }
        return changed
    }

    fun requiresSavingsInEveryLayout(name: String): Boolean = name in uncertain

    fun hasPositionalInitializer(name: String): Boolean = name in positional

    fun isNested(name: String): Boolean = name in nested

    private fun PackingTarget.defaultLayout(uniform: Boolean): BufferLayout = when (this) {
        PackingTarget.AUTO -> error("Unresolved target")
        PackingTarget.VULKAN -> if (uniform) BufferLayout.STD140 else BufferLayout.STD430
        PackingTarget.SCALAR -> BufferLayout.SCALAR
        PackingTarget.C -> BufferLayout.C
        PackingTarget.DIRECTX -> if (uniform) BufferLayout.DX else BufferLayout.SCALAR
    }

    private fun layoutName(layout: String?): String? {
        var name = layout ?: return null
        repeat(64) {
            name = aliases[name]?.name ?: return name
        }
        return ""
    }

    fun layouts(name: String): List<BufferLayout> {
        val layouts = uses[name] ?: return emptyList()
        if (name !in records || null in layouts) return emptyList()
        return layouts.filterNotNull().sorted()
    }

    /** An unsupported buffer use must never be treated as an unbound value type. */
    fun hasBufferUse(record: Record): Boolean = key(record) in uses

    fun payloadKey(file: PackingFile, name: String): String = symbols.resolve(file, "", name)

    fun fields(record: Record, layout: BufferLayout): List<Extent>? = fields(record, layout, null)

    fun fields(record: Record, layout: BufferLayout, matrixOrdersUsed: MutableSet<Boolean>?): List<Extent>? {
        val resolved = mutableMapOf<MemberType, Extent?>()
        val key = key(record)
        val order = matrixOrders[key]
        return records[key]?.members?.map { resolve(it.type, layout, order, 0, resolved, matrixOrdersUsed) ?: return null }
    }

    private fun resolve(
        type: MemberType,
        layout: BufferLayout,
        rowMajor: Boolean?,
        depth: Int,
        resolved: MutableMap<MemberType, Extent?>,
        matrixOrdersUsed: MutableSet<Boolean>?,
    ): Extent? {
        if (depth > 64) return null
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
                resolve(base, layout, rowMajor, depth + 1, resolved, matrixOrdersUsed)
            }
            record != null && type.shape.isNotEmpty() -> null
            record != null -> layout.record(record.members.map {
                resolve(it.type, layout, rowMajor, depth + 1, resolved, matrixOrdersUsed) ?: return null
            }).extent
            else -> {
                val order = type.rowMajor ?: rowMajor
                val numeric = type.name + type.shape
                if ('x' in numeric) {
                    if (order == null) return null
                    matrixOrdersUsed?.add(order)
                }
                layout.numeric(numeric, order ?: false)
            }
        } ?: return null
        for (count in type.dimensions.asReversed()) {
            extent = layout.array(extent, count) ?: return null
        }
        if (extent.size > Int.MAX_VALUE) return null
        resolved[type] = extent
        return extent
    }
}
