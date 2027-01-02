package slanglsp.build.targets

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal typealias Declarations = Set<Pair<String, String>>

private val extensionName = Regex("SPV_[A-Za-z0-9_]{1,124}")
private val asmCapability = Regex("""OpCapability\s+([A-Za-z_][A-Za-z_0-9]{0,127})""")
private val asmExtension = Regex("""OpExtension\s+"($extensionName)"""")

internal fun assemblyDeclarations(text: String): Declarations? {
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

internal fun spirvMinorVersion(header: ByteArray): Int? {
    if (header.size < 20) return null
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    if (data.getInt(0) == 0x03022307) data.order(ByteOrder.BIG_ENDIAN)
    val words = data.asIntBuffer()
    if (words[0] != 0x07230203 || words[1] !in 0x10000..0x10600 ||
        words[1] and 255 != 0 || words[3] <= 0 || words[4] != 0
    ) return null

    return words[1] ushr 8 and 255
}

/** Only the initial OpCapability / OpExtension section can supply requirements. */
internal fun binaryDeclarations(header: ByteArray): Declarations? {
    spirvMinorVersion(header) ?: return null
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    if (data.getInt(0) == 0x03022307) data.order(ByteOrder.BIG_ENDIAN)
    val words = data.asIntBuffer()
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
