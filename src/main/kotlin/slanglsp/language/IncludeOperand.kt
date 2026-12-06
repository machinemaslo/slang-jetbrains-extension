package slanglsp.language

import java.nio.file.InvalidPathException
import java.nio.file.Path

internal data class IncludeOperand(val path: Path, val quoted: Boolean)

/** Reads a literal without expanding macros. Compiler reuse requires the narrower spelling rules. */
internal fun literalInclude(operand: CharSequence, allowPreprocessing: Boolean = false): IncludeOperand? {
    val text = if (allowPreprocessing) operand.toString().replace("\\\n", "") else operand
    val match = includeOperand.find(text) ?: return null
    val quoted = match.groups[2]
    val angled = match.groupValues[3]
    val name = if (allowPreprocessing) {
        val filename = quoted?.value ?: angled.filterNot(Char::isWhitespace)
        if (quoted == null && ("/*" in filename || "//" in filename)) return null
        filename.replace('\\', '/')
    } else {
        if ('/' in match.groupValues[1]) return null
        if (quoted != null) {
            quoted.value.takeIf { it.none { char -> char in "\\\r\n" } } ?: return null
        } else {
            angled.takeIf(portableAnglePath::matches) ?: return null
        }
    }

    return try {
        IncludeOperand(Path.of(name), quoted != null)
    } catch (_: InvalidPathException) {
        null
    }
}

private val includeOperand = Regex("""^((?:\s|/\*[\s\S]*?\*/)*+)(?:"([^"]+)"|<([^>]+)>)""")
private val portableAnglePath = Regex("""[A-Za-z0-9_./-]+""")
