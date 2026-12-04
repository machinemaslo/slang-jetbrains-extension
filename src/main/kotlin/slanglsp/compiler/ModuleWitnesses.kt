package slanglsp.compiler

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.StringUtil

/** Reads the small portion of slangc's module disassembly needed for implementation navigation. */
internal class ModuleWitnesses(disassembly: String) {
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

    init {
        parseDisassembly(disassembly)
    }

    private fun parseDisassembly(disassembly: String) {
        val blocks = ArrayDeque<Block>()
        val decorations = mutableListOf<String>()
        var generic: String? = null
        var struct: String? = null
        var synthesized: String? = null

        for (raw in disassembly.lineSequence()) {
            ProgressManager.checkCanceled()
            val line = raw.trim()
            if (line.isEmpty()) {
                continue
            }
            if (line.startsWith('[')) {
                decorations.add(line)
                continue
            }
            if (line == "{") {
                blocks.addLast(Block(generic, struct, synthesized))
            } else if (line == "}") {
                blocks.removeLastOrNull()
            }

            generic = GENERIC.find(line)?.groupValues?.get(1)
            struct = STRUCT.find(line)?.groupValues?.get(1)
            synthesized = if ("[Artificial]" in decorations) FUNCTION.find(line)?.groupValues?.get(1) else null

            val owner = blocks.lastOrNull()?.generic
            if (owner != null) {
                RETURN.matchEntire(line)?.let { genericResults[owner] = it.groupValues[1] }
            }
            blocks.lastOrNull()?.struct?.let { type ->
                FIELD.matchEntire(line)?.let { structFields.add(Triple(type, it.groupValues[1], it.groupValues[2])) }
            }
            blocks.lastOrNull()?.synthesized?.let { function ->
                FIELD_USE.find(line)?.let { fieldUses.getOrPut(function, ::linkedSetOf).add(it.groupValues[1]) }
            }
            parseInstruction(line, decorations)
            decorations.clear()
        }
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
            if (keys[key]?.name?.endsWith(".\$inheritance") == true) ref(value) else null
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
        return typeLinks[id] ?: genericResults.entries.firstOrNull { it.value == id && it.key in typeLinks }
            ?.let { typeLinks[it.key] }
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

    private fun parseInstruction(line: String, decorations: List<String>) {
        val link = decoration(decorations, LINK)
        if (link != null && link.startsWith("_ST")) {
            TYPED_INSTRUCTION.find(line)?.let { typeLinks[it.groupValues[1]] = link }
        }
        val definition = DEFINITION.matchEntire(line)
        if (definition != null) {
            val (id, value) = definition.destructured
            when {
                value == "key" -> {
                    val name = decoration(decorations, NAME)
                    if (link != null && link.startsWith("key__")) {
                        keys[id] = Key(link, name.orEmpty())
                    } else if (name != null && link?.startsWith("_SV") == true) {
                        debugLocation(decorations, name)?.let { fields[id] = it }
                    }
                }
                value.startsWith("interface_req_entry(") -> {
                    REQUIREMENT.find(value)?.let { requirements[id] = it.groupValues[1] }
                    PARENT_REQUIREMENT.matchEntire(value)?.let { inheritedRequirements[id] = it.groupValues[1] }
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
        } else {
            TABLE.matchEntire(line)?.let {
                val (id, parent, child) = it.destructured
                tables[id] = Table(child, parent)
            }
            STRUCT.find(line)?.let { struct ->
                val name = decoration(decorations, NAME) ?: return@let
                debugLocation(decorations, name)?.let { structLocations[struct.groupValues[1]] = it }
            }
            FUNCTION.find(line)?.let { function ->
                decoration(decorations, FUNCTION_DEBUG)?.let { functions[function.groupValues[1]] = it }
            }
            WITNESS.matchEntire(line)?.let { witnesses.add(it.groupValues[1] to it.groupValues[2]) }
        }
    }

    private fun decoration(lines: List<String>, pattern: Regex): String? =
        lines.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.singleOrNull()

    private fun debugLocation(lines: List<String>, name: String): DebugFunction? {
        val location = lines.firstNotNullOfOrNull(DEBUG_LOCATION::matchEntire) ?: return null
        val (source, row, column) = location.destructured
        return DebugFunction(source, row.toIntOrNull() ?: return null, column.toIntOrNull() ?: return null, name)
    }

    private fun ref(value: String): String? =
        ID.matchEntire(value)?.value ?: SPECIALIZATION.matchEntire(value)?.groupValues?.get(1)

    // Slang escapes non-ASCII UTF-8 bytes individually as C octal escapes.
    private fun decodeString(text: String): String =
        StringUtil.unescapeAnsiStringCharacters(text).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)

    private companion object {
        const val REF = """%[A-Za-z0-9_]+"""
        const val STRING_CONTENT = """(?:\\.|[^"\\])*"""
        val ID = Regex(REF)
        val DEFINITION = Regex("""let\s+($REF)\s*:[^=]+?=\s*(.+)""")
        val LINK = Regex("""\[(?:export|import)\("([^"]+)"\)]""")
        val NAME = Regex("""\[nameHint\("([^"]+)"\)]""")
        val REQUIREMENT = Regex("""^interface_req_entry\(($REF),""")
        val INTERFACE = Regex("""interface\((.*)\)""")
        val SOURCE = Regex("""^DebugSource\("($STRING_CONTENT)",""")
        val DEBUG_FUNCTION = Regex("""^DebugFunction\("($STRING_CONTENT)",\s*(\d+)\s*:\s*UInt,\s*(\d+)\s*:\s*UInt,\s*($REF),""")
        val FUNCTION = Regex("""^func\s+($REF)\s*:""")
        val FUNCTION_DEBUG = Regex("""\[DebugFunction\(($REF)\)]""")
        val DEBUG_LOCATION = Regex("""\[DebugLocation\(($REF), (\d+) : UInt, (\d+) : UInt\)]""")
        val TYPED_INSTRUCTION = Regex("""^(?:let|struct|class|generic)\s+($REF)\s*:""")
        val STRUCT = Regex("""^(?:struct|class)\s+($REF)\s*:""")
        val FIELD = Regex("""field\(($REF), (.+)\)""")
        val FIELD_USE = Regex("""= get_field(?:_addr)?\([^,]+, ($REF)\)$""")
        val TABLE = Regex("""witness_table\s+($REF)\s*:\s*witness_table_t\((.+)\)\((.+)\);?""")
        val PARENT_REQUIREMENT = Regex("""interface_req_entry\($REF, witness_table_t\((.+)\)\)""")
        val WITNESS = Regex("""witness_table_entry\(($REF),\s*(.+)\)""")
        val GENERIC = Regex("""^generic\s+($REF)\s*:""")
        val RETURN = Regex("""return_val\((.+)\)""")
        val SPECIALIZATION = Regex("""specialize\(($REF),.+\)""")
    }
}
