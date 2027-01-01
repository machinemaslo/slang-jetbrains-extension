package slanglsp.build.requirements

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal typealias Declarations = Set<Pair<String, String>>

private val ptxVersion = Regex("""\.version\s+[0-9]{1,2}\.[0-9]{1,2}""")
private val ptxTarget = Regex("""\.target\s+($architecture)(?:\s*,\s*[A-Za-z_0-9]+){0,8}""")
private val llvmTarget = Regex("""target\s+triple\s*=\s*"($triple)"""")
private val asmCapability = Regex("""OpCapability\s+($identifier)""")
private val asmExtension = Regex("""OpExtension\s+"($extensionName)"""")
private val directive = Regex("""(enable|requires)\s+(.+)""", RegexOption.DOT_MATCHES_ALL)
private val diagnostic = Regex("""diagnostic\s*\([^()]*\)""")

internal fun textDeclarations(target: String, text: String): Declarations? = when (target) {
    "wgsl" -> withoutComments(text, nested = true)?.let(::wgslDeclarations)
    "ptx" -> withoutComments(text, nested = false)?.let { header ->
        val lines = header.lineSequence().map(String::trim).filter(String::isNotEmpty).take(2).toList()
        if (lines.size != 2 || !ptxVersion.matches(lines.first())) return@let null
        ptxTarget.matchEntire(lines.last())?.let { setOf(".target" to it.groupValues[1]) }
    }
    "llvm-shader-ir" -> {
        val matches = text.lineSequence().mapNotNull { llvmTarget.matchEntire(it.substringBefore(';').trim()) }
        matches.singleOrNull()?.let { setOf("target triple" to it.groupValues[1]) }
    }
    "spirv-asm" -> assemblyDeclarations(text)
    else -> null
}

// Replacing comments with spaces keeps tokens separated. WGSL permits nested block comments.
private fun withoutComments(text: String, nested: Boolean): String? {
    val result = StringBuilder()
    var depth = 0
    var index = 0
    while (index < text.length) {
        when {
            depth == 0 && text.startsWith("//", index) -> {
                while (index < text.length && text[index] != '\n' && text[index] != '\r') index++
            }
            (depth == 0 || nested) && text.startsWith("/*", index) -> {
                depth++
                result.append(' ')
                index += 2
            }
            depth > 0 && text.startsWith("*/", index) -> {
                depth--
                index += 2
            }
            depth > 0 -> index++
            else -> result.append(text[index++])
        }
    }
    return if (depth == 0) result.toString() else null
}

private fun wgslDeclarations(text: String): Declarations? {
    val result = linkedSetOf<Pair<String, String>>()
    var start = 0
    while (true) {
        val end = text.indexOf(';', start)
        if (end < 0) break
        val statement = text.substring(start, end).trim()
        start = end + 1
        if (diagnostic.matches(statement)) continue
        val (field, names) = directive.matchEntire(statement)?.destructured ?: break
        for (name in names.removeSuffix(",").split(',')) {
            val value = name.trim()
            if (!identifier.matches(value)) return null
            result.add(field to value)
        }
    }
    return result
}

private fun assemblyDeclarations(text: String): Declarations? {
    val result = linkedSetOf<Pair<String, String>>()
    for (line in text.lineSequence()) {
        val instruction = line.substringBefore(';').trim()
        if (instruction.isEmpty()) continue
        val capability = asmCapability.matchEntire(instruction)
        val extension = asmExtension.matchEntire(instruction)
        when {
            capability != null -> result.add("OpCapability" to capability.groupValues[1])
            extension != null -> result.add("OpExtension" to extension.groupValues[1])
            instruction.startsWith("OpMemoryModel ") || instruction.startsWith('%') -> break
            else -> return null
        }
    }
    return result
}

/** Only the initial OpCapability / OpExtension section can supply requirements. */
internal fun binaryDeclarations(header: ByteArray): Declarations? {
    if (header.size < 20) return null
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    if (data.getInt(0) == 0x03022307) data.order(ByteOrder.BIG_ENDIAN)
    val words = data.asIntBuffer()
    if (words[0] != 0x07230203 || words[1] !in 0x10000..0x10600 ||
        words[1] and 255 != 0 || words[3] <= 0 || words[4] != 0
    ) return null

    val result = linkedSetOf<Pair<String, String>>()
    var index = 5
    while (index < words.limit()) {
        val count = words[index] ushr 16
        if (count == 0 || index + count > words.limit()) return null
        when (words[index] and 0xffff) {
            17 -> {
                if (count != 2) return null
                result.add("OpCapability" to words[index + 1].toUInt().toString())
            }
            10 -> {
                if (count !in 2..34) return null
                val bytes = ByteBuffer.allocate((count - 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (operand in index + 1 until index + count) bytes.putInt(words[operand])
                val literal = String(bytes.array(), Charsets.US_ASCII)
                val name = literal.trimEnd('\u0000')
                if (literal.length - name.length !in 1..4 || !extensionName.matches(name)) return null
                result.add("OpExtension" to name)
            }
            11 -> return if (count >= 3) result else null // OpExtInstImport
            14 -> return if (count == 3) result else null // OpMemoryModel
            else -> return null
        }
        index += count
    }
    return null
}
