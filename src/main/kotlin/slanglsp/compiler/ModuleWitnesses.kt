package slanglsp.compiler

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.StringUtil
import java.util.regex.Pattern

/** Reads the small portion of slangc's module disassembly needed for implementation navigation. */
internal class ModuleWitnesses(lines: Sequence<String>, private val contractsOnly: Boolean = false) {
    constructor(disassembly: String) : this(disassembly.lineSequence())

    data class SourcePosition(val path: String, val line: Int, val column: Int, val function: String)

    data class Key(val link: String, val name: String)
    data class Contract(val link: String, val keys: List<Key>)
    data class Conformance(val subtype: String, val supertype: String)
    private data class Table(val child: String, val parent: String)
    private data class DebugFunction(val source: String, val line: Int, val column: Int, val name: String)
    private data class Block(val generic: String?, val struct: String?, val synthesized: String?)

    private val keys = mutableMapOf<String, Key>()
    private val requirements = mutableMapOf<String, String>()
    private val interfaces = mutableMapOf<String, List<String>>()
    private val typeLinks = mutableMapOf<String, String>()
    private val structLocations = mutableMapOf<String, DebugFunction>()
    private val fields = mutableMapOf<String, DebugFunction>()
    private val fieldUses = mutableMapOf<String, MutableSet<String>>()
    private val structFields = mutableListOf<Triple<String, String, String>>()
    private val inheritedRequirements = mutableMapOf<String, String>()
    private val tables = mutableMapOf<String, Table>()
    private val sources = mutableMapOf<String, String>()
    private val debugFunctions = mutableMapOf<String, DebugFunction>()
    private val functions = mutableMapOf<String, String>()
    private val genericResults = mutableMapOf<String, String>()
    private val witnesses = mutableListOf<Pair<String, String>>()
    private val genericTypeLinks: Map<String, String>

    init {
        parseDisassembly(lines)
        genericTypeLinks = buildMap {
            for ((generic, result) in genericResults) {
                typeLinks[generic]?.let { putIfAbsent(result, it) }
            }
        }
    }

    private fun parseDisassembly(lines: Sequence<String>) {
        val blocks = ArrayDeque<Block>()
        val decorations = mutableListOf<String>()
        val emptyBlock = Block(null, null, null)
        var nextBlock = emptyBlock

        for (raw in lines) {
            ProgressManager.checkCanceled()
            val line = raw.trim()
            if (line.isEmpty()) {
                continue
            }
            if (line.startsWith('[')) {
                if (!contractsOnly || line.startsWith("[export(") || line.startsWith("[import(") || line.startsWith("[nameHint(")) {
                    decorations.add(line)
                }
                continue
            }
            if (line == "{") {
                blocks.addLast(nextBlock)
            } else if (line == "}") {
                blocks.removeLastOrNull()
            }
            nextBlock = emptyBlock

            val block = blocks.lastOrNull()
            if (block?.generic != null && line.startsWith("return_val(")) {
                RETURN.matchEntire(line)?.let { genericResults[block.generic] = it.groupValues[1] }
            }
            if (block?.struct != null && line.startsWith("field(")) {
                FIELD.matchEntire(line)?.let { structFields.add(Triple(block.struct, it.groupValues[1], it.groupValues[2])) }
            }
            if (block?.synthesized != null && "= get_field" in line) {
                FIELD_USE.find(line)?.let { fieldUses.getOrPut(block.synthesized, ::linkedSetOf).add(it.groupValues[1]) }
            }

            // Most instructions are shader operations. Only match the IR forms that contribute to navigation.
            when {
                line.startsWith("let") -> parseDefinition(line, decorations)
                line.startsWith("generic") -> typedDeclaration(line, decorations)?.let { generic ->
                    nextBlock = Block(generic, null, null)
                }
                line.startsWith("struct") || line.startsWith("class") -> typedDeclaration(line, decorations)?.let { type ->
                    if (contractsOnly) return@let

                    nextBlock = Block(null, type, null)
                    val name = decoration(decorations, NAME) ?: return@let
                    debugLocation(decorations, name)?.let { structLocations[type] = it }
                }
                !contractsOnly && line.startsWith("func") && decorations.isNotEmpty() -> FUNCTION.find(line)?.let { match ->
                    val function = match.groupValues[1]
                    decoration(decorations, FUNCTION_DEBUG)?.let { functions[function] = it }
                    if ("[Artificial]" in decorations) {
                        nextBlock = Block(null, null, function)
                    }
                }
                !contractsOnly && line.startsWith("witness_table_entry(") -> WITNESS.matchEntire(line)?.let {
                    witnesses.add(it.groupValues[1] to it.groupValues[2])
                }
                !contractsOnly && line.startsWith("witness_table") -> TABLE.matchEntire(line)?.let {
                    val (id, parent, child) = it.destructured
                    tables[id] = Table(child, parent)
                }
            }
            decorations.clear()
        }
    }

    private fun typedDeclaration(line: String, decorations: List<String>): String? {
        val id = TYPED_INSTRUCTION.find(line)?.groupValues?.get(1) ?: return null
        val link = decoration(decorations, LINK)
        if (link != null && link.startsWith("_ST")) {
            typeLinks[id] = link
        }
        return id
    }

    fun implementations(): List<Pair<Key, SourcePosition>> = witnesses.mapNotNull { (id, value) ->
        val key = keys[id] ?: return@mapNotNull null
        val position = position(value) ?: return@mapNotNull null
        key to position
    }

    fun contracts(): List<Contract> = interfaces.mapNotNull { (id, entries) ->
        val link = typeLink(id) ?: return@mapNotNull null
        Contract(link, entries.map { keys[requirements[it]] ?: return@mapNotNull null })
    }

    fun types(): List<Pair<String, SourcePosition>> = structLocations.mapNotNull { (id, location) ->
        val link = typeLink(id) ?: return@mapNotNull null
        val path = sources[location.source] ?: return@mapNotNull null
        link to SourcePosition(path, location.line, location.column, location.name)
    }

    fun parents(): Set<Conformance> = buildSet {
        for ((type, key, value) in structFields) {
            // Concrete base structs lower to a field with a compiler-generated inheritance key.
            if (keys[key]?.link?.endsWith("R15_24xinheritance") != true) continue
            val child = typeLink(type) ?: continue
            val parent = typeLink(value) ?: continue
            add(Conformance(child, parent))
        }
        for ((id, entries) in interfaces) {
            val child = typeLink(id) ?: continue
            for (entry in entries) {
                val parent = inheritedRequirements[entry]?.let(::typeLink) ?: continue
                add(Conformance(child, parent))
            }
        }
        // Slang emits a table for every ancestor. A table used as an inheritance
        // witness by another table for this type is a transitive conformance.
        val transitive = witnesses.mapNotNullTo(hashSetOf()) { (key, value) ->
            if (keys[key]?.name?.endsWith($$".$inheritance") == true) ref(value) else null
        }
        transitive.addAll(transitive.mapNotNull(genericResults::get))
        for ((id, table) in tables) {
            if (id in transitive) continue
            val child = typeLink(table.child) ?: continue
            val parent = typeLink(table.parent) ?: continue
            add(Conformance(child, parent))
        }
    }

    private fun typeLink(expression: String): String? {
        val id = ref(expression) ?: return null
        return typeLinks[id] ?: genericTypeLinks[id]
    }

    private fun position(value: String): SourcePosition? {
        var ref = ref(value) ?: return null
        val seen = hashSetOf<String>()
        while (seen.add(ref)) {
            val debug = functions[ref]?.let(debugFunctions::get)
                ?: fieldUses[ref]?.singleOrNull()?.let(fields::get)
            if (debug != null) {
                val path = sources[debug.source] ?: return null
                return SourcePosition(path, debug.line, debug.column, debug.name)
            }
            ref = genericResults[ref]?.let(::ref) ?: return null
        }
        return null
    }

    private fun parseDefinition(line: String, decorations: List<String>) {
        val link = decoration(decorations, LINK)
        if (link != null && link.startsWith("_ST")) {
            TYPED_INSTRUCTION.find(line)?.let { typeLinks[it.groupValues[1]] = link }
        }
        var valueStart = line.indexOf('=') + 1
        if (valueStart == 0) return
        while (valueStart < line.length && line[valueStart].isWhitespace()) {
            valueStart++
        }
        val contractDefinition = line.startsWith("key", valueStart) || line.startsWith("interface", valueStart)
        val debugDefinition = !contractsOnly &&
            (line.startsWith("DebugSource(", valueStart) || line.startsWith("DebugFunction(", valueStart))
        if (!contractDefinition && !debugDefinition) {
            return
        }

        val (id, value) = DEFINITION.matchEntire(line)?.destructured ?: return
        when {
            value == "key" -> {
                val name = decoration(decorations, NAME)
                if (link != null && link.startsWith("key__")) {
                    keys[id] = Key(link, name.orEmpty())
                } else if (!contractsOnly && name != null && link?.startsWith("_SV") == true) {
                    debugLocation(decorations, name)?.let { fields[id] = it }
                }
            }
            value.startsWith("interface_req_entry(") -> {
                REQUIREMENT.find(value)?.let { requirements[id] = it.groupValues[1] }
                if (!contractsOnly) {
                    PARENT_REQUIREMENT.matchEntire(value)?.let { inheritedRequirements[id] = it.groupValues[1] }
                }
            }
            value == "interface" -> interfaces[id] = emptyList()
            value.startsWith("interface(") -> {
                INTERFACE.matchEntire(value)?.let {
                    interfaces[id] = it.groupValues[1].split(',').map(String::trim).filter(String::isNotEmpty)
                }
            }
            value.startsWith("DebugSource(") -> {
                SOURCE.find(value)?.let { sources[id] = decodeString(it.groupValues[1]) }
            }
            value.startsWith("DebugFunction(") -> {
                DEBUG_FUNCTION.find(value)?.let {
                    val (name, lineNumber, column, source) = it.destructured
                    val row = lineNumber.toIntOrNull() ?: return@let
                    val col = column.toIntOrNull() ?: return@let
                    debugFunctions[id] = DebugFunction(source, row, col, decodeString(name))
                }
            }
        }
    }

    private fun decoration(lines: List<String>, pattern: Regex): String? {
        var value: String? = null
        for (line in lines) {
            val match = pattern.matchEntire(line) ?: continue
            if (value != null) return null
            value = match.groupValues[1]
        }
        return value
    }

    private fun debugLocation(lines: List<String>, name: String): DebugFunction? {
        val location = lines.firstNotNullOfOrNull(DEBUG_LOCATION::matchEntire) ?: return null
        val (source, row, column) = location.destructured
        return DebugFunction(source, row.toIntOrNull() ?: return null, column.toIntOrNull() ?: return null, name)
    }

    private fun ref(value: String): String? = when {
        value.startsWith('%') -> value.takeIf(ID::matches)
        value.startsWith("specialize(") -> SPECIALIZATION.matchEntire(value)?.groupValues?.get(1)
        else -> null
    }

    // Slang escapes non-ASCII UTF-8 bytes individually as C octal escapes.
    private fun decodeString(text: String): String =
        StringUtil.unescapeAnsiStringCharacters(text).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)

    companion object {
        fun sections(output: String): Sequence<Sequence<String>> = sequence {
            val sections = irSection.matcher(output)
            if (!sections.find()) return@sequence

            val hasCarriageReturns = '\r' in output
            do {
                val start = sections.start(1)
                val end = sections.end(1)
                yield(Sequence { SectionLines(output, start, end, hasCarriageReturns) })
            } while (sections.find())
        }

        fun readContracts(lines: Sequence<String>): List<Contract> = ModuleWitnesses(lines, contractsOnly = true).contracts()

        private const val REF = """%[A-Za-z0-9_]+"""
        private const val STRING_CONTENT = """(?:\\.|[^"\\])*"""
        private val ID = Regex(REF)
        private val DEFINITION = Regex("""let\s+($REF)\s*:[^=]+?=\s*(.+)""")
        private val LINK = Regex("""\[(?:export|import)\("([^"]+)"\)]""")
        private val NAME = Regex("""\[nameHint\("([^"]+)"\)]""")
        private val REQUIREMENT = Regex("""^interface_req_entry\(($REF),""")
        private val INTERFACE = Regex("""interface\((.*)\)""")
        private val SOURCE = Regex("""^DebugSource\("($STRING_CONTENT)",""")
        private val DEBUG_FUNCTION = Regex("""^DebugFunction\("($STRING_CONTENT)",\s*(\d+)\s*:\s*UInt,\s*(\d+)\s*:\s*UInt,\s*($REF),""")
        private val FUNCTION = Regex("""^func\s+($REF)\s*:""")
        private val FUNCTION_DEBUG = Regex("""\[DebugFunction\(($REF)\)]""")
        private val DEBUG_LOCATION = Regex("""\[DebugLocation\(($REF), (\d+) : UInt, (\d+) : UInt\)]""")
        private val TYPED_INSTRUCTION = Regex("""^(?:let|struct|class|generic)\s+($REF)\s*:""")
        private val FIELD = Regex("""field\(($REF), (.+)\)""")
        private val FIELD_USE = Regex("""= get_field(?:_addr)?\([^,]+, ($REF)\)$""")
        private val TABLE = Regex("""witness_table\s+($REF)\s*:\s*witness_table_t\((.+)\)\((.+)\);?""")
        private val PARENT_REQUIREMENT = Regex("""interface_req_entry\($REF, witness_table_t\((.+)\)\)""")
        private val WITNESS = Regex("""witness_table_entry\(($REF),\s*(.+)\)""")
        private val RETURN = Regex("""return_val\((.+)\)""")
        private val SPECIALIZATION = Regex("""specialize\(($REF),.+\)""")
    }
}

private val irSection = Pattern.compile("""(?ms)^### LOWER-TO-IR:\r?\n(.*?)^###\r?$""")

/** Slice just the individual lines; the compiler output already owns the section text. */
private class SectionLines(
    private val text: String,
    start: Int,
    private val end: Int,
    private val hasCarriageReturns: Boolean,
) : Iterator<String> {
    private var offset = start
    private var carriageReturn = -1
    private var lineFeed = -1

    override fun hasNext(): Boolean = offset < end

    override fun next(): String {
        if (!hasNext()) throw NoSuchElementException()

        val start = offset
        val lineEnd = if (hasCarriageReturns) mixedLineEnd(start) else nextBreak('\n', start)
        offset = lineEnd + 1
        if (hasCarriageReturns && offset < end && text[lineEnd] == '\r' && text[offset] == '\n') offset++
        return text.substring(start, lineEnd)
    }

    private fun mixedLineEnd(start: Int): Int {
        // Keep both cursors so a CR-only or LF-only run does not rescan for the other delimiter.
        if (carriageReturn < start) carriageReturn = nextBreak('\r', start)
        if (lineFeed < start) lineFeed = nextBreak('\n', start)
        return minOf(carriageReturn, lineFeed)
    }

    private fun nextBreak(delimiter: Char, start: Int): Int {
        val found = text.indexOf(delimiter, start)
        return if (found < 0) end else minOf(found, end)
    }
}
