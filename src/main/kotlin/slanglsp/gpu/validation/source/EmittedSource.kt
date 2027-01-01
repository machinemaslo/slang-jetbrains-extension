package slanglsp.gpu.validation.source

private const val ID = "[A-Za-z_][A-Za-z_0-9]{0,127}"
private const val INDEX = "0|[1-9][0-9]{0,3}"
private const val SCALAR = "(?:f32|u32|i32)"
private const val VALUE = "$SCALAR|vec[234]<$SCALAR>"
private val structure = Regex("struct ($ID)")
private val lineDirective = Regex("""#line [0-9]{1,9}(?: "[^"\\]*")?""")
private val metalHeader = listOf(
    "#include <metal_stdlib>", "#include <metal_math>", "#include <metal_texture>", "using namespace metal;",
)
private val wgslEntry = Regex("""fn ($ID)\((.*)\) -> ($ID)""")
private val metalEntry = Regex("""\[\[(vertex|fragment)]] ($ID) ($ID)\((.*)\)""")
private val wgslInput = Regex("""($ID) : ($ID)""")
private val metalInput = Regex("""($ID) ($ID) \[\[stage_in]]""")
private val wgslBuiltin = Regex("""@builtin\((vertex_index|instance_index|position)\) ($ID) : (u32|vec4<f32>)""")
private val metalBuiltin = Regex("""(uint|float4) ($ID) \[\[(vertex_id|instance_id|position)]]""")
private val wgslField = Regex("""(?:@interpolate\(flat\) )?@location\(($INDEX)\) ($ID) : ($VALUE),""")
private val metalField = Regex("""(?:\[\[flat]] )?((?:float|uint|int)[234]?) ($ID) \[\[user\(($ID)\)]];""")
private val wgslPosition = Regex("""@builtin\(position\) ($ID) : vec4<f32>,""")
private val metalPosition = Regex("""float4 ($ID) \[\[position]];""")
private val wgslResource = Regex(
    """@binding\(($INDEX)\) @group\(($INDEX)\) var(<uniform>|<storage, read(?:_write)?>)? ($ID) : (.+);""",
)
private val wgslHandle = Regex("""sampler(?:_comparison)?|texture_(?:1d|2d|2d_array|3d|cube|cube_array)<$SCALAR>""")
private val storageType = Regex("""array<(?:$VALUE|$ID)>""")
private val identifier = Regex(ID)
private val metalTexture = Regex(
    """(texture(?:1d|2d|2d_array|3d|cube|cube_array))<(float|uint|int), access::(?:sample|read)> ($ID) \[\[texture\(($INDEX)\)]]""",
)
private val metalBuffer = Regex("""($ID) (device|constant)\* ($ID) \[\[buffer\(($INDEX)\)]]""")
private const val METAL_VALUE = """packed_(?:float|uint|int)[234]|(?:float|uint|int)[24]?"""
private val metalElement = Regex(METAL_VALUE)
private val metalMember = Regex("""($METAL_VALUE) ($ID);""")
private val constantAccess = Regex("""\b($ID)->($ID)\b""")
private val deviceAccess = Regex("""\b($ID)\[(?:$ID|u?int\([0-9]{1,9}\))]\.($ID)\b""")
private val elementAccess = Regex("""\*\(($ID)\+""")
private val bufferPatterns = listOf(constantAccess, deviceAccess, elementAccess)
private val metalSampler = Regex("""sampler ($ID) \[\[sampler\(($INDEX)\)]]""")
private val parameterSeparator = Regex(", (?!access::)")
private val reference = Regex("""\b[A-Za-z_][A-Za-z_0-9]*(?:\.[A-Za-z_][A-Za-z_0-9]*)?""")
private val localDeclaration = Regex("""\b(?:var|let|const)\s+($ID)\b""")

/** Deliberately limited to single-entry text emitted by slangc. Unknown top-level syntax invalidates the module. */
internal fun sourceInterface(bytes: ByteArray, target: String, entry: String, stage: String): SourceInterface? {
    if (bytes.size !in 1..262144 || !identifier.matches(entry)) return null
    val metal = when (target) {
        "wgsl" -> false
        "metal" -> true
        else -> return null
    }
    val vertex = when (stage) {
        "vertex" -> true
        "fragment", "pixel" -> false
        else -> return null
    }
    val lines = mutableListOf<String>()
    for (raw in bytes.decodeToString().lineSequence()) {
        if (raw.length > 4096 || raw.any { it !in ' '..'~' && it != '\t' }) return null
        val line = raw.trim()
        if (line.isEmpty() || metal && lineDirective.matches(line)) continue
        if (lines.size >= 4096 || "//" in line || "/*" in line || "*/" in line ||
            '"' in line || '\'' in line || '\\' in line
        ) return null
        lines.add(line)
    }
    if (metal && lines.take(metalHeader.size) != metalHeader) return null
    return Declarations(metal, vertex).decode(lines, entry)
}

private class Declarations(private val metal: Boolean, private val vertex: Boolean) {
    private val structures = mutableMapOf<String, List<String>>()
    private val resources = mutableMapOf<Binding, Pair<String, String>>()
    private val buffers = mutableMapOf<Binding, BufferParameter>()
    private val names = mutableSetOf<String>()
    private val attributes = mutableSetOf<String>()
    private var inputName = ""
    private var inputType = ""

    fun decode(lines: List<String>, entry: String): SourceInterface? {
        var index = if (metal) metalHeader.size else 0
        while (index < lines.size) {
            val line = lines[index]
            val type = structure.matchEntire(line)?.groupValues?.get(1)
            if (type != null) {
                if (structures.size >= 64 || lines.getOrNull(++index) != "{") return null
                val start = ++index
                while (index < lines.size && lines[index] != "};") {
                    val field = lines[index++]
                    if (index - start > 128 || field.any { it in "{}#" } || !field.endsWith(if (metal) ';' else ',')) {
                        return null
                    }
                }
                if (index >= lines.size || start == index || structures.put(type, lines.subList(start, index)) != null) {
                    return null
                }
            } else if (metal || !line.startsWith("@binding(")) {
                break
            } else if (!resource(line)) {
                return null
            }
            index++
        }
        val stage = if (vertex) "vertex" else "fragment"
        if (!metal && lines.getOrNull(index++) != "@$stage") return null
        val header = lines.getOrNull(index++) ?: return null
        val output = if (metal) {
            val match = metalEntry.matchEntire(header) ?: return null
            val (kind, result, name, args) = match.destructured
            if (kind != stage || name != entry || !parameters(args)) return null
            result
        } else {
            val match = wgslEntry.matchEntire(header) ?: return null
            val (name, args, result) = match.destructured
            if (name != entry || !parameters(args)) return null
            result
        }
        if (output !in structures || lines.getOrNull(index++) != "{" || lines.last() != "}") return null
        if (index >= lines.lastIndex) return null
        val body = lines.subList(index, lines.lastIndex)
        if (!body.last().startsWith("return ") || !body.last().endsWith(';')) return null
        val used = references(body, names) ?: return null
        val fields = fields(if (vertex) output else inputType, used) ?: return null
        val active = resources.filterValues { it.first in used }.mapValuesTo(mutableMapOf()) { it.value.second }
        if (buffers.isNotEmpty()) {
            val accesses = bufferAccesses(body) ?: return null
            for ((binding, buffer) in buffers) {
                val members = accesses[buffer.name] ?: continue
                val layout = buffer.layout(structures[buffer.type], members) ?: continue
                for ((member, description) in layout) {
                    active[binding.copy(member = member)] = description
                }
            }
        }
        return SourceInterface(metal, vertex, fields, active)
    }

    private fun fields(type: String, used: Set<String>): Map<String, String>? {
        if (!vertex && type.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        val members = mutableSetOf<String>()
        val position = if (metal) metalPosition else wgslPosition
        val varying = if (metal) metalField else wgslField
        var hasPosition = false
        for (field in structures[type] ?: return null) {
            val builtin = position.matchEntire(field)
            if (builtin != null) {
                if (!vertex || hasPosition || !members.add(builtin.groupValues[1])) return null
                hasPosition = true
                continue
            }
            val match = varying.matchEntire(field) ?: return null
            val (first, member, last) = match.destructured
            val slot = if (metal) last else first
            val value = if (metal) first else last
            if (!members.add(member) || result.put(slot, value) != null) return null
            if (!vertex && "$inputName.$member" !in used) return null
        }
        return result.takeIf { hasPosition == vertex }
    }

    private fun parameters(args: String): Boolean {
        if (args.isBlank()) return true
        // Slang separates parameters with ", "; the only supported internal comma is texture access.
        val parameters = args.split(parameterSeparator)
        if (parameters.size > 64) return false
        for (raw in parameters) {
            val arg = raw.trim()
            val input = (if (metal) metalInput else wgslInput).matchEntire(arg)
            if (input != null) {
                if (inputName.isNotEmpty()) return false
                inputName = input.groupValues[if (metal) 2 else 1]
                inputType = input.groupValues[if (metal) 1 else 2]
                if (inputType !in structures || !names.add(inputName)) return false
                continue
            }
            val builtin = (if (metal) metalBuiltin else wgslBuiltin).matchEntire(arg)
            if (builtin != null) {
                val attribute = builtin.groupValues[if (metal) 3 else 1]
                val type = builtin.groupValues[if (metal) 1 else 3]
                if ((attribute == "position") == vertex || !attributes.add(attribute)) return false
                if (vertex != (type == "uint" || type == "u32") || !names.add(builtin.groupValues[2])) return false
            } else if (!metal || !metalResource(arg)) {
                return false
            }
        }
        return true
    }

    private fun metalResource(arg: String): Boolean {
        val buffer = metalBuffer.matchEntire(arg)
        if (buffer != null) {
            val (type, space, name, index) = buffer.destructured
            val parameter = BufferParameter(name, type, space == "device")
            return names.add(name) && buffers.put(Binding("buffer", index), parameter) == null
        }
        val sampler = metalSampler.matchEntire(arg)
        if (sampler != null) {
            // Slang emits the same MSL type for SamplerState and SamplerComparisonState.
            val (name, index) = sampler.destructured
            return names.add(name) && resources.put(Binding("sampler", index), name to "sampler") == null
        }
        val match = metalTexture.matchEntire(arg) ?: return false
        val (shape, scalar, name, index) = match.destructured
        return names.add(name) && resources.put(Binding("texture", index), name to "$shape<$scalar>") == null
    }

    private fun resource(line: String): Boolean {
        val match = wgslResource.matchEntire(line) ?: return false
        val (index, group, space, name, type) = match.destructured
        val kind = when {
            space.isEmpty() && wgslHandle.matches(type) -> type
            space == "<uniform>" && type in structures -> "var<uniform>"
            space.startsWith("<storage,") && storageType.matches(type) -> "var<storage>"
            else -> return false
        }
        return resources.size < 64 && names.add(name) && resources.put(Binding(group, index), name to kind) == null
    }
}

// A KernelContext assignment alone does not prove that any bytes were read.
private fun bufferAccesses(body: List<String>): Map<String, Set<String>>? {
    val accesses = mutableMapOf<String, MutableSet<String>>()
    var count = 0
    for (line in body) {
        for (pattern in bufferPatterns) {
            for (match in pattern.findAll(line)) {
                if (++count > 4096) return null
                val member = when (pattern) {
                    constantAccess -> "->${match.groupValues[2]}"
                    deviceAccess -> "[].${match.groupValues[2]}"
                    else -> "[]"
                }
                accesses.getOrPut(match.groupValues[1]) { mutableSetOf() }.add(member)
            }
        }
    }
    return accesses
}

private class BufferParameter(val name: String, val type: String, val device: Boolean) {
    fun layout(fields: List<String>?, accesses: Set<String>): Map<String, String>? {
        if (fields == null) {
            if (!device || "[]" !in accesses || !metalElement.matches(type)) return null
            return mapOf("[]" to type.removePrefix("packed_"))
        }

        // MSL 32-bit scalar, 2/4-lane vector and packed vector rules only. Reject the entire
        // record on any other declaration, including attributes, arrays and nested records.
        val members = mutableSetOf<String>()
        val result = mutableMapOf<String, String>()
        var end = 0
        for (field in fields) {
            val match = metalMember.matchEntire(field) ?: return null
            val (spelling, member) = match.destructured
            if (!members.add(member)) return null
            val size = 4 * (spelling.last().digitToIntOrNull() ?: 1)
            val alignment = if (spelling.startsWith("packed_")) 4 else size
            val offset = (end + alignment - 1) / alignment * alignment
            end = offset + size
            val path = if (device) "[].$member" else "->$member"
            if (path in accesses) {
                result[path] = "${spelling.removePrefix("packed_")} @ +$offset B"
            }
        }
        return result
    }
}

private fun references(body: List<String>, names: Set<String>): Set<String>? {
    val used = mutableSetOf<String>()
    val closing = ArrayDeque<Char>()
    for (line in body) {
        if (localDeclaration.findAll(line).any { it.groupValues[1] in names }) return null
        for (char in line) {
            when (char) {
                '#', '@' -> return null
                '(' -> closing.addLast(')')
                '[' -> closing.addLast(']')
                '{' -> closing.addLast('}')
                ')', ']', '}' -> if (closing.removeLastOrNull() != char) return null
            }
            if (closing.size > 64) return null
        }
        for (match in reference.findAll(line)) {
            used.add(match.value)
            used.add(match.value.substringBefore('.'))
            if (used.size > 4096) return null
        }
    }
    return used.takeIf { closing.isEmpty() }
}
